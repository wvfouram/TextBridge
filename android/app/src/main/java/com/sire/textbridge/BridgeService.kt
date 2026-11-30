package com.sire.textbridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import org.json.JSONObject
import java.net.Inet4Address

class BridgeService : Service() {
    companion object {
        const val CHANNEL = "bridge"
        const val NOTE_ID = 7
        @Volatile var running = false

        fun start(ctx: Context) {
            val i = Intent(ctx, BridgeService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }
        fun stop(ctx: Context) { ctx.stopService(Intent(ctx, BridgeService::class.java)) }

        fun cleanSsid(s: String?): String? {
            if (s == null) return null
            val t = s.trim().removePrefix("\"").removeSuffix("\"")
            if (t.isEmpty() || t == "<unknown ssid>" || t == WifiManager.UNKNOWN_SSID) return null
            return t
        }
    }

    private lateinit var handler: Handler
    private lateinit var repo: SmsRepo
    private var server: Server? = null
    private var cm: ConnectivityManager? = null
    private var netCb: ConnectivityManager.NetworkCallback? = null
    private var wifiNet: Network? = null
    private var wifiIp: String? = null
    private var ssid: String? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var observer: ContentObserver? = null
    private var lastSms = 0L
    private var lastMms = 0L
    private val checkNew = Runnable { scanNew() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        val ht = HandlerThread("bridge"); ht.start()
        handler = Handler(ht.looper)
        repo = SmsRepo(this)
        RcsStore.init(this)
        createChannel()
        val note = buildNote("Starting...")
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTE_ID, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else startForeground(NOTE_ID, note)

        handler.post {
            lastSms = repo.maxSmsId(); lastMms = repo.maxMmsId()
        }
        observer = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) {
                handler.removeCallbacks(checkNew)
                handler.postDelayed(checkNew, 700)
            }
        }
        try { contentResolver.registerContentObserver(Uri.parse("content://mms-sms/"), true, observer!!) } catch (_: Exception) {}
        watchWifi()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        handler.post { evaluate() }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        try { observer?.let { contentResolver.unregisterContentObserver(it) } } catch (_: Exception) {}
        try { netCb?.let { cm?.unregisterNetworkCallback(it) } } catch (_: Exception) {}
        stopServer()
        handler.looper.quitSafely()
        super.onDestroy()
    }

    private fun scanNew() {
        try {
            val sms = repo.inboundSmsAfter(lastSms)
            for ((id, m) in sms) {
                lastSms = maxOf(lastSms, id)
                if (m.threadId >= 0) {
                    Events.push(JSONObject().put("type", "new").put("conv", "t:${m.threadId}")
                        .put("title", repo.nameFor(m.from) ?: m.from).put("body", m.text).put("kind", "sms"))
                }
            }
            val mms = repo.inboundMmsAfter(lastMms)
            for ((id, m) in mms) {
                lastMms = maxOf(lastMms, id)
                if (m.threadId >= 0) {
                    Events.push(JSONObject().put("type", "new").put("conv", "t:${m.threadId}")
                        .put("title", repo.nameFor(m.from) ?: m.from).put("body", m.text).put("kind", "mms"))
                }
            }
        } catch (_: Exception) {}
        Events.changed()
    }

    // ---------- WiFi watching ----------

    private fun watchWifi() {
        cm = getSystemService(ConnectivityManager::class.java)
        val req = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        val cb = if (Build.VERSION.SDK_INT >= 31) {
            object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
                override fun onCapabilitiesChanged(n: Network, caps: NetworkCapabilities) = onCaps(n, caps)
                override fun onLinkPropertiesChanged(n: Network, lp: LinkProperties) = onLink(n, lp)
                override fun onLost(n: Network) = onGone(n)
            }
        } else {
            object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(n: Network, caps: NetworkCapabilities) = onCaps(n, caps)
                override fun onLinkPropertiesChanged(n: Network, lp: LinkProperties) = onLink(n, lp)
                override fun onLost(n: Network) = onGone(n)
            }
        }
        netCb = cb
        cm?.registerNetworkCallback(req, cb, handler)
    }

    @Suppress("DEPRECATION")
    private fun onCaps(n: Network, caps: NetworkCapabilities) {
        wifiNet = n
        var s: String? = null
        if (Build.VERSION.SDK_INT >= 31) s = cleanSsid((caps.transportInfo as? WifiInfo)?.ssid)
        if (s == null) {
            try { s = cleanSsid((applicationContext.getSystemService(WifiManager::class.java)).connectionInfo?.ssid) } catch (_: Exception) {}
        }
        ssid = s
        if (wifiIp == null) cm?.getLinkProperties(n)?.let { readIp(it) }
        evaluate()
    }

    private fun onLink(n: Network, lp: LinkProperties) {
        wifiNet = n
        readIp(lp)
        evaluate()
    }

    private fun readIp(lp: LinkProperties) {
        wifiIp = lp.linkAddresses.map { it.address }.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress
    }

    private fun onGone(n: Network) {
        if (n == wifiNet) { wifiNet = null; wifiIp = null; ssid = null }
        evaluate()
    }

    private fun evaluate() {
        Status.currentSsid = ssid
        val home = Prefs.homeSsid(this)
        val text: String
        if (home == null) {
            stopServer(); text = "Open TextBridge and set your home WiFi"
        } else if (wifiNet == null || wifiIp == null) {
            stopServer(); text = "Waiting for home WiFi ($home)"
        } else if (ssid == null) {
            stopServer(); text = "Can't read the WiFi name. Open TextBridge: Location must be 'Allow all the time'"
        } else if (ssid != home) {
            stopServer(); text = "Not on home WiFi. Paused."
        } else {
            startServer(wifiIp!!)
            text = if (server != null) "On home WiFi. PC can connect to $wifiIp" else "Could not start. Restart TextBridge."
        }
        updateNote(text)
    }

    private fun startServer(ip: String) {
        if (server != null && Status.ip == ip) return
        stopServer()
        try {
            val s = Server(this, ip, 8787)
            s.start(60_000, false)
            server = s
            Status.ip = ip
            Status.serverRunning = true
            val wm = applicationContext.getSystemService(WifiManager::class.java)
            @Suppress("DEPRECATION")
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "textbridge").apply { setReferenceCounted(false); acquire() }
        } catch (e: Exception) {
            server = null; Status.serverRunning = false
        }
    }

    private fun stopServer() {
        try { server?.stop() } catch (_: Exception) {}
        server = null
        Status.serverRunning = false
        Status.ip = null
        try { wifiLock?.release() } catch (_: Exception) {}
        wifiLock = null
    }

    // ---------- notification ----------

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val ch = NotificationChannel(CHANNEL, "TextBridge status", NotificationManager.IMPORTANCE_MIN)
            ch.setShowBadge(false)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun buildNote(text: String): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else @Suppress("DEPRECATION") Notification.Builder(this)
        return b.setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("TextBridge")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    private var lastNote = ""
    private fun updateNote(text: String) {
        if (text == lastNote) return
        lastNote = text
        try { getSystemService(NotificationManager::class.java).notify(NOTE_ID, buildNote(text)) } catch (_: Exception) {}
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (Prefs.enabled(context)) {
            try { BridgeService.start(context) } catch (_: Exception) {}
        }
    }
}
