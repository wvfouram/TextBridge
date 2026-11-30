package com.sire.textbridge

import android.content.Context
import android.net.Uri
import android.provider.ContactsContract
import android.provider.Telephony
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** Reads SMS / MMS / contacts from the phone's message store. */
class SmsRepo(private val ctx: Context) {
    private val cr = ctx.contentResolver
    private val nameCache = ConcurrentHashMap<String, String>()

    companion object {
        fun norm(num: String?): String {
            if (num == null) return ""
            val d = num.filter { it.isDigit() }
            return if (d.length > 10) d.takeLast(10) else d
        }
    }

    // ---------- contacts ----------

    fun nameFor(number: String?): String? {
        if (number.isNullOrBlank()) return null
        val key = norm(number).ifEmpty { number }
        nameCache[key]?.let { return it.ifEmpty { null } }
        var name: String? = null
        try {
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
            cr.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) name = it.getString(0)
            }
        } catch (_: Exception) {}
        nameCache[key] = name ?: ""
        return name
    }

    fun numbersForName(name: String): List<String> {
        val out = ArrayList<String>()
        try {
            cr.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} = ?", arrayOf(name), null
            )?.use { while (it.moveToNext()) it.getString(0)?.let { n -> out.add(n) } }
        } catch (_: Exception) {}
        return out
    }

    fun searchContacts(q: String): JSONArray {
        val arr = JSONArray()
        if (q.isBlank()) return arr
        val seen = HashSet<String>()
        try {
            val uri = Uri.withAppendedPath(ContactsContract.CommonDataKinds.Phone.CONTENT_FILTER_URI, Uri.encode(q))
            cr.query(
                uri,
                arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
                null, null, null
            )?.use {
                while (it.moveToNext() && arr.length() < 25) {
                    val n = it.getString(1) ?: continue
                    if (!seen.add(norm(n))) continue
                    arr.put(JSONObject().put("name", it.getString(0) ?: n).put("number", n))
                }
            }
        } catch (_: Exception) {}
        return arr
    }

    // ---------- threads ----------

    private fun canonicalAddresses(): Map<Long, String> {
        val map = HashMap<Long, String>()
        try {
            cr.query(Uri.parse("content://mms-sms/canonical-addresses"), arrayOf("_id", "address"), null, null, null)?.use {
                while (it.moveToNext()) map[it.getLong(0)] = it.getString(1) ?: ""
            }
        } catch (_: Exception) {}
        return map
    }

    data class ThreadInfo(val id: Long, val date: Long, val snippet: String, val addresses: List<String>)

    fun threads(): List<ThreadInfo> {
        val addrs = canonicalAddresses()
        val out = ArrayList<ThreadInfo>()
        try {
            cr.query(
                Uri.parse("content://mms-sms/conversations?simple=true"),
                arrayOf("_id", "date", "snippet", "recipient_ids", "message_count"),
                null, null, "date DESC"
            )?.use {
                while (it.moveToNext()) {
                    if (it.getInt(4) == 0) continue
                    val ids = (it.getString(3) ?: "").split(" ").mapNotNull { s -> s.trim().toLongOrNull() }
                    out.add(ThreadInfo(it.getLong(0), it.getLong(1), it.getString(2) ?: "", ids.mapNotNull { id -> addrs[id] }))
                }
            }
        } catch (_: Exception) {}
        return out
    }

    fun threadAddresses(threadId: Long): List<String> =
        threads().firstOrNull { it.id == threadId }?.addresses ?: emptyList()

    fun findThreadForNumber(number: String): Long? {
        val n = norm(number)
        if (n.isEmpty()) return null
        return threads().firstOrNull { t -> t.addresses.size == 1 && norm(t.addresses[0]) == n }?.id
    }

    fun threadIdFor(addresses: List<String>): Long? = try {
        Telephony.Threads.getOrCreateThreadId(ctx, addresses.toSet())
    } catch (_: Exception) { null }

    fun titleFor(addresses: List<String>): String =
        if (addresses.isEmpty()) "Unknown"
        else addresses.joinToString(", ") { nameFor(it) ?: it }

    // ---------- messages ----------

    fun messages(threadId: Long, limit: Int = 300): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        val group = threadAddresses(threadId).size > 1
        try {
            cr.query(
                Uri.parse("content://sms"),
                arrayOf("_id", "address", "body", "date", "type"),
                "thread_id = ?", arrayOf(threadId.toString()), "date DESC LIMIT $limit"
            )?.use {
                while (it.moveToNext()) {
                    val type = it.getInt(4)
                    val out1 = type != Telephony.Sms.MESSAGE_TYPE_INBOX
                    val addr = it.getString(1)
                    out.add(JSONObject()
                        .put("id", "s" + it.getLong(0))
                        .put("date", it.getLong(3))
                        .put("out", out1)
                        .put("text", it.getString(2) ?: "")
                        .put("kind", "sms")
                        .put("failed", type == Telephony.Sms.MESSAGE_TYPE_FAILED)
                        .put("sender", if (!out1 && group) (nameFor(addr) ?: addr) else JSONObject.NULL))
                }
            }
        } catch (_: Exception) {}
        try {
            cr.query(
                Uri.parse("content://mms"),
                arrayOf("_id", "date", "msg_box", "m_type"),
                "thread_id = ?", arrayOf(threadId.toString()), "date DESC LIMIT $limit"
            )?.use {
                while (it.moveToNext()) {
                    val id = it.getLong(0)
                    val box = it.getInt(2)
                    val out1 = box != Telephony.Mms.MESSAGE_BOX_INBOX
                    val mtype = it.getInt(3)
                    val parts = JSONArray()
                    val text = StringBuilder()
                    if (mtype == 130) {
                        text.append("(Picture message not downloaded yet - open it on the phone)")
                    } else {
                        readParts(id, parts, text)
                    }
                    var sender: Any = JSONObject.NULL
                    if (!out1 && group) {
                        val a = mmsFrom(id)
                        if (a != null) sender = nameFor(a) ?: a
                    }
                    out.add(JSONObject()
                        .put("id", "m$id")
                        .put("date", it.getLong(1) * 1000L)
                        .put("out", out1)
                        .put("text", text.toString())
                        .put("kind", "mms")
                        .put("parts", parts)
                        .put("sender", sender))
                }
            }
        } catch (_: Exception) {}
        return out
    }

    private fun readParts(mmsId: Long, parts: JSONArray, text: StringBuilder) {
        try {
            cr.query(
                Uri.parse("content://mms/part"),
                arrayOf("_id", "ct", "text", "_data"),
                "mid = ?", arrayOf(mmsId.toString()), null
            )?.use {
                while (it.moveToNext()) {
                    val pid = it.getLong(0)
                    val ct = it.getString(1) ?: ""
                    when {
                        ct == "application/smil" -> {}
                        ct.startsWith("text/plain") -> {
                            val t = it.getString(2) ?: if (it.getString(3) != null) readPartText(pid) else ""
                            if (t.isNotEmpty()) { if (text.isNotEmpty()) text.append("\n"); text.append(t) }
                        }
                        ct.startsWith("image/") || ct.startsWith("video/") || ct.startsWith("audio/") ->
                            parts.put(JSONObject().put("id", pid).put("type", ct))
                    }
                }
            }
        } catch (_: Exception) {}
    }

    private fun readPartText(partId: Long): String = try {
        cr.openInputStream(Uri.parse("content://mms/part/$partId"))?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
    } catch (_: Exception) { "" }

    fun mmsFrom(mmsId: Long): String? {
        try {
            cr.query(Uri.parse("content://mms/$mmsId/addr"), arrayOf("address", "type"), "type = 137", null, null)?.use {
                if (it.moveToFirst()) return it.getString(0)
            }
        } catch (_: Exception) {}
        return null
    }

    fun partType(partId: Long): String? {
        try {
            cr.query(Uri.parse("content://mms/part"), arrayOf("ct"), "_id = ?", arrayOf(partId.toString()), null)?.use {
                if (it.moveToFirst()) return it.getString(0)
            }
        } catch (_: Exception) {}
        return null
    }

    fun openPart(partId: Long) = cr.openInputStream(Uri.parse("content://mms/part/$partId"))

    // ---------- new message detection ----------

    fun maxSmsId(): Long = maxId("content://sms")
    fun maxMmsId(): Long = maxId("content://mms")

    private fun maxId(u: String): Long {
        try {
            cr.query(Uri.parse(u), arrayOf("_id"), null, null, "_id DESC LIMIT 1")?.use {
                if (it.moveToFirst()) return it.getLong(0)
            }
        } catch (_: Exception) {}
        return 0
    }

    data class NewMsg(val threadId: Long, val from: String, val text: String)

    fun inboundSmsAfter(id: Long): List<Pair<Long, NewMsg>> {
        val out = ArrayList<Pair<Long, NewMsg>>()
        try {
            cr.query(Uri.parse("content://sms"), arrayOf("_id", "thread_id", "address", "body", "type"),
                "_id > ?", arrayOf(id.toString()), "_id ASC")?.use {
                while (it.moveToNext()) {
                    val rid = it.getLong(0)
                    if (it.getInt(4) == Telephony.Sms.MESSAGE_TYPE_INBOX)
                        out.add(rid to NewMsg(it.getLong(1), it.getString(2) ?: "", it.getString(3) ?: ""))
                    else out.add(rid to NewMsg(-1, "", ""))
                }
            }
        } catch (_: Exception) {}
        return out
    }

    fun inboundMmsAfter(id: Long): List<Pair<Long, NewMsg>> {
        val out = ArrayList<Pair<Long, NewMsg>>()
        try {
            cr.query(Uri.parse("content://mms"), arrayOf("_id", "thread_id", "msg_box"),
                "_id > ?", arrayOf(id.toString()), "_id ASC")?.use {
                while (it.moveToNext()) {
                    val mid = it.getLong(0)
                    if (it.getInt(2) == Telephony.Mms.MESSAGE_BOX_INBOX) {
                        val parts = JSONArray(); val t = StringBuilder()
                        readParts(mid, parts, t)
                        val body = if (t.isNotEmpty()) t.toString() else if (parts.length() > 0) "Picture" else "Picture message"
                        out.add(mid to NewMsg(it.getLong(1), mmsFrom(mid) ?: "", body))
                    } else out.add(mid to NewMsg(-1, "", ""))
                }
            }
        } catch (_: Exception) {}
        return out
    }

    /**
     * True if an SMS/MMS with this text (or, for pictures, from this sender name)
     * exists near this time. Used to tell RCS notifications apart from SMS ones.
     */
    fun existsInProvider(text: String, timeMs: Long, senderName: String?, outgoing: Boolean): Boolean {
        val win = 180_000L
        val lo = timeMs - win; val hi = timeMs + win
        try {
            cr.query(Uri.parse("content://sms"), arrayOf("_id"),
                "date BETWEEN ? AND ? AND body = ?", arrayOf(lo.toString(), hi.toString(), text), null)?.use {
                if (it.count > 0) return true
            }
        } catch (_: Exception) {}
        try {
            cr.query(Uri.parse("content://mms"), arrayOf("_id", "msg_box"),
                "date BETWEEN ? AND ?", arrayOf((lo / 1000).toString(), (hi / 1000).toString()), null)?.use {
                while (it.moveToNext()) {
                    val mid = it.getLong(0)
                    val parts = JSONArray(); val t = StringBuilder()
                    readParts(mid, parts, t)
                    if (t.toString().trim() == text.trim()) return true
                    val inbound = it.getInt(1) == Telephony.Mms.MESSAGE_BOX_INBOX
                    if (parts.length() > 0 && inbound && !outgoing && senderName != null) {
                        val from = mmsFrom(mid)
                        val nm = nameFor(from) ?: from
                        if (nm != null && nm.equals(senderName, ignoreCase = true)) return true
                    }
                    if (parts.length() > 0 && !inbound && outgoing) return true
                }
            }
        } catch (_: Exception) {}
        return false
    }
}
