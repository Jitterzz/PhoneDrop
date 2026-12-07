package com.phonedrop.app

import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.webkit.MimeTypeMap
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private val io = Executors.newCachedThreadPool()
    private val main = Handler(Looper.getMainLooper())
    private var api: Api? = null
    private var lastFiles: List<RemoteFile>? = null
    private var pendingShare: Intent? = null
    private var resumed = false

    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var connectCard: View
    private lateinit var sendCard: View
    private lateinit var filesCard: View
    private lateinit var uploadList: LinearLayout
    private lateinit var fileList: LinearLayout
    private lateinit var fileCount: TextView
    private lateinit var emptyText: TextView
    private lateinit var footer: TextView
    private lateinit var updateCard: View

    private val poll = object : Runnable {
        override fun run() {
            refreshFiles()
            main.postDelayed(this, 3000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusDot = findViewById(R.id.statusDot)
        statusText = findViewById(R.id.statusText)
        connectCard = findViewById(R.id.connectCard)
        sendCard = findViewById(R.id.sendCard)
        filesCard = findViewById(R.id.filesCard)
        uploadList = findViewById(R.id.uploadList)
        fileList = findViewById(R.id.fileList)
        fileCount = findViewById(R.id.fileCount)
        emptyText = findViewById(R.id.emptyText)
        footer = findViewById(R.id.footer)
        updateCard = findViewById(R.id.updateCard)

        findViewById<Button>(R.id.scanBtn).setOnClickListener { scanQr() }
        findViewById<Button>(R.id.typeBtn).setOnClickListener { typeAddress() }
        findViewById<Button>(R.id.sendBtn).setOnClickListener { pickFiles() }
        footer.setOnClickListener { confirmDisconnect() }

        api = Prefs.api(this)
        showPaired()
        handleShare(intent)
        checkForUpdate()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        Uploads.listener = { filesChanged -> renderUploads(); if (filesChanged) refreshFiles() }
        renderUploads()
        main.post(poll)
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        Uploads.listener = null
        main.removeCallbacks(poll)
    }

    // ---------- pairing ----------

    private fun showPaired() {
        val a = api
        connectCard.visibility = if (a == null) View.VISIBLE else View.GONE
        sendCard.visibility = if (a == null) View.GONE else View.VISIBLE
        filesCard.visibility = if (a == null) View.GONE else View.VISIBLE
        footer.visibility = if (a == null) View.GONE else View.VISIBLE
        if (a == null) setStatus(null, "Not connected")
        else footer.text = "Paired with PC at ${a.host}  ·  Disconnect"
    }

    private fun scanQr() {
        val options = GmsBarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .build()
        GmsBarcodeScanning.getClient(this, options).startScan()
            .addOnSuccessListener { code -> pair(code.rawValue ?: "") }
            .addOnFailureListener {
                Toast.makeText(this, "The scanner isn't ready yet. Try again in a moment, or type the address.", Toast.LENGTH_LONG).show()
            }
    }

    private fun typeAddress() {
        val input = EditText(this).apply {
            hint = "192.168.1.79:8765/?k=…"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine()
        }
        val box = FrameLayout(this).apply {
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        AlertDialog.Builder(this, R.style.Dialog)
            .setTitle("Type the address")
            .setMessage("Copy it exactly as it's shown under the QR code on your PC.")
            .setView(box)
            .setPositiveButton("Connect") { _, _ -> pair(input.text.toString()) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun pair(text: String) {
        val candidate = Prefs.parsePairing(text)
        if (candidate == null) {
            Toast.makeText(this, "That isn't a Phone Drop address. Scan the QR code on your PC.", Toast.LENGTH_LONG).show()
            return
        }
        setStatus(null, "Connecting…")
        io.execute {
            val error = runCatching { candidate.files() }.exceptionOrNull()
            main.post {
                if (error != null) {
                    setStatus(false, "Couldn't connect")
                    AlertDialog.Builder(this, R.style.Dialog)
                        .setTitle("Couldn't reach your PC")
                        .setMessage("Check that Phone Drop is running on the PC and that both are on the same Wi-Fi.\n\n(${error.message ?: error.javaClass.simpleName})")
                        .setPositiveButton("OK", null)
                        .show()
                    return@post
                }
                Prefs.save(this, candidate)
                api = candidate
                lastFiles = null
                showPaired()
                refreshFiles()
                pendingShare?.let { pendingShare = null; handleShare(it) }
            }
        }
    }

    private fun confirmDisconnect() {
        AlertDialog.Builder(this, R.style.Dialog)
            .setTitle("Disconnect from this PC?")
            .setMessage("You can pair again any time by scanning the QR code.")
            .setPositiveButton("Disconnect") { _, _ ->
                Prefs.clear(this)
                api = null
                fileList.removeAllViews()
                showPaired()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------- sending ----------

    private fun pickFiles() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*")
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        startActivityForResult(i, REQ_PICK)
    }

    @Deprecated("Activity result API needs AndroidX; this app has none.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK || resultCode != RESULT_OK || data == null) return
        val uris = mutableListOf<Uri>()
        data.clipData?.let { clip -> for (i in 0 until clip.itemCount) uris += clip.getItemAt(i).uri }
        if (uris.isEmpty()) data.data?.let { uris += it }
        send(uris)
    }

    @Suppress("DEPRECATION")
    private fun handleShare(intent: Intent?) {
        if (intent == null) return
        val uris = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
            Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM) ?: emptyList()
            else -> return
        }
        val text = intent.getStringExtra(Intent.EXTRA_TEXT)
        setIntent(Intent(this, MainActivity::class.java)) // don't resend on rotation
        val a = api
        if (a == null) {
            pendingShare = intent
            Toast.makeText(this, "Connect to your PC first, then it'll send right away.", Toast.LENGTH_LONG).show()
            return
        }
        when {
            uris.isNotEmpty() -> send(uris)
            !text.isNullOrBlank() -> Uploads.enqueueText(this, a, text)
        }
    }

    private fun send(uris: List<Uri>) {
        val a = api ?: return
        if (uris.isNotEmpty()) Uploads.enqueueUris(this, a, uris)
    }

    private fun renderUploads() {
        Uploads.clearFinished()
        val jobs = Uploads.jobs
        // Re-use rows so progress bars don't flicker.
        while (uploadList.childCount > jobs.size) uploadList.removeViewAt(uploadList.childCount - 1)
        while (uploadList.childCount < jobs.size)
            uploadList.addView(LayoutInflater.from(this).inflate(R.layout.item_upload, uploadList, false))
        val now = SystemClock.elapsedRealtime()
        jobs.forEachIndexed { i, job ->
            val row = uploadList.getChildAt(i)
            row.findViewById<TextView>(R.id.name).text = job.name
            val bar = row.findViewById<ProgressBar>(R.id.progress)
            val label = row.findViewById<TextView>(R.id.progressText)
            val frac = if (job.total > 0) job.sent.toDouble() / job.total else 0.0
            bar.progress = (frac * 1000).toInt()
            bar.progressTintList = ColorStateList.valueOf(getColor(if (job.state == Uploads.State.FAILED) R.color.danger else R.color.accent))
            label.setTextColor(getColor(if (job.state == Uploads.State.FAILED) R.color.danger else R.color.muted))
            label.text = when (job.state) {
                Uploads.State.WAITING -> "Waiting"
                Uploads.State.DONE -> "Sent ✓"
                Uploads.State.FAILED -> job.error ?: "Failed"
                Uploads.State.SENDING -> {
                    val secs = (now - job.startedAt) / 1000.0
                    val speed = if (secs > 1) " · " + Formatter.formatShortFileSize(this, (job.sent / secs).toLong()) + "/s" else ""
                    "${(frac * 100).toInt()}%$speed"
                }
            }
        }
        // Clear "Sent ✓" rows a few seconds after they finish.
        main.removeCallbacks(sweep)
        if (jobs.any { it.state == Uploads.State.DONE }) main.postDelayed(sweep, 4100)
    }

    private val sweep = Runnable { if (resumed) renderUploads() }

    // ---------- files on the PC ----------

    private fun refreshFiles() {
        val a = api ?: return
        io.execute {
            val result = runCatching { a.files() }
            main.post {
                if (a !== api) return@post
                result.onSuccess { files ->
                    setStatus(true, "Connected to PC")
                    if (files != lastFiles) { lastFiles = files; renderFiles(a, files) }
                }.onFailure { e ->
                    if (e is WrongKeyException) setStatus(false, "Scan the QR code again")
                    else setStatus(false, "PC not reachable")
                }
            }
        }
    }

    private fun renderFiles(a: Api, files: List<RemoteFile>) {
        fileList.removeAllViews()
        emptyText.visibility = if (files.isEmpty()) View.VISIBLE else View.GONE
        fileCount.text = if (files.isEmpty()) "" else "${files.size} file${if (files.size == 1) "" else "s"}"
        val inflater = LayoutInflater.from(this)
        for (f in files) {
            val row = inflater.inflate(R.layout.item_file, fileList, false)
            row.findViewById<TextView>(R.id.ext).text = f.name.substringAfterLast('.', "file").take(4)
            row.findViewById<TextView>(R.id.name).text = f.name
            row.findViewById<TextView>(R.id.meta).text =
                Formatter.formatShortFileSize(this, f.size) + "  ·  " +
                DateUtils.getRelativeTimeSpanString(f.modified, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
            row.findViewById<ImageButton>(R.id.download).setOnClickListener { download(a, f) }
            row.findViewById<ImageButton>(R.id.delete).setOnClickListener { confirmDelete(a, f) }
            fileList.addView(row)
        }
    }

    private fun download(a: Api, f: RemoteFile) {
        val ext = f.name.substringAfterLast('.', "").lowercase()
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        val dm = getSystemService(DownloadManager::class.java)
        dm.enqueue(
            DownloadManager.Request(Uri.parse(a.downloadUrl(f.name)))
                .setTitle(f.name)
                .setMimeType(mime)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "Phone Drop/${f.name}")
        )
        Toast.makeText(this, "Saving to Downloads › Phone Drop", Toast.LENGTH_SHORT).show()
    }

    private fun confirmDelete(a: Api, f: RemoteFile) {
        AlertDialog.Builder(this, R.style.Dialog)
            .setTitle("Delete from your PC?")
            .setMessage("“${f.name}” will be removed from the Shared folder on your PC.")
            .setPositiveButton("Delete") { _, _ ->
                io.execute {
                    val r = runCatching { a.delete(f.name) }
                    main.post {
                        r.onFailure { Toast.makeText(this, it.message ?: "Couldn't delete", Toast.LENGTH_LONG).show() }
                        refreshFiles()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------- status & updates ----------

    private fun setStatus(ok: Boolean?, text: String) {
        statusText.text = text
        val color = when (ok) { true -> R.color.ok; false -> R.color.danger; null -> R.color.muted }
        statusDot.backgroundTintList = ColorStateList.valueOf(getColor(color))
    }

    private fun checkForUpdate() {
        io.execute {
            val rel = Updater.check() ?: return@execute
            main.post {
                updateCard.visibility = View.VISIBLE
                findViewById<TextView>(R.id.updateText).text = "Version ${rel.versionName} is ready (you have ${BuildConfig.VERSION_NAME})"
                findViewById<Button>(R.id.updateBtn).setOnClickListener { Updater.install(this, rel) }
            }
        }
    }

    companion object {
        private const val REQ_PICK = 1
    }
}
