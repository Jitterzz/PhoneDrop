package com.phonedrop.app

import android.content.Context
import android.net.Uri

/** Remembers which PC this phone is paired with. */
object Prefs {
    private fun sp(c: Context) = c.getSharedPreferences("phonedrop", Context.MODE_PRIVATE)

    fun api(c: Context): Api? {
        val base = sp(c).getString("base", null) ?: return null
        val key = sp(c).getString("key", null) ?: return null
        return Api(base, key)
    }

    fun save(c: Context, api: Api) {
        sp(c).edit().putString("base", api.base).putString("key", api.key).apply()
    }

    fun clear(c: Context) {
        sp(c).edit().clear().apply()
    }

    /** Turns the QR code / typed address ("http://192.168.1.79:8765/?k=abc") into an Api. */
    fun parsePairing(text: String): Api? {
        var t = text.trim()
        if (t.isEmpty()) return null
        if (!t.startsWith("http://") && !t.startsWith("https://")) t = "http://$t"
        val uri = Uri.parse(t)
        val key = uri.getQueryParameter("k")?.takeIf { it.isNotBlank() } ?: return null
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
        val port = if (uri.port > 0) uri.port else 8765
        return Api("${uri.scheme}://$host:$port", key)
    }
}
