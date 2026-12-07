package com.phonedrop.app

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class RemoteFile(val name: String, val size: Long, val modified: Long)

class WrongKeyException : IOException("This phone's access key no longer matches the PC. Scan the QR code again.")

/** Talks to the Phone Drop server running on the PC. */
class Api(val base: String, val key: String) {

    val host: String get() = base.substringAfter("://").substringBefore(':')

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    fun url(path: String, extra: String = "") = "$base/api/$path?k=${enc(key)}$extra"

    private fun open(path: String, extra: String = "", method: String = "GET", readTimeout: Int = 10_000): HttpURLConnection {
        val c = URL(url(path, extra)).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 4_000
        c.readTimeout = readTimeout
        c.useCaches = false
        return c
    }

    private fun readBody(c: HttpURLConnection): String {
        val code = c.responseCode
        if (code == 403) throw WrongKeyException()
        if (code >= 300) {
            val msg = c.errorStream?.bufferedReader()?.use { it.readText() }
                ?.let { runCatching { JSONObject(it).optString("error") }.getOrNull() }
            throw IOException(msg?.takeIf { it.isNotBlank() } ?: "PC answered with error $code")
        }
        return c.inputStream.bufferedReader().use { it.readText() }
    }

    fun files(): List<RemoteFile> {
        val arr = JSONArray(readBody(open("files")))
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            RemoteFile(o.getString("name"), o.getLong("size"), o.getLong("modified"))
        }
    }

    fun delete(name: String) {
        readBody(open("files", "&name=${enc(name)}", "DELETE"))
    }

    fun downloadUrl(name: String) = url("download", "&name=${enc(name)}")

    /** Streams [input] to the PC. Returns the name the PC saved it under. */
    fun upload(name: String, size: Long, input: InputStream, progress: (Long) -> Unit): String {
        val c = open("upload", "&name=${enc(name)}", "PUT", readTimeout = 60_000)
        c.doOutput = true
        c.setFixedLengthStreamingMode(size)
        c.setRequestProperty("Content-Type", "application/octet-stream")
        c.outputStream.use { out ->
            val buf = ByteArray(64 * 1024)
            var sent = 0L
            while (true) {
                val r = input.read(buf)
                if (r < 0) break
                out.write(buf, 0, r)
                sent += r
                progress(sent)
            }
        }
        return JSONObject(readBody(c)).optString("name", name)
    }
}
