package com.example.universalplayer.ui

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.universalplayer.download.DownloadSpec
import com.example.universalplayer.download.Downloader
import com.example.universalplayer.formatTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

@Composable
fun DownloadButton(percent: Int?, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.size(42.dp)) {
        Box(contentAlignment = Alignment.Center) {
            if (percent == null) Icon(Icons.Rounded.Download, "Download", tint = Color.White, modifier = Modifier.size(24.dp))
            else {
                CircularProgressIndicator(Modifier.size(32.dp), color = Color.White, strokeWidth = 2.dp)
                Text("$percent", color = Color.White, fontSize = 10.sp)
            }
        }
    }
}

/** Size of a plain file link, asked from the server. 0 = unknown. */
private suspend fun remoteSize(s: DownloadSpec): Long = withContext(Dispatchers.IO) {
    runCatching {
        if (s.url.contains(".m3u8", true) || s.url.contains(".mpd", true)) return@runCatching 0L
        val c = URL(s.url).openConnection() as HttpURLConnection
        c.requestMethod = "HEAD"
        c.connectTimeout = 8000
        c.readTimeout = 8000
        s.headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
        try {
            if (c.responseCode in 200..299 && c.contentType?.startsWith("text") != true) c.contentLengthLong.coerceAtLeast(0) else 0L
        } finally {
            c.disconnect()
        }
    }.getOrDefault(0L)
}

private fun sizeText(b: Long) = when {
    b <= 0 -> "Pata nahi (server ne nahi bataya)"
    b >= 1L shl 30 -> "~%.2f GB".format(b / 1073741824.0)
    else -> "~%.1f MB".format(b / 1048576.0)
}

@Composable
fun DownloadDialog(spec: DownloadSpec, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val running = Downloader.progress.collectAsState().value.containsKey(spec.page)
    var size by remember { mutableLongStateOf(spec.sizeBytes) }
    var checking by remember { mutableStateOf(spec.sizeBytes <= 0) }
    LaunchedEffect(spec) {
        if (size <= 0) size = remoteSize(spec)
        checking = false
    }

    fun begin() {
        Downloader.start(ctx.applicationContext, spec)
        onClose()
    }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        // notification permission is optional, storage (Android 8/9) is required
        if (result[Manifest.permission.WRITE_EXTERNAL_STORAGE] != false) begin() else onClose()
    }
    fun confirm() {
        val need = buildList {
            if (Build.VERSION.SDK_INT < 29) add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.filter { ctx.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (need.isEmpty()) begin() else permissions.launch(need.toTypedArray())
    }

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(if (running) "Download chal raha hai" else "Video download karein?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(spec.title, maxLines = 3)
                Text("Source: ${Uri.parse(spec.page).host?.removePrefix("www.") ?: "-"}")
                Text("Duration: ${formatTime(spec.durationMs)}")
                Text("Quality: ${if (spec.height > 0) "${spec.height}p" else "Original"}")
                Text("File size: ${if (checking) "Check ho raha hai..." else sizeText(size)}")
                Text("Save hoga: Movies/UniversalPlayer (audio: Music)")
            }
        },
        confirmButton = {
            if (running) TextButton(onClick = { Downloader.cancel(spec.page); onClose() }) { Text("Cancel download") }
            else TextButton(onClick = { confirm() }) { Text("Download") }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("Band karein") } }
    )
}
