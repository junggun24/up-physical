package com.upphysical.app.motionviewer

import android.content.Context
import android.net.Uri
import android.os.Build
import android.system.Os
import android.util.LruCache
import com.upphysical.app.pose.cancellableSha256
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// App-owned recordings are immutable. Invalidate even a same-size replacement before comparing pixels.
private data class FileIdentity(val path: String, val device: Long, val inode: Long, val bytes: Long,
    val changedSec: Long, val changedNanos: Long)
private val verified = LruCache<FileIdentity, String>(32)

private fun identity(context: Context, uri: Uri): FileIdentity? {
    if (uri.scheme != "file" || Build.VERSION.SDK_INT < 27) return null
    val file = uri.path?.let { File(it).canonicalFile } ?: return null
    if (!file.toPath().startsWith(context.filesDir.canonicalFile.toPath())) return null
    val stat = Os.stat(file.path)
    return FileIdentity(file.path, stat.st_dev, stat.st_ino, stat.st_size, stat.st_ctim.tv_sec, stat.st_ctim.tv_nsec)
}

internal suspend fun verifiedOriginal(context: Context, uri: Uri, expected: String): Boolean = withContext(Dispatchers.IO) {
    val before = identity(context, uri)
    if (before != null && verified.get(before) == expected) return@withContext true
    if (cancellableSha256(context, uri) != expected) return@withContext false
    if (before != null) {
        if (identity(context, uri) != before) return@withContext false
        verified.put(before, expected)
    }
    true
}
