package com.sire.textbridge

import android.app.Notification
import android.app.Person
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * RCS chats can't be read from the message store by other apps, so they are
 * captured from Google Messages notifications and kept here.
 */
object RcsStore {
    class Msg(val time: Long, val text: String, val out: Boolean, val sender: String?)
    class Conv(val key: String) {
        var title: String = ""
        var isGroup = false
        var number: String? = null
        var thread: Long? = null
        val msgs = ArrayList<Msg>()
        @Transient var reply: Notification.Action? = null
    }

    private val convs = LinkedHashMap<String, Conv>()
    private var file: File? = null
    private var loaded = false

    @Synchronized fun init(ctx: Context) {
        if (loaded) return
        loaded = true
        file = File(ctx.filesDir, "rcs.json")
        try {
            val f = file!!
            if (!f.exists()) return
            val arr = JSONArray(f.readText())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val c = Conv(o.getString("key"))
                c.title = o.optString("title")
                c.isGroup = o.optBoolean("group")
                c.number = if (o.isNull("number")) null else o.optString("number")
                c.thread = if (o.has("thread") && !o.isNull("thread")) o.getLong("thread") else null
                val m = o.getJSONArray("msgs")
                for (j in 0 until m.length()) {
                    val x = m.getJSONObject(j)
                    c.msgs.add(Msg(x.getLong("t"), x.getString("x"), x.getBoolean("o"),
                        if (x.isNull("s")) null else x.optString("s")))
                }
                convs[c.key] = c
            }
        } catch (_: Exception) {}
    }

    @Synchronized private fun save() {
        val arr = JSONArray()
        for (c in convs.values) {
            val m = JSONArray()
            for (x in c.msgs.takeLast(500)) m.put(JSONObject().put("t", x.time).put("x", x.text).put("o", x.out).put("s", x.sender ?: JSONObject.NULL))
            arr.put(JSONObject().put("key", c.key).put("title", c.title).put("group", c.isGroup)
                .put("number", c.number ?: JSONObject.NULL).put("thread", c.thread ?: JSONObject.NULL).put("msgs", m))
        }
        try { file?.writeText(arr.toString()) } catch (_: Exception) {}
    }

    @Synchronized fun all(): List<Conv> = convs.values.toList()
    @Synchronized fun get(key: String): Conv? = convs[key]
    @Synchronized fun forThread(thread: Long): Conv? = convs.values.firstOrNull { it.thread == thread }

    @Synchronized fun getOrCreate(key: String, create: () -> Conv): Conv =
        convs.getOrPut(key, create)

    @Synchronized fun has(c: Conv, text: String, time: Long, out: Boolean): Boolean =
        c.msgs.any { it.out == out && it.text == text && kotlin.math.abs(it.time - time) < 120_000 }

    @Synchronized fun add(c: Conv, m: Msg) {
        c.msgs.add(m)
        c.msgs.sortBy { it.time }
        save()
    }

    @Synchronized fun relink(c: Conv) = save()

    fun convId(c: Conv): String = if (c.thread != null) "t:${c.thread}" else "r:${c.key}"

    /** Send a reply into an RCS chat using Google Messages' own reply button. */
    fun reply(ctx: Context, c: Conv, text: String): String? {
        val action = c.reply ?: return "This RCS chat has no reply button right now. Wait for their next message, or send as SMS."
        val inputs = action.remoteInputs ?: return "No reply box on this chat."
        val intent = Intent()
        val bundle = Bundle()
        for (ri in inputs) bundle.putCharSequence(ri.resultKey, text)
        RemoteInput.addResultsToIntent(inputs, intent, bundle)
        return try {
            action.actionIntent.send(ctx, 0, intent)
            add(c, Msg(System.currentTimeMillis(), text, true, null))
            null
        } catch (e: Exception) {
            c.reply = null
            "The RCS reply button expired. Wait for their next message, or send as SMS."
        }
    }
}

class RcsListener : NotificationListenerService() {
    companion object {
        const val MESSAGES_PKG = "com.google.android.apps.messaging"
        @Volatile var connected = false

        fun isEnabled(ctx: Context): Boolean {
            val flat = Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners") ?: return false
            val me = ComponentName(ctx, RcsListener::class.java).flattenToString()
            return flat.split(":").any { it == me }
        }
    }

    private lateinit var worker: Handler
    private lateinit var repo: SmsRepo

    override fun onCreate() {
        super.onCreate()
        val ht = HandlerThread("rcs"); ht.start()
        worker = Handler(ht.looper)
        repo = SmsRepo(this)
        RcsStore.init(this)
    }

    override fun onListenerConnected() {
        connected = true
        try { activeNotifications?.forEach { handle(it, delay = 0) } } catch (_: Exception) {}
    }

    override fun onListenerDisconnected() { connected = false }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        handle(sbn, delay = 2500)
    }

    private fun handle(sbn: StatusBarNotification, delay: Long) {
        if (sbn.packageName != MESSAGES_PKG) return
        val n = sbn.notification ?: return
        if ((n.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        val ex = n.extras ?: return
        val raw = ex.getParcelableArray(Notification.EXTRA_MESSAGES) ?: return
        worker.postDelayed({ process(sbn, n, ex, raw) }, delay)
    }

    @Suppress("DEPRECATION")
    private fun process(sbn: StatusBarNotification, n: Notification, ex: Bundle, raw: Array<android.os.Parcelable>) {
        try {
            val selfName: String? = if (Build.VERSION.SDK_INT >= 28)
                (ex.getParcelable(Notification.EXTRA_MESSAGING_PERSON) as? Person)?.name?.toString() else null
            val convTitle = ex.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()
            val title = convTitle ?: ex.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: "RCS chat"
            val isGroup = ex.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, false)
            val key = n.shortcutId ?: sbn.tag ?: title
            val reply = n.actions?.firstOrNull { (it.remoteInputs?.isNotEmpty()) == true }

            data class Item(val time: Long, val text: String, val out: Boolean, val sender: String?)
            val items = ArrayList<Item>()
            for (p in raw) {
                val b = p as? Bundle ?: continue
                val text = b.getCharSequence("text")?.toString() ?: continue
                val time = b.getLong("time", System.currentTimeMillis())
                var sender: String? = null
                if (Build.VERSION.SDK_INT >= 28) sender = (b.getParcelable("sender_person") as? Person)?.name?.toString()
                if (sender == null) sender = b.getCharSequence("sender")?.toString()
                val out = sender == null || (selfName != null && sender == selfName)
                items.add(Item(time, text, out, if (out) null else sender))
            }
            if (items.isEmpty()) return

            val existing = RcsStore.get(key)
            val fresh = items.filter { existing == null || !RcsStore.has(existing, it.text, it.time, it.out) }
            val rcsOnly = fresh.filter { !repo.existsInProvider(it.text, it.time, it.sender ?: title, it.out) }

            if (existing == null && rcsOnly.isEmpty()) return

            val conv = RcsStore.getOrCreate(key) {
                RcsStore.Conv(key).also { c ->
                    c.title = title; c.isGroup = isGroup
                    if (!isGroup) {
                        val num = if (title.any { ch -> ch.isDigit() } && title.none { ch -> ch.isLetter() }) title
                                  else repo.numbersForName(title).firstOrNull()
                        c.number = num
                        if (num != null) c.thread = repo.findThreadForNumber(num)
                    }
                }
            }
            conv.title = title
            if (reply != null) conv.reply = reply
            if (conv.thread == null && conv.number != null) {
                val t = repo.findThreadForNumber(conv.number!!)
                if (t != null) { conv.thread = t; RcsStore.relink(conv) }
            }

            val now = System.currentTimeMillis()
            for (it in rcsOnly) {
                RcsStore.add(conv, RcsStore.Msg(it.time, it.text, it.out, it.sender))
                if (!it.out && now - it.time < 10 * 60_000) {
                    Events.push(JSONObject().put("type", "new").put("conv", RcsStore.convId(conv))
                        .put("title", if (isGroup) "$title - ${it.sender ?: ""}" else title)
                        .put("body", it.text).put("kind", "rcs"))
                }
            }
            Events.changed(RcsStore.convId(conv))
        } catch (_: Exception) {}
    }
}
