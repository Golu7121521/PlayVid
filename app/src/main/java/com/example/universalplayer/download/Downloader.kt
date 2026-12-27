package com.example.universalplayer.download

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import android.widget.Toast
import com.example.universalplayer.AppInit
import com.example.universalplayer.data.CookieVault
import com.example.universalplayer.data.PlayOptions
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

data class DownloadSpec(
    val page: String,
    val url: String,
    val title: String,
    val selector: String,
    val height: Int,
    val durationMs: Long,
    val sizeBytes: Long,
    val opts: PlayOptions,
    val headers: Map<String, String>
)

object Downloader {
    /** page url -> percent, only while a download is running */
    val progress = MutableStateFlow<Map<String, Int>>(emptyMap())
    internal val pending = ConcurrentHashMap<String, DownloadSpec>()
    internal val cancelled: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun start(ctx: Context, s: DownloadSpec) {
        if (progress.value.containsKey(s.page)) return
        cancelled.remove(s.page)
        progress.update { it + (s.page to 0) }
        pending[s.page] = s
        val i = Intent(ctx, DownloadService::class.java).putExtra("page", s.page)
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
    }

    fun cancel(page: String) {
        cancelled.add(page)
        YoutubeDL.getInstance().destroyProcessById(page)
    }
}

class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var active = 0

    override fun onBind(intent: Intent?): IBinder? = null

    private fun note(text: String, percent: Int): Notification =
        Notification.Builder(this, "downloads")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(text)
            .setProgress(100, percent, percent <= 0)
            .setOnlyAlertOnce(true)
            .build()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("downloads", "Downloads", NotificationManager.IMPORTANCE_LOW))
        val first = note("Downloading video", 0)
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, first, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(1, first)

        val s = intent?.getStringExtra("page")?.let { Downloader.pending.remove(it) }
        if (s == null) {
            if (active == 0) stopSelf()
            return START_NOT_STICKY
        }
        active++
        scope.launch {
            val result = runCatching { withContext(Dispatchers.IO) { download(s, nm) } }
            Downloader.progress.update { it - s.page }
            val msg = when {
                s.page in Downloader.cancelled -> "Download cancelled"
                result.isSuccess -> "Saved in ${result.getOrNull()}"
                else -> "Download failed: " + (result.exceptionOrNull()?.message?.lineSequence()
                    ?.lastOrNull { it.isNotBlank() }?.take(150) ?: "unknown error")
            }
            Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show()
            nm.notify(s.page.hashCode(), Notification.Builder(this@DownloadService, "downloads")
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(s.title).setContentText(msg).build())
            if (--active == 0) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun download(s: DownloadSpec, nm: NotificationManager): String {
        AppInit.ready.await()
        val dir = File(cacheDir, "dl/${System.nanoTime()}").apply { mkdirs() }
        try {
            fun request(useVault: Boolean) = YoutubeDLRequest(s.url).apply {
                addOption("-f", s.selector)
                addOption("--merge-output-format", "mp4/mkv")
                addOption("--no-playlist")
                addOption("--playlist-items", "1")
                addOption("--no-mtime")
                addOption("--socket-timeout", "20")
                addOption("-o", "${dir.absolutePath}/video.%(ext)s")
                s.headers.forEach { (k, v) ->
                    if (k == "User-Agent") addOption("--user-agent", v)
                    else if (k != "Cookie") addOption("--add-header", "$k:$v")
                }
                val ck = s.opts.cookie.ifBlank { if (useVault) CookieVault.forUrl(s.page).orEmpty() else "" }
                if (ck.isNotBlank()) CookieVault.writeFile(s.page, ck)?.let { addOption("--cookies", it.absolutePath) }
            }
            var shown = -1
            fun run(useVault: Boolean) {
                YoutubeDL.getInstance().execute(request(useVault), s.page) { p, _, _ ->
                    val pc = p.toInt().coerceIn(0, 100)
                    if (pc != shown) {
                        shown = pc
                        Downloader.progress.update { it + (s.page to pc) }
                        nm.notify(1, note(s.title, pc))
                    }
                }
            }
            check(s.page !in Downloader.cancelled)
            try {
                run(true)
            } catch (e: Exception) {
                if (s.page in Downloader.cancelled) throw e
                run(false)
            }
            check(s.page !in Downloader.cancelled)
            val file = dir.listFiles()?.filter { it.extension != "part" }?.maxByOrNull { it.length() }
                ?: error("No file was downloaded")
            return publish(file, s.title)
        } finally {
            dir.deleteRecursively()
        }
    }

    /** Copies the finished file to the phone storage, where Gallery / music apps can see it. */
    private fun publish(file: File, title: String): String {
        val ext = file.extension.lowercase()
        val audio = ext in setOf("mp3", "m4a", "aac", "ogg", "opus", "flac", "wav")
        val clean = title.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), " ").trim().take(60).ifBlank { "video" }
        val name = "${clean}_${System.currentTimeMillis() / 1000}.$ext"
        val folder = if (audio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: if (audio) "audio/mp4" else "video/mp4"
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "$folder/UniversalPlayer")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val base = if (audio) MediaStore.Audio.Media.EXTERNAL_CONTENT_URI else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            val uri = contentResolver.insert(base, values) ?: error("Could not create the file")
            try {
                contentResolver.openOutputStream(uri)!!.use { out -> file.inputStream().use { it.copyTo(out) } }
            } catch (e: Exception) {
                contentResolver.delete(uri, null, null)
                throw e
            }
            contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } else {
            @Suppress("DEPRECATION")
            val dest = File(Environment.getExternalStoragePublicDirectory(folder), "UniversalPlayer/$name")
            file.copyTo(dest)
            MediaScannerConnection.scanFile(this, arrayOf(dest.absolutePath), arrayOf(mime), null)
        }
        return "$folder/UniversalPlayer"
    }
}
