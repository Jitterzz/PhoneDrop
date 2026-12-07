package com.phonedrop.app

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/** Upload queue that outlives screen rotation; sends one file at a time. */
object Uploads {
    enum class State { WAITING, SENDING, DONE, FAILED }

    class Job(val name: String, var total: Long) {
        @Volatile var sent = 0L
        @Volatile var state = State.WAITING
        @Volatile var error: String? = null
        @Volatile var startedAt = 0L
        @Volatile var finishedAt = 0L
    }

    val jobs = CopyOnWriteArrayList<Job>()
    var listener: ((filesChanged: Boolean) -> Unit)? = null

    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var lastPing = 0L

    private fun changed(filesChanged: Boolean = false, throttle: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (throttle && now - lastPing < 150) return
        lastPing = now
        main.post { listener?.invoke(filesChanged) }
    }

    fun enqueueUris(ctx: Context, api: Api, uris: List<Uri>) {
        val app = ctx.applicationContext
        for (uri in uris) {
            val (name, size) = meta(app, uri)
            val job = Job(name, size)
            jobs.add(0, job)
            worker.execute { run(app, api, job) { app.contentResolver.openInputStream(uri) } }
        }
        changed()
    }

    /** Shared text (e.g. a link) becomes a small .txt file on the PC. */
    fun enqueueText(ctx: Context, api: Api, text: String) {
        val app = ctx.applicationContext
        val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH.mm.ss", java.util.Locale.US).format(java.util.Date())
        val file = File(app.cacheDir, "Note $stamp.txt").apply { writeText(text) }
        val job = Job(file.name, file.length())
        jobs.add(0, job)
        worker.execute { run(app, api, job) { file.inputStream() }; file.delete() }
        changed()
    }

    fun clearFinished() {
        val cutoff = SystemClock.elapsedRealtime() - 4000
        jobs.removeIf { it.state == State.DONE && it.finishedAt < cutoff }
    }

    private fun meta(ctx: Context, uri: Uri): Pair<String, Long> {
        var name: String? = null
        var size = -1L
        runCatching {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (ni >= 0) name = c.getString(ni)
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
        }
        return (name ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file") to size
    }

    private fun run(ctx: Context, api: Api, job: Job, opener: () -> java.io.InputStream?) {
        job.state = State.SENDING
        job.startedAt = SystemClock.elapsedRealtime()
        changed()
        var temp: File? = null
        try {
            // The server needs the size up front; if the source app didn't say, copy it first.
            if (job.total < 0) {
                val t = File.createTempFile("upload", null, ctx.cacheDir)
                temp = t
                (opener() ?: throw IOException("Couldn't open the file")).use { i -> t.outputStream().use { i.copyTo(it) } }
                job.total = t.length()
            }
            val input = if (temp != null) temp.inputStream() else opener() ?: throw IOException("Couldn't open the file")
            input.use {
                api.upload(job.name, job.total, it) { sent -> job.sent = sent; changed(throttle = true) }
            }
            job.sent = job.total
            job.state = State.DONE
        } catch (e: Exception) {
            job.state = State.FAILED
            job.error = when (e) {
                is ConnectException, is SocketTimeoutException -> "PC not reachable"
                else -> e.message ?: "Failed"
            }
        } finally {
            temp?.delete()
            job.finishedAt = SystemClock.elapsedRealtime()
        }
        changed(filesChanged = true)
    }
}
