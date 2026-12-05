package dev.local.btbridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.Writer
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Bluetooth <-> TCP bridge, newline-delimited JSON on 127.0.0.1:8765.
 *
 * request : {"id":1,"cmd":"scan","ms":8000}
 * reply   : {"id":1,"ok":true}
 * event   : {"event":"scan","address":"AA:..","name":"..","rssi":-55,"bonded":false}
 *
 * cmds: ping | state | bonded | scan | connect | disconnect | autoconnect
 *       | services | read | write | subscribe | mtu | rssi | bond
 *       | spp_open | spp_write | spp_close | a2dp
 */
class BtBridgeService : Service() {

    private val io = Executors.newCachedThreadPool()
    private val main = Handler(Looper.getMainLooper())
    private val clients = CopyOnWriteArrayList<Writer>()
    private lateinit var adapter: BluetoothAdapter

    private var gatt: BluetoothGatt? = null
    private var spp: BluetoothSocket? = null
    private var scanning = false

    private var autoReconnect = false
    private var reconnectAddr: String? = null
    private var retry = 0
    private var wantMtu = 247

    override fun onCreate() {
        super.onCreate()
        adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        startForeground(1, buildNotification())
        io.execute { serve() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        autoReconnect = false
        runCatching { gatt?.close() }
        runCatching { spp?.close() }
        io.shutdownNow()
        super.onDestroy()
    }

    // ------------------------------------------------------------- tcp server

    private fun serve() {
        val ss = ServerSocket(8765, 4, InetAddress.getByName("127.0.0.1"))
        while (!ss.isClosed) {
            val sock = try {
                ss.accept()
            } catch (e: Exception) {
                break
            }
            io.execute { handle(sock) }
        }
    }

    private fun handle(sock: Socket) {
        var writer: Writer? = null
        try {
            val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
            writer = OutputStreamWriter(sock.getOutputStream())
            clients.add(writer)
            android.util.Log.d("BtBridge", "client added id=" + System.identityHashCode(writer) + " n=" + clients.size)
            push(writer, JSONObject().put("event", "hello").put("proto", 2))
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isBlank()) continue
                try {
                    dispatch(writer, JSONObject(line))
                } catch (e: Exception) {
                    err(writer, -1, e.message ?: e.toString())
                }
            }
        } catch (_: Exception) {
        } finally {
            writer?.let { clients.remove(it) }
            runCatching { sock.close() }
        }
    }

    private fun push(w: Writer, o: JSONObject) {
        synchronized(w) {
            try {
                w.write(o.toString())
                w.write("\n")
                w.flush()
            } catch (e: Exception) {
                android.util.Log.w("BtBridge", "push failed: " + e, e)
            }
        }
    }

    private fun broadcast(o: JSONObject) {
        val first = clients.firstOrNull()
        android.util.Log.d("BtBridge", "bc n=" + clients.size + " ev=" + o.optString("event") + " first=" + (first?.let { System.identityHashCode(it) } ?: -1))
        for (w in clients) push(w, o)
    }

    private fun ok(w: Writer, id: Int, extra: JSONObject? = null) {
        val o = JSONObject().put("id", id).put("ok", true)
        if (extra != null) {
            val it = extra.keys()
            while (it.hasNext()) {
                val k = it.next()
                o.put(k, extra.opt(k))
            }
        }
        push(w, o)
    }

    private fun err(w: Writer, id: Int, msg: String) {
        push(w, JSONObject().put("id", id).put("ok", false).put("error", msg))
    }

    // --------------------------------------------------------------- dispatch

    private fun dispatch(w: Writer, req: JSONObject) {
        val id = req.optInt("id", -1)
        when (req.optString("cmd")) {

            "ping" -> ok(w, id)

            "state" -> ok(
                w, id, JSONObject()
                    .put("enabled", adapter.isEnabled)
                    .put("connected", gatt != null)
                    .put("autoconnect", autoReconnect)
                    .put("addr", reconnectAddr ?: "")
            )

            "bonded" -> ok(w, id, JSONObject().put("devices", bondedArray()))

            "scan" -> {
                if (!adapter.isEnabled) {
                    err(w, id, "bluetooth is off"); return
                }
                val ms = req.optInt("ms", 8000).toLong()
                if (!startScan(ms)) {
                    err(w, id, "scanner unavailable"); return
                }
                ok(w, id)
            }

            "connect" -> {
                val addr = req.getString("addr")
                doConnect(addr, req.optBoolean("auto", false))
                ok(w, id)
            }

            "autoconnect" -> {
                autoReconnect = req.optBoolean("on", true)
                reconnectAddr = req.optString("addr", reconnectAddr ?: "")
                if (!autoReconnect) retry = 0
                ok(w, id, JSONObject().put("autoconnect", autoReconnect))
            }

            "disconnect" -> {
                autoReconnect = false
                runCatching { gatt?.disconnect() }
                runCatching { gatt?.close() }
                gatt = null
                ok(w, id)
            }

            "services" -> {
                val g = gatt ?: run { err(w, id, "not connected"); return }
                val arr = JSONArray()
                for (svc in g.services) {
                    for (c in svc.characteristics) {
                        arr.put(
                            JSONObject()
                                .put("service", svc.uuid.toString())
                                .put("char", c.uuid.toString())
                                .put("props", c.properties)
                        )
                    }
                }
                ok(w, id, JSONObject().put("services", arr))
            }

            "read" -> {
                val g = gatt ?: run { err(w, id, "not connected"); return }
                val c = findChar(g, req.getString("char"))
                    ?: run { err(w, id, "no such characteristic"); return }
                g.readCharacteristic(c)
                ok(w, id)
            }

            "write" -> {
                val g = gatt ?: run { err(w, id, "not connected"); return }
                val c = findChar(g, req.getString("char"))
                    ?: run { err(w, id, "no such characteristic"); return }
                writeChar(
                    g, c,
                    Base64.decode(req.getString("data"), Base64.NO_WRAP),
                    req.optBoolean("noresp", false)
                )
                ok(w, id)
            }

            "subscribe" -> {
                val g = gatt ?: run { err(w, id, "not connected"); return }
                val c = findChar(g, req.getString("char"))
                    ?: run { err(w, id, "no such characteristic"); return }
                g.setCharacteristicNotification(c, true)
                val cccd = c.getDescriptor(UUID.fromString(CCCD))
                if (cccd != null) {
                    val value =
                        if (c.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0)
                            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        else
                            BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                    writeDesc(g, cccd, value)
                }
                ok(w, id)
            }

            "mtu" -> {
                val g = gatt ?: run { err(w, id, "not connected"); return }
                wantMtu = req.optInt("value", 247)
                ok(w, id, JSONObject().put("requested", g.requestMtu(wantMtu)))
            }

            "rssi" -> {
                val g = gatt ?: run { err(w, id, "not connected"); return }
                ok(w, id, JSONObject().put("requested", g.readRemoteRssi()))
            }

            "bond" -> {
                val dev = adapter.getRemoteDevice(req.getString("addr"))
                val started = dev.createBond()
                ok(w, id, JSONObject().put("started", started).put("bonded", dev.bondState == BluetoothDevice.BOND_BONDED))
            }

            "spp_open" -> {
                val dev = adapter.getRemoteDevice(req.getString("addr"))
                val sock = dev.createRfcommSocketToServiceRecord(SPP_UUID)
                io.execute {
                    try {
                        adapter.cancelDiscovery()
                        sock.connect()
                        spp = sock
                        ok(w, id)
                        pump(sock)
                    } catch (e: Exception) {
                        err(w, id, e.message ?: "spp connect failed")
                    }
                }
            }

            "spp_write" -> {
                val s = spp ?: run { err(w, id, "spp not open"); return }
                val out = s.outputStream
                out.write(Base64.decode(req.getString("data"), Base64.NO_WRAP))
                out.flush()
                ok(w, id)
            }

            "spp_close" -> {
                runCatching { spp?.close() }
                spp = null
                ok(w, id)
            }

            "a2dp" -> a2dpState(w, id)

            else -> err(w, id, "unknown cmd: " + req.optString("cmd"))
        }
    }

    // ------------------------------------------------------------------ gatt

    private fun doConnect(addr: String, auto: Boolean) {
        runCatching { gatt?.close() }
        gatt = null
        reconnectAddr = addr
        autoReconnect = auto
        retry = 0
        val dev = adapter.getRemoteDevice(addr)
        gatt = dev.connectGatt(this, false, gattCb, BluetoothDevice.TRANSPORT_LE)
    }

    private fun findChar(g: BluetoothGatt, uuid: String): BluetoothGattCharacteristic? {
        val u = UUID.fromString(uuid)
        for (svc in g.services) {
            val c = svc.getCharacteristic(u)
            if (c != null) return c
        }
        return null
    }

    private fun writeChar(
        g: BluetoothGatt,
        c: BluetoothGattCharacteristic,
        data: ByteArray,
        noResp: Boolean
    ) {
        val type = if (noResp) BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT

        if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(c, data, type)
        } else {
            @Suppress("DEPRECATION")
            run {
                c.writeType = type
                c.value = data
                g.writeCharacteristic(c)
            }
        }
    }

    private fun writeDesc(g: BluetoothGatt, d: BluetoothGattDescriptor, value: ByteArray) {
        if (Build.VERSION.SDK_INT >= 33) {
            g.writeDescriptor(d, value)
        } else {
            @Suppress("DEPRECATION")
            run {
                d.value = value
                g.writeDescriptor(d)
            }
        }
    }

    private val gattCb = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            val connected = newState == BluetoothProfile.STATE_CONNECTED
            if (connected) retry = 0
            broadcast(
                JSONObject().put("event", "conn")
                    .put("status", status)
                    .put("connected", connected)
                    .put("addr", g.device.address)
            )
            if (connected) {
                g.discoverServices()
            } else if (autoReconnect && retry < 6) {
                retry++
                main.postDelayed({
                    reconnectAddr?.let { doConnect(it, true) }
                }, 1500L * retry)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            broadcast(JSONObject().put("event", "services_ready").put("status", status))
            if (status == BluetoothGatt.GATT_SUCCESS) g.requestMtu(wantMtu)
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            broadcast(JSONObject().put("event", "mtu").put("mtu", mtu).put("status", status))
        }

        override fun onReadRemoteRssi(g: BluetoothGatt, rssi: Int, status: Int) {
            broadcast(JSONObject().put("event", "rssi").put("rssi", rssi).put("status", status))
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int
        ) {
            broadcast(
                JSONObject().put("event", "read")
                    .put("char", c.uuid.toString()).put("data", b64(value)).put("status", status)
            )
        }

        @Deprecated("legacy callback")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            @Suppress("DEPRECATION")
            val v = c.value ?: ByteArray(0)
            broadcast(
                JSONObject().put("event", "read")
                    .put("char", c.uuid.toString()).put("data", b64(v)).put("status", status)
            )
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            broadcast(
                JSONObject().put("event", "write")
                    .put("char", c.uuid.toString()).put("status", status)
            )
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray
        ) {
            broadcast(
                JSONObject().put("event", "notify")
                    .put("char", c.uuid.toString()).put("data", b64(value))
            )
        }

        @Deprecated("legacy callback")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val v = c.value ?: ByteArray(0)
            broadcast(
                JSONObject().put("event", "notify")
                    .put("char", c.uuid.toString()).put("data", b64(v))
            )
        }
    }

    // ------------------------------------------------------------------ scan

    private var scanCb: ScanCallback? = null
    private var scanDeadline = 0L
    private var lastStopAt = 0L

    private val stopScanRunnable = object : Runnable {
        override fun run() {
            val left = scanDeadline - System.currentTimeMillis()
            if (left > 250) {
                main.postDelayed(this, left)
            } else {
                stopScan()
            }
        }
    }

    private val registerScanRunnable = Runnable { registerScan() }

    private fun newScanCallback(): ScanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            android.util.Log.d("BtBridge", "onScanResult " + result.device.address + " rssi=" + result.rssi)
            emit(result)
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            for (r in results) emit(r)
        }

        override fun onScanFailed(errorCode: Int) {
            android.util.Log.w("BtBridge", "scan failed: " + errorCode)
            broadcast(JSONObject().put("event", "scan_failed").put("code", errorCode))
        }

        private fun emit(r: ScanResult) {
            runCatching {
            val name = r.scanRecord?.deviceName
                ?: runCatching { r.device.name }.getOrNull() ?: ""
            broadcast(
                JSONObject().put("event", "scan")
                    .put("address", r.device.address)
                    .put("name", name)
                    .put("rssi", r.rssi)
                    .put("bonded", r.device.bondState == BluetoothDevice.BOND_BONDED)
                    // raw advertising payload: parseable without connecting
                    .put("raw", r.scanRecord?.bytes?.joinToString("") { b -> "%02x".format(b) } ?: "")
            )
            }.onFailure { android.util.Log.w("BtBridge", "emit failed", it) }
                .onSuccess { android.util.Log.d("BtBridge", "emitted " + r.device.address) }
        }
    }

    private fun startScan(ms: Long): Boolean {
        if (adapter.bluetoothLeScanner == null) return false
        // extend (or open) the publish window
        scanDeadline = System.currentTimeMillis() + ms
        main.removeCallbacks(stopScanRunnable)
        main.postDelayed(stopScanRunnable, ms)
        // already registered -> nothing else to do
        if (scanCb != null) return true
        // the stack needs a moment after stopScan(), otherwise the new
        // registration is accepted but never delivers results
        val wait = (500L - (System.currentTimeMillis() - lastStopAt)).coerceAtLeast(0L)
        main.removeCallbacks(registerScanRunnable)
        main.postDelayed(registerScanRunnable, wait)
        return true
    }

    private fun registerScan() {
        val scanner = adapter.bluetoothLeScanner ?: return
        if (scanCb != null) return
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        val cb = newScanCallback()
        runCatching { scanner.startScan(null, settings, cb) }
            .onSuccess {
                scanCb = cb
                scanning = true
                android.util.Log.d("BtBridge", "scan registered, window=" + (scanDeadline - System.currentTimeMillis()) + "ms")
            }
            .onFailure { android.util.Log.w("BtBridge", "startScan failed", it) }
    }

    private fun stopScan() {
        main.removeCallbacks(stopScanRunnable)
        main.removeCallbacks(registerScanRunnable)
        lastStopAt = System.currentTimeMillis()
        scanning = false
        val cb = scanCb ?: return
        scanCb = null
        runCatching { adapter.bluetoothLeScanner?.stopScan(cb) }
    }

    // ------------------------------------------------------------------- spp

    private fun pump(sock: BluetoothSocket) {
        val buf = ByteArray(1024)
        try {
            val ins = sock.inputStream
            while (spp === sock) {
                val n = ins.read(buf)
                if (n <= 0) break
                broadcast(JSONObject().put("event", "spp").put("data", b64(buf.copyOf(n))))
            }
        } catch (_: Exception) {
        }
        runCatching { sock.close() }
        if (spp === sock) spp = null
        broadcast(JSONObject().put("event", "spp_closed"))
    }

    // ------------------------------------------------------------------ misc

    private fun bondedArray(): JSONArray {
        val arr = JSONArray()
        val set = runCatching { adapter.bondedDevices }.getOrNull() ?: return arr
        for (d in set) {
            arr.put(
                JSONObject()
                    .put("address", d.address)
                    .put("name", runCatching { d.name }.getOrNull() ?: "")
                    .put("type", d.type)
            )
        }
        return arr
    }

    /** Read-only A2DP state. Programmatic A2DP connect needs @SystemApi, so we can't. */
    private fun a2dpState(w: Writer, id: Int) {
        val started = adapter.getProfileProxy(this, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                if (profile != BluetoothProfile.A2DP) return
                val arr = JSONArray()
                for (d in proxy.connectedDevices) {
                    arr.put(
                        JSONObject().put("address", d.address)
                            .put("name", runCatching { d.name }.getOrNull() ?: "")
                    )
                }
                ok(w, id, JSONObject().put("a2dp", arr))
                runCatching { adapter.closeProfileProxy(profile, proxy) }
            }

            override fun onServiceDisconnected(profile: Int) {}
        }, BluetoothProfile.A2DP)
        if (!started) err(w, id, "a2dp proxy unavailable")
    }

    private fun b64(b: ByteArray?): String =
        Base64.encodeToString(b ?: ByteArray(0), Base64.NO_WRAP)

    private fun buildNotification(): Notification {
        val channelId = "btbridge"
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(channelId, "BT bridge", NotificationManager.IMPORTANCE_LOW)
        )
        return Notification.Builder(this, channelId)
            .setContentTitle("BT bridge")
            .setContentText("listening on 127.0.0.1:8765")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CCCD = "00002902-0000-1000-8000-00805f9b34fb"
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }
}
