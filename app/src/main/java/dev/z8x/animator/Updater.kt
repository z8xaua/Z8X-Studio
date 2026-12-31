package dev.z8x.animator

import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.util.concurrent.Executors

private const val APK_TYPE = "application/vnd.android.package-archive"
private const val NO_DOWNLOAD = -1L

/** Only show prompts while the editor is visible. DownloadManager owns background transfers. */
class Updater(private val activity: Activity) {
    private val app = activity.applicationContext
    private val prefs = app.getSharedPreferences("updates", Context.MODE_PRIVATE)
    private val manager get() = checkNotNull(app.getSystemService(DownloadManager::class.java)) {
        "Android downloads are unavailable."
    }
    private val downloadId get() = prefs.getLong("download", NO_DOWNLOAD)
    private val main = Handler(Looper.getMainLooper())
    private var resumed = false
    private var firstResume = true
    private var pendingOffer: Release? = null
    private var checking = false
    private var manualCheck = false
    private var polling = false
    private var dialog: AlertDialog? = null
    private var bar: ProgressBar? = null
    private var status: TextView? = null
    private val refresh = Runnable { poll() }
    private val visible get() = resumed && !activity.isFinishing && !activity.isDestroyed

    private companion object {
        // Serialize enqueues, file copies and cleanup across activity recreation.
        val worker = Executors.newSingleThreadExecutor()
    }

    fun onResume() {
        resumed = true
        // Wait for enqueues from a previous activity before deciding whether to check.
        worker.execute {
            main.post {
                if (!visible) return@post
                val startup = firstResume
                firstResume = false
                val pending = pendingOffer
                pendingOffer = null
                when {
                    downloadId != NO_DOWNLOAD -> poll()
                    pending != null -> offer(pending)
                    startup -> check(manual = false)
                }
            }
        }
    }

    fun onPause() {
        resumed = false
        main.removeCallbacks(refresh)
    }

    fun onDestroy() {
        onPause()
        dismiss()
    }

    private fun dismiss() {
        dialog?.dismiss()
        dialog = null
        bar = null
        status = null
    }

    private fun message(text: String) {
        if (visible) Toast.makeText(activity, text, Toast.LENGTH_LONG).show()
    }

    fun check(manual: Boolean) {
        if (!visible || dialog?.isShowing == true || downloadId != NO_DOWNLOAD) return
        val repo = UpdateConfig.repository
        if (repo == null) {
            if (manual) message("This Z8X build has no update channel configured.")
            return
        }
        if (manual) {
            manualCheck = true
            message("Checking for Z8X updates…")
        }
        if (checking) return
        checking = true
        worker.execute {
            val result = runCatching { latestRelease(repo, BuildConfig.VERSION_NAME, BuildConfig.DEBUG) }
            main.post {
                val notify = manualCheck
                manualCheck = false
                checking = false
                if (downloadId != NO_DOWNLOAD) return@post
                if (!visible) {
                    pendingOffer = result.getOrNull()
                    return@post
                }
                result.fold({ release ->
                    if (release != null) offer(release)
                    else if (notify) message("Z8X is up to date.")
                }, { if (notify) message("Update check failed. " + it.message.orEmpty()) })
            }
        }
    }

    private fun offer(release: Release) {
        val size = "%.1f MB".format(release.bytes / 1_000_000.0)
        dialog = AlertDialog.Builder(activity)
            .setTitle("Z8X " + release.version + " available")
            .setMessage(release.notes.ifBlank { "A new Z8X build is ready." } + "\n\nDownload size: $size")
            .setNegativeButton("Later", null)
            .setPositiveButton("Download & Install") { _, _ -> enqueue(release) }
            .show()
    }

    private fun enqueue(release: Release) {
        dismiss()
        worker.execute {
            val result = runCatching {
                val request = DownloadManager.Request(Uri.parse(release.url))
                    .setTitle("Z8X " + release.version)
                    .setMimeType(APK_TYPE)
                    .setDestinationInExternalFilesDir(app, Environment.DIRECTORY_DOWNLOADS,
                        "Z8X-" + System.currentTimeMillis() + ".apk")
                val id = manager.enqueue(request)
                check(id >= 0) { "Could not start the download." }
                prefs.edit().putLong("download", id).putString("version", release.version)
                    .putLong("bytes", release.bytes).putString("sha256", release.sha256).apply()
            }
            main.post { result.fold({ poll() }, { message("Download failed. " + it.message.orEmpty()) }) }
        }
    }

    private fun showProgress(id: Long) {
        val pad = (24 * activity.resources.displayMetrics.density).toInt()
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, 0)
        }
        bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            layout.addView(this)
        }
        status = TextView(activity).apply {
            text = "Waiting for download…"
            layout.addView(this)
        }
        dialog = AlertDialog.Builder(activity)
            .setTitle("Updating Z8X")
            .setView(layout)
            .setCancelable(false)
            .setNegativeButton("Cancel") { _, _ -> finish(id) }
            .show()
    }

    private fun poll() {
        val id = downloadId
        if (!visible || polling || id == NO_DOWNLOAD) return
        if (dialog?.isShowing != true) showProgress(id)
        if (bar == null) return
        main.removeCallbacks(refresh)
        polling = true
        worker.execute {
            val result = runCatching { inspectDownload(id) }
            main.post {
                polling = false
                if (!visible || downloadId != id) return@post
                result.fold({ progress ->
                    if (progress.apk != null) {
                        dismiss()
                        install(id, progress.apk)
                    } else {
                        bar?.isIndeterminate = progress.percent == null
                        bar?.progress = progress.percent ?: 0
                        status?.text = progress.label
                        main.postDelayed(refresh, 500)
                    }
                }, {
                    finish(id)
                    message("Update stopped. " + it.message.orEmpty())
                })
            }
        }
    }

    private data class Progress(val label: String = "", val percent: Int? = null, val apk: File? = null)

    private fun inspectDownload(id: Long): Progress {
        val query = DownloadManager.Query().setFilterById(id)
        val size = prefs.getLong("bytes", 0)
        check(size in 1..MAX_APK_BYTES) { "Missing download details." }
        manager.query(query).use { cursor ->
            check(cursor != null && cursor.moveToFirst()) { "Download no longer available." }
            fun column(name: String) = cursor.getLong(cursor.getColumnIndexOrThrow(name))
            when (column(DownloadManager.COLUMN_STATUS).toInt()) {
                DownloadManager.STATUS_SUCCESSFUL -> Unit
                DownloadManager.STATUS_FAILED -> error("Download error " + column(DownloadManager.COLUMN_REASON))
                DownloadManager.STATUS_PAUSED -> return Progress("Download paused by Android.")
                DownloadManager.STATUS_PENDING -> return Progress("Waiting for download…")
                else -> {
                    val bytes = column(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                    check(bytes <= size) { "Unexpected APK size." }
                    val percent = (100 * bytes / size).toInt().coerceIn(0, 100)
                    return Progress("$percent% downloaded", percent)
                }
            }
        }
        main.post { if (visible && downloadId == id) status?.text = "Verifying APK…" }
        val directory = File(app.filesDir, "updates").apply { mkdirs() }
        val file = File(directory, "Z8X-$id.apk")
        ParcelFileDescriptor.AutoCloseInputStream(manager.openDownloadedFile(id)).use { input ->
            file.outputStream().use { copyApk(input, it, size, prefs.getString("sha256", null)) }
        }
        verifyApk(app, file, prefs.getString("version", null))
        return Progress(apk = file)
    }

    private fun install(id: Long, file: File) {
        if (!activity.packageManager.canRequestPackageInstalls()) {
            dialog = AlertDialog.Builder(activity)
                .setTitle("Allow Z8X updates")
                .setMessage("Enable “Allow from this source” for Z8X in Settings, then return here to install.")
                .setNegativeButton("Cancel") { _, _ -> finish(id) }
                .setOnCancelListener { finish(id) }
                .setPositiveButton("Settings") { _, _ ->
                    runCatching {
                        activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:" + activity.packageName)))
                    }.onFailure {
                        finish(id)
                        message("Could not open install settings for Z8X.")
                    }
                }.show()
            return
        }
        runCatching {
            val uri = FileProvider.getUriForFile(activity, activity.packageName + ".files", file)
            val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, APK_TYPE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            activity.startActivity(intent)
        }.onSuccess { finish(id, keep = file) }.onFailure {
            finish(id)
            message("Could not open the package installer.")
        }
    }

    private fun finish(id: Long, keep: File? = null) {
        dismiss()
        main.removeCallbacks(refresh)
        prefs.edit().remove("download").remove("version").remove("bytes").remove("sha256").apply()
        worker.execute {
            runCatching { manager.remove(id) }
            File(app.filesDir, "updates").listFiles()?.forEach { if (it != keep) it.delete() }
        }
    }
}

@Suppress("DEPRECATION")
private fun verifyApk(context: Context, file: File, version: String?) {
    val pm = context.packageManager
    val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
                else PackageManager.GET_SIGNATURES
    val installed = pm.getPackageInfo(context.packageName, flags)
    val update = checkNotNull(pm.getPackageArchiveInfo(file.absolutePath, flags)) { "Invalid APK." }
    fun PackageInfo.code() = if (Build.VERSION.SDK_INT >= 28) longVersionCode else versionCode.toLong()
    fun PackageInfo.signers() = if (Build.VERSION.SDK_INT >= 28) signingInfo?.apkContentsSigners?.toSet()
                                else signatures?.toSet()
    check(update.packageName == context.packageName && !version.isNullOrBlank() &&
        update.versionName == version && update.code() > installed.code()) { "Wrong package or version." }
    val signers = installed.signers()
    check(!signers.isNullOrEmpty() && signers == update.signers()) {
        "The APK was signed with a different key. Use a matching Z8X build."
    }
}
