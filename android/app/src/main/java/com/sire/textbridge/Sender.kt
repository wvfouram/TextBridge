package com.sire.textbridge

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.telephony.SmsManager
import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID

object Sender {
    private fun smsManager(ctx: Context): SmsManager =
        if (Build.VERSION.SDK_INT >= 31) ctx.getSystemService(SmsManager::class.java)
        else @Suppress("DEPRECATION") SmsManager.getDefault()

    private fun sentIntent(ctx: Context, kind: String, req: Int): PendingIntent {
        val i = Intent(ctx, SentReceiver::class.java).putExtra("kind", kind)
        return PendingIntent.getBroadcast(ctx, req, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    fun sendSms(ctx: Context, to: String, text: String) {
        val sm = smsManager(ctx)
        val parts = sm.divideMessage(text)
        val req = (System.currentTimeMillis() and 0xffffff).toInt()
        if (parts.size <= 1) {
            sm.sendTextMessage(to, null, text, sentIntent(ctx, "sms", req), null)
        } else {
            val intents = ArrayList<PendingIntent>()
            for (i in parts.indices) intents.add(sentIntent(ctx, "sms", req + i))
            sm.sendMultipartTextMessage(to, null, parts, intents, null)
        }
    }

    /** Turn a browser data URL into a carrier-friendly JPEG. */
    fun prepareImage(dataUrl: String): Pair<ByteArray, String> {
        val comma = dataUrl.indexOf(',')
        val raw = Base64.decode(if (comma >= 0) dataUrl.substring(comma + 1) else dataUrl, Base64.DEFAULT)
        val header = if (comma >= 0) dataUrl.substring(0, comma) else ""
        if (header.contains("image/gif") && raw.size < 900_000) return raw to "image/gif"
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        var sample = 1
        while (bounds.outWidth / sample > 3200 || bounds.outHeight / sample > 3200) sample *= 2
        val bmp0 = BitmapFactory.decodeByteArray(raw, 0, raw.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: throw IllegalArgumentException("That file is not a picture the phone can read.")
        var maxDim = 1600
        var quality = 85
        while (true) {
            val scale = minOf(1f, maxDim.toFloat() / maxOf(bmp0.width, bmp0.height))
            val bmp = if (scale < 1f) Bitmap.createScaledBitmap(bmp0, (bmp0.width * scale).toInt(), (bmp0.height * scale).toInt(), true) else bmp0
            val bos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, quality, bos)
            val bytes = bos.toByteArray()
            if (bytes.size <= 600_000 || maxDim <= 480) return bytes to "image/jpeg"
            if (quality > 60) quality -= 10 else { maxDim = (maxDim * 0.75).toInt(); quality = 80 }
        }
    }

    fun sendMms(ctx: Context, to: List<String>, text: String, image: Pair<ByteArray, String>?) {
        val pdu = MmsPdu.sendReq(to, text, image)
        val dir = File(ctx.cacheDir, "mms").apply { mkdirs() }
        dir.listFiles()?.forEach { if (System.currentTimeMillis() - it.lastModified() > 3_600_000) it.delete() }
        val name = UUID.randomUUID().toString() + ".pdu"
        File(dir, name).writeBytes(pdu)
        val uri = Uri.parse("content://com.sire.textbridge.mmsfiles/$name")
        val req = (System.currentTimeMillis() and 0xffffff).toInt()
        smsManager(ctx).sendMultimediaMessage(ctx, uri, null, null, sentIntent(ctx, "mms", req))
    }
}

/** Builds an MMS m-send-req PDU (OMA MMS 1.2 / WAP WSP encoding). */
object MmsPdu {
    private class W {
        val b = ByteArrayOutputStream()
        fun oct(v: Int) { b.write(v and 0xff) }
        fun bytes(x: ByteArray) { b.write(x, 0, x.size) }
        fun text(s: String) {
            val x = s.toByteArray(Charsets.UTF_8)
            if (x.isNotEmpty() && (x[0].toInt() and 0xff) >= 0x80) oct(0x7f)
            bytes(x); oct(0)
        }
        fun quoted(s: String) { oct(0x22); bytes(s.toByteArray(Charsets.UTF_8)); oct(0) }
        fun uintvar(v0: Long) {
            var v = v0
            val tmp = ArrayList<Int>()
            tmp.add((v and 0x7f).toInt()); v = v shr 7
            while (v > 0) { tmp.add(((v and 0x7f) or 0x80).toInt()); v = v shr 7 }
            for (i in tmp.indices.reversed()) oct(tmp[i])
        }
        fun valueLength(len: Int) { if (len < 31) oct(len) else { oct(31); uintvar(len.toLong()) } }
        fun size() = b.size()
        fun toArray(): ByteArray = b.toByteArray()
    }

    private fun normalizeAddr(a: String): String {
        val t = a.trim()
        if (t.contains("@")) return t
        val digits = t.filter { it.isDigit() || it == '+' }
        return "$digits/TYPE=PLMN"
    }

    private class Part(val ct: String, val charsetUtf8: Boolean, val name: String, val cid: String, val data: ByteArray)

    fun sendReq(to: List<String>, text: String, image: Pair<ByteArray, String>?): ByteArray {
        val parts = ArrayList<Part>()
        val imgName = if (image != null) (if (image.second == "image/gif") "image0.gif" else "image0.jpg") else null
        val smil = StringBuilder()
        smil.append("<smil><head><layout><root-layout/>")
        smil.append("<region id=\"Image\" fit=\"meet\" top=\"0\" left=\"0\" height=\"80%\" width=\"100%\"/>")
        smil.append("<region id=\"Text\" top=\"80%\" left=\"0\" height=\"20%\" width=\"100%\"/>")
        smil.append("</layout></head><body><par dur=\"5000ms\">")
        if (imgName != null) smil.append("<img src=\"$imgName\" region=\"Image\"/>")
        if (text.isNotEmpty()) smil.append("<text src=\"text0.txt\" region=\"Text\"/>")
        smil.append("</par></body></smil>")
        parts.add(Part("application/smil", true, "smil.xml", "<smil>", smil.toString().toByteArray(Charsets.UTF_8)))
        if (image != null) parts.add(Part(image.second, false, imgName!!, "<image0>", image.first))
        if (text.isNotEmpty()) parts.add(Part("text/plain", true, "text0.txt", "<text0>", text.toByteArray(Charsets.UTF_8)))

        val w = W()
        w.oct(0x8C); w.oct(0x80)                                  // X-Mms-Message-Type: m-send-req
        w.oct(0x98); w.text("T" + java.lang.Long.toHexString(System.currentTimeMillis())) // Transaction-ID
        w.oct(0x8D); w.oct(0x92)                                  // MMS-Version 1.2
        w.oct(0x85); val now = System.currentTimeMillis() / 1000  // Date (long integer)
        run {
            val dateBytes = ArrayList<Int>(); var d = now
            while (d > 0) { dateBytes.add(0, (d and 0xff).toInt()); d = d shr 8 }
            w.oct(dateBytes.size); dateBytes.forEach { w.oct(it) }
        }
        w.oct(0x89); w.oct(0x01); w.oct(0x81)                     // From: insert-address-token
        for (a in to) { w.oct(0x97); w.text(normalizeAddr(a)) }   // To
        w.oct(0x8A); w.oct(0x80)                                  // Message-Class: personal
        w.oct(0x8F); w.oct(0x81)                                  // Priority: normal
        w.oct(0x86); w.oct(0x81)                                  // Delivery-Report: no
        w.oct(0x90); w.oct(0x81)                                  // Read-Report: no

        // Content-Type: application/vnd.wap.multipart.related; start=<smil>; type=application/smil
        val ctv = W()
        ctv.oct(0xB3)
        ctv.oct(0x8A); ctv.text("<smil>")
        ctv.oct(0x89); ctv.text("application/smil")
        w.oct(0x84); w.valueLength(ctv.size()); w.bytes(ctv.toArray())

        // Multipart body
        w.uintvar(parts.size.toLong())
        for (p in parts) {
            val hdr = W()
            val pct = W()
            when (p.ct) {
                "text/plain" -> pct.oct(0x83)
                "application/smil" -> pct.text("application/smil")
                "image/jpeg" -> pct.oct(0x9E)
                "image/gif" -> pct.oct(0x9D)
                "image/png" -> pct.oct(0xA0)
                else -> pct.text(p.ct)
            }
            if (p.charsetUtf8) { pct.oct(0x81); pct.oct(0xEA) }  // charset=utf-8
            pct.oct(0x85); pct.text(p.name)                       // name
            hdr.valueLength(pct.size()); hdr.bytes(pct.toArray())
            hdr.oct(0xC0); hdr.quoted(p.cid)                      // Content-ID
            hdr.oct(0x8E); hdr.text(p.name)                       // Content-Location
            w.uintvar(hdr.size().toLong())
            w.uintvar(p.data.size.toLong())
            w.bytes(hdr.toArray())
            w.bytes(p.data)
        }
        return w.toArray()
    }
}

/** Serves the MMS PDU file to the phone's MMS service. */
class MmsFileProvider : ContentProvider() {
    override fun onCreate() = true
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val name = uri.lastPathSegment ?: throw FileNotFoundException()
        if (name.contains("/") || name.contains("..")) throw FileNotFoundException()
        val f = File(File(context!!.cacheDir, "mms"), name)
        if (!f.exists()) throw FileNotFoundException()
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
    }
    override fun query(u: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun getType(uri: Uri) = "application/vnd.wap.mms-message"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
}

class SentReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val kind = intent.getStringExtra("kind") ?: "sms"
        if (resultCode != android.app.Activity.RESULT_OK) {
            Events.push(JSONObject().put("type", "sendfail").put("kind", kind).put("code", resultCode))
        }
        Events.changed()
    }
}
