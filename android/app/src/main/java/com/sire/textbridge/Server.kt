package com.sire.textbridge

import android.content.Context
import android.os.Build
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream

class Server(private val ctx: Context, host: String, port: Int) : NanoHTTPD(host, port) {
    private val repo = SmsRepo(ctx)
    @Volatile private var badPairs = 0

    private fun json(o: Any, status: Response.Status = Response.Status.OK): Response {
        val r = newFixedLengthResponse(status, "application/json; charset=utf-8", o.toString())
        r.addHeader("Cache-Control", "no-store")
        return r
    }

    private fun err(msg: String, status: Response.Status = Response.Status.BAD_REQUEST) =
        json(JSONObject().put("ok", false).put("error", msg), status)

    private fun readBody(s: IHTTPSession): String {
        val len = s.headers["content-length"]?.toIntOrNull() ?: 0
        if (len <= 0) return ""
        if (len > 40_000_000) throw IllegalArgumentException("File too large")
        val buf = ByteArray(len)
        var off = 0
        val ins = s.inputStream
        while (off < len) {
            val n = ins.read(buf, off, len - off)
            if (n < 0) break
            off += n
        }
        return String(buf, 0, off, Charsets.UTF_8)
    }

    private fun authed(s: IHTTPSession): Boolean {
        val t = s.headers["x-token"] ?: s.parameters["t"]?.firstOrNull() ?: return false
        return Prefs.tokens(ctx).contains(t)
    }

    override fun serve(s: IHTTPSession): Response {
        return try {
            route(s)
        } catch (e: Exception) {
            err(e.message ?: "Error", Response.Status.INTERNAL_ERROR)
        }
    }

    private fun route(s: IHTTPSession): Response {
        val path = s.uri ?: "/"
        if (!path.startsWith("/api/")) return static(path)

        when (path) {
            "/api/hello" -> return json(JSONObject().put("app", "TextBridge").put("ver", 1)
                .put("phone", Build.MODEL).put("paired", authed(s)))
            "/api/pair" -> {
                val body = JSONObject(readBody(s).ifEmpty { "{}" })
                val code = body.optString("code").trim()
                if (code.isNotEmpty() && code == Prefs.pairCode(ctx)) {
                    badPairs = 0
                    val token = Prefs.addToken(ctx)
                    return json(JSONObject().put("ok", true).put("token", token))
                }
                badPairs++
                if (badPairs >= 5) { Prefs.newPairCode(ctx); badPairs = 0 }
                return err("Wrong code. Look at the TextBridge app on your phone.", Response.Status.FORBIDDEN)
            }
        }

        if (!authed(s)) return err("Not paired", Response.Status.UNAUTHORIZED)
        Status.lastPcSeen = System.currentTimeMillis()

        return when (path) {
            "/api/conversations" -> json(conversations())
            "/api/messages" -> json(messages(s.parameters["conv"]?.firstOrNull() ?: ""))
            "/api/contacts" -> json(repo.searchContacts(s.parameters["q"]?.firstOrNull() ?: ""))
            "/api/events" -> {
                val since = s.parameters["since"]?.firstOrNull()?.toLongOrNull() ?: -1
                if (since < 0) return json(JSONObject().put("v", Events.current()).put("events", JSONArray()))
                val (v, evs) = Events.waitFor(since, 25_000)
                json(JSONObject().put("v", v).put("events", JSONArray(evs)))
            }
            "/api/part" -> part(s.parameters["id"]?.firstOrNull()?.toLongOrNull() ?: -1)
            "/api/send" -> send(JSONObject(readBody(s)))
            else -> err("Unknown", Response.Status.NOT_FOUND)
        }
    }

    private fun static(path0: String): Response {
        var path = if (path0 == "/" || path0.isEmpty()) "/index.html" else path0
        if (path.contains("..")) return err("bad path", Response.Status.FORBIDDEN)
        path = path.trimStart('/')
        return try {
            val bytes = ctx.assets.open("web/$path").use { it.readBytes() }
            val mime = when {
                path.endsWith(".html") -> "text/html; charset=utf-8"
                path.endsWith(".js") -> "application/javascript; charset=utf-8"
                path.endsWith(".css") -> "text/css; charset=utf-8"
                path.endsWith(".svg") -> "image/svg+xml"
                path.endsWith(".png") -> "image/png"
                else -> "application/octet-stream"
            }
            val r = newFixedLengthResponse(Response.Status.OK, mime, ByteArrayInputStream(bytes), bytes.size.toLong())
            r.addHeader("Cache-Control", "no-cache")
            r
        } catch (e: Exception) {
            err("Not found", Response.Status.NOT_FOUND)
        }
    }

    private fun conversations(): JSONArray {
        val arr = ArrayList<JSONObject>()
        val rcsByThread = HashMap<Long, RcsStore.Conv>()
        for (c in RcsStore.all()) c.thread?.let { rcsByThread[it] = c }
        for (t in repo.threads()) {
            val rc = rcsByThread[t.id]
            var date = t.date
            var snippet = t.snippet
            val lastRcs = rc?.msgs?.lastOrNull()
            if (lastRcs != null && lastRcs.time > date) { date = lastRcs.time; snippet = lastRcs.text }
            arr.add(JSONObject()
                .put("id", "t:${t.id}")
                .put("title", repo.titleFor(t.addresses))
                .put("addresses", JSONArray(t.addresses))
                .put("snippet", snippet)
                .put("date", date)
                .put("group", t.addresses.size > 1)
                .put("rcs", rc != null))
        }
        for (c in RcsStore.all()) {
            if (c.thread != null) continue
            val last = c.msgs.lastOrNull() ?: continue
            arr.add(JSONObject()
                .put("id", "r:${c.key}")
                .put("title", c.title)
                .put("addresses", JSONArray().apply { c.number?.let { put(it) } })
                .put("snippet", last.text)
                .put("date", last.time)
                .put("group", c.isGroup)
                .put("rcs", true))
        }
        arr.sortByDescending { it.getLong("date") }
        return JSONArray(arr)
    }

    private fun rcsMsgJson(m: RcsStore.Msg, group: Boolean) = JSONObject()
        .put("id", "r${m.time}${m.text.hashCode()}")
        .put("date", m.time).put("out", m.out).put("text", m.text).put("kind", "rcs")
        .put("sender", if (group && !m.out) (m.sender ?: JSONObject.NULL) else JSONObject.NULL)

    private fun messages(conv: String): JSONObject {
        val list = ArrayList<JSONObject>()
        var title = "Conversation"
        var addresses: List<String> = emptyList()
        var rc: RcsStore.Conv? = null
        var group = false
        if (conv.startsWith("t:")) {
            val tid = conv.substring(2).toLong()
            addresses = repo.threadAddresses(tid)
            group = addresses.size > 1
            title = repo.titleFor(addresses)
            list.addAll(repo.messages(tid))
            rc = RcsStore.forThread(tid)
            rc?.msgs?.forEach { list.add(rcsMsgJson(it, group)) }
        } else if (conv.startsWith("r:")) {
            rc = RcsStore.get(conv.substring(2))
            if (rc != null) {
                title = rc.title; group = rc.isGroup
                addresses = listOfNotNull(rc.number)
                rc.msgs.forEach { list.add(rcsMsgJson(it, group)) }
            }
        }
        list.sortBy { it.getLong("date") }
        return JSONObject()
            .put("conv", JSONObject()
                .put("id", conv).put("title", title).put("addresses", JSONArray(addresses))
                .put("group", group)
                .put("canRcs", rc?.reply != null)
                .put("hasRcs", rc != null)
                .put("canSms", addresses.isNotEmpty()))
            .put("messages", JSONArray(list))
    }

    private fun part(id: Long): Response {
        if (id < 0) return err("bad id")
        val type = repo.partType(id) ?: return err("Not found", Response.Status.NOT_FOUND)
        val bytes = repo.openPart(id)?.use { it.readBytes() } ?: return err("Not found", Response.Status.NOT_FOUND)
        val r = newFixedLengthResponse(Response.Status.OK, type, ByteArrayInputStream(bytes), bytes.size.toLong())
        r.addHeader("Cache-Control", "private, max-age=86400")
        return r
    }

    private fun send(b: JSONObject): Response {
        val text = b.optString("text", "")
        val image = if (b.isNull("image")) "" else b.optString("image", "")
        val via = b.optString("via", "auto")
        val conv = b.optString("conv", "")
        if (text.isBlank() && image.isEmpty()) return err("Nothing to send")

        var addresses: List<String> = emptyList()
        var rc: RcsStore.Conv? = null
        var convId = conv
        when {
            conv.startsWith("t:") -> {
                val tid = conv.substring(2).toLong()
                addresses = repo.threadAddresses(tid)
                rc = RcsStore.forThread(tid)
            }
            conv.startsWith("r:") -> {
                rc = RcsStore.get(conv.substring(2))
                addresses = listOfNotNull(rc?.number)
            }
            else -> {
                val to = b.optJSONArray("to") ?: JSONArray()
                addresses = (0 until to.length()).map { to.getString(it).trim() }.filter { it.isNotEmpty() }
                if (addresses.isEmpty()) return err("Add who to send to")
            }
        }

        val wantRcs = image.isEmpty() && rc != null && rc.reply != null &&
            (via == "rcs" || (via == "auto" && addresses.isEmpty()))
        val rcsOnlyChat = conv.startsWith("r:") && addresses.isEmpty()

        if (wantRcs || (rcsOnlyChat && via != "sms")) {
            if (rc == null) return err("Chat not found")
            if (image.isNotEmpty()) return err("Pictures can't be sent into this RCS chat from the PC. Send it as a picture text instead.")
            val e = RcsStore.reply(ctx, rc, text)
            if (e != null) return err(e)
            Events.changed(RcsStore.convId(rc))
            return json(JSONObject().put("ok", true).put("conv", RcsStore.convId(rc)).put("via", "rcs"))
        }

        if (addresses.isEmpty()) return err("No phone number known for this chat")

        val img = if (image.isNotEmpty()) Sender.prepareImage(image) else null
        if (img != null || addresses.size > 1) {
            Sender.sendMms(ctx, addresses, text, img)
        } else {
            Sender.sendSms(ctx, addresses[0], text)
        }
        if (!convId.startsWith("t:")) {
            val tid = repo.threadIdFor(addresses)
            if (tid != null) {
                convId = "t:$tid"
                if (rc != null && rc.thread == null) { rc.thread = tid; RcsStore.relink(rc) }
            }
        }
        Events.changed(convId)
        return json(JSONObject().put("ok", true).put("conv", convId).put("via", if (img != null || addresses.size > 1) "mms" else "sms"))
    }
}
