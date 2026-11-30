package com.sire.textbridge

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject
import java.security.SecureRandom

/** Simple settings store. */
object Prefs {
    private fun sp(c: Context): SharedPreferences =
        c.getSharedPreferences("textbridge", Context.MODE_PRIVATE)

    fun homeSsid(c: Context): String? = sp(c).getString("home_ssid", null)
    fun setHomeSsid(c: Context, s: String?) = sp(c).edit().putString("home_ssid", s).apply()

    fun enabled(c: Context): Boolean = sp(c).getBoolean("enabled", false)
    fun setEnabled(c: Context, v: Boolean) = sp(c).edit().putBoolean("enabled", v).apply()

    fun pairCode(c: Context): String {
        var code = sp(c).getString("pair_code", null)
        if (code == null) code = newPairCode(c)
        return code
    }

    fun newPairCode(c: Context): String {
        val code = (100000 + SecureRandom().nextInt(900000)).toString()
        sp(c).edit().putString("pair_code", code).apply()
        return code
    }

    fun tokens(c: Context): Set<String> = sp(c).getStringSet("tokens", emptySet()) ?: emptySet()

    fun addToken(c: Context): String {
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        val t = bytes.joinToString("") { "%02x".format(it) }
        val set = HashSet(tokens(c)); set.add(t)
        sp(c).edit().putStringSet("tokens", set).apply()
        return t
    }

    fun clearTokens(c: Context) = sp(c).edit().remove("tokens").apply()
}

/** Event queue the PC long-polls. */
object Events {
    private val lock = Object()
    private var version = 0L
    private val items = ArrayDeque<Pair<Long, JSONObject>>()

    fun push(ev: JSONObject) {
        synchronized(lock) {
            version++
            items.addLast(version to ev)
            while (items.size > 300) items.removeFirst()
            lock.notifyAll()
        }
    }

    fun changed(conv: String? = null) {
        push(JSONObject().put("type", "changed").apply { if (conv != null) put("conv", conv) })
    }

    fun current(): Long = synchronized(lock) { version }

    /** Wait up to timeoutMs for events newer than since. */
    fun waitFor(since: Long, timeoutMs: Long): Pair<Long, List<JSONObject>> {
        val end = System.currentTimeMillis() + timeoutMs
        synchronized(lock) {
            while (version <= since) {
                val left = end - System.currentTimeMillis()
                if (left <= 0) break
                lock.wait(left)
            }
            if (since > version) return version to listOf(JSONObject().put("type", "reset"))
            val oldest = items.firstOrNull()?.first ?: (version + 1)
            if (since + 1 < oldest && version > since) {
                return version to listOf(JSONObject().put("type", "reset"))
            }
            return version to items.filter { it.first > since }.map { it.second }
        }
    }
}

object Status {
    @Volatile var serverRunning = false
    @Volatile var ip: String? = null
    @Volatile var currentSsid: String? = null
    @Volatile var lastPcSeen = 0L
}
