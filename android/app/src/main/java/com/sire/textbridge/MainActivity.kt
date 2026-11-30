package com.sire.textbridge

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.location.LocationManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView

class MainActivity : Activity() {
    private lateinit var root: LinearLayout
    private val ui = Handler(Looper.getMainLooper())
    private var lastSig = ""
    private val tick = object : Runnable { override fun run() { refreshIfChanged(); ui.postDelayed(this, 2000) } }

    private fun sig(): String = listOf(
        Prefs.enabled(this), Status.serverRunning, Status.ip, BridgeService.running,
        smsPerms.all { has(it) }, has(Manifest.permission.ACCESS_FINE_LOCATION),
        Build.VERSION.SDK_INT < 29 || has(Manifest.permission.ACCESS_BACKGROUND_LOCATION), locationOn(),
        currentSsid(), Prefs.homeSsid(this), RcsListener.isEnabled(this),
        getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName),
        Prefs.tokens(this).size, Prefs.pairCode(this)
    ).joinToString("|")

    private fun refreshIfChanged() { val s = sig(); if (s != lastSig) refresh() }

    private val smsPerms = buildList {
        add(Manifest.permission.READ_SMS); add(Manifest.permission.SEND_SMS)
        add(Manifest.permission.RECEIVE_SMS); add(Manifest.permission.RECEIVE_MMS)
        add(Manifest.permission.READ_CONTACTS); add(Manifest.permission.READ_PHONE_STATE)
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
    }.toTypedArray()

    private val dark get() = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
        android.content.res.Configuration.UI_MODE_NIGHT_YES
    private val fg get() = if (dark) Color.rgb(235, 235, 240) else Color.rgb(25, 25, 30)
    private val sub get() = if (dark) Color.rgb(170, 170, 180) else Color.rgb(90, 90, 100)
    private val card get() = if (dark) Color.rgb(38, 38, 44) else Color.rgb(242, 244, 248)
    private val accent = Color.rgb(11, 92, 173)
    private val good = Color.rgb(30, 150, 80)
    private val bad = Color.rgb(200, 90, 20)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val sv = ScrollView(this)
        sv.fitsSystemWindows = true
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(18), dp(18), dp(40)) }
        sv.addView(root)
        setContentView(sv)
    }

    override fun onResume() { super.onResume(); lastSig = ""; ui.post(tick) }
    override fun onPause() { super.onPause(); ui.removeCallbacks(tick) }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun has(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun currentSsid(): String? = try {
        @Suppress("DEPRECATION")
        BridgeService.cleanSsid(applicationContext.getSystemService(WifiManager::class.java).connectionInfo?.ssid)
    } catch (_: Exception) { null }

    private fun locationOn(): Boolean = try {
        getSystemService(LocationManager::class.java).isLocationEnabled
    } catch (_: Exception) { true }

    private fun text(s: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label; isAllCaps = false; setTextColor(Color.WHITE); textSize = 15f
        background = GradientDrawable().apply { setColor(accent); cornerRadius = dp(10).toFloat() }
        setPadding(dp(14), dp(10), dp(14), dp(10))
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
    }

    private fun step(num: Int, title: String, done: Boolean, detail: String, vararg buttons: View) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(14))
            background = GradientDrawable().apply { setColor(card); cornerRadius = dp(14).toFloat() }
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) }
        }
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(text("$num.  $title", 16f, fg, true), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(text(if (done) "DONE" else "NEEDED", 13f, if (done) good else bad, true))
        box.addView(head)
        if (detail.isNotEmpty()) box.addView(text(detail, 14f, sub).apply { setPadding(0, dp(4), 0, 0) })
        if (!done) buttons.forEach { box.addView(it) }
        root.addView(box)
    }

    private fun refresh() {
        lastSig = sig()
        root.removeAllViews()
        root.addView(text("TextBridge", 28f, fg, true))
        root.addView(text("Your texts on your PC, only on home WiFi.", 15f, sub))

        // status card
        val running = BridgeService.running
        val statusText = when {
            !Prefs.enabled(this) -> "OFF"
            Status.serverRunning -> "ON - PC can connect at ${Status.ip}"
            running -> "Waiting for home WiFi"
            else -> "Starting..."
        }
        val st = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(16))
            background = GradientDrawable().apply { setColor(if (Status.serverRunning) good else card); cornerRadius = dp(16).toFloat() }
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16) }
        }
        val c1 = if (Status.serverRunning) Color.WHITE else fg
        st.addView(text(statusText, 17f, c1, true))
        st.addView(text("Pairing code for the PC:", 14f, c1).apply { setPadding(0, dp(10), 0, 0) })
        st.addView(text(Prefs.pairCode(this).chunked(3).joinToString(" "), 34f, c1, true))
        val sw = Switch(this).apply {
            text = "TextBridge on"; textSize = 16f; setTextColor(c1); isChecked = Prefs.enabled(this@MainActivity)
            setOnCheckedChangeListener { _, on ->
                Prefs.setEnabled(this@MainActivity, on)
                if (on) BridgeService.start(this@MainActivity) else BridgeService.stop(this@MainActivity)
                ui.postDelayed({ refresh() }, 400)
            }
        }
        st.addView(sw)
        root.addView(st)

        root.addView(text("Setup steps", 18f, fg, true).apply { setPadding(0, dp(20), 0, 0) })

        val smsOk = smsPerms.all { has(it) }
        step(1, "Texts, contacts, notifications", smsOk,
            if (smsOk) "" else "Tap Allow on each box. If SMS says it is blocked or greyed out, do step 2 then come back here.",
            button("Allow") { requestPermissions(smsPerms, 1) })

        step(2, "Allow restricted settings", smsOk && RcsListener.isEnabled(this),
            "Only needed if Android blocked step 1 or step 5. Tap the button, tap the 3 dots at the top right, tap 'Allow restricted settings', confirm with your PIN or fingerprint, then press back.",
            button("Open App info") {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            })

        val fine = has(Manifest.permission.ACCESS_FINE_LOCATION)
        val bg = Build.VERSION.SDK_INT < 29 || has(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        val locOk = fine && bg && locationOn()
        step(3, "Location: Allow all the time", locOk,
            "Android only lets apps see the WiFi name with location. TextBridge never tracks where you are." +
                if (!locationOn()) "\nYour phone's Location is off. Turn it on in quick settings." else "",
            if (!fine) button("Allow precise location") {
                requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 2)
            } else button("Choose 'Allow all the time'") {
                requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), 3)
            })

        val home = Prefs.homeSsid(this)
        val cur = currentSsid()
        step(4, "Home WiFi", home != null,
            (if (home != null) "Home WiFi: $home\n" else "") +
                "Connected now to: ${cur ?: "(unknown - finish step 3 and be on WiFi)"}",
            button("Use \"${cur ?: "current WiFi"}\" as home") {
                if (cur != null) { Prefs.setHomeSsid(this, cur); if (Prefs.enabled(this)) BridgeService.start(this); refresh() }
            })
        if (home != null && cur != null && cur != home) {
            root.addView(button("Change home WiFi to \"$cur\"") {
                Prefs.setHomeSsid(this, cur); if (Prefs.enabled(this)) BridgeService.start(this); refresh()
            })
        }

        val rcsOk = RcsListener.isEnabled(this)
        step(5, "RCS chats (notification access)", rcsOk,
            "Lets TextBridge copy new RCS chat messages from Google Messages alerts. Turn on 'TextBridge'. If it says restricted, do step 2 first.",
            button("Open notification access") {
                val i = if (Build.VERSION.SDK_INT >= 30)
                    Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                        .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, ComponentName(this, RcsListener::class.java).flattenToString())
                else Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                try { startActivity(i) } catch (_: Exception) { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
            })

        val pm = getSystemService(PowerManager::class.java)
        val batOk = pm.isIgnoringBatteryOptimizations(packageName)
        step(6, "Battery: unrestricted", batOk,
            "Stops Android from putting TextBridge to sleep.",
            button("Allow") {
                @Suppress("BatteryLife")
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            })

        root.addView(text("Paired PCs", 18f, fg, true).apply { setPadding(0, dp(20), 0, 0) })
        root.addView(text("${Prefs.tokens(this).size} PC(s) paired.", 14f, sub))
        root.addView(button("Unpair all PCs and make a new code") {
            Prefs.clearTokens(this); Prefs.newPairCode(this); refresh()
        })
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (Prefs.enabled(this)) BridgeService.start(this)
        refresh()
    }
}
