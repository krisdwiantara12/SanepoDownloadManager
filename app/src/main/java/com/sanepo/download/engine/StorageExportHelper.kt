package com.sanepo.download.engine

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.sanepo.download.model.DownloadCategory
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest

object StorageExportHelper {

    fun allocatePartFile(context: Context, taskId: String): File {
        val dir = File(context.getExternalFilesDir("parts") ?: File(context.filesDir, "parts"), "")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, "$taskId.sdm.part")
    }

    fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n > 0) digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Moves/copies finished temp part into public Downloads/SanepoDM/<Category>/ and returns URI or file path. */
    fun publishToPublicDownloads(
        context: Context,
        partFile: File,
        desiredName: String,
        mimeType: String,
        category: DownloadCategory
    ): String {
        val safeName = DownloadUtils.sanitizeFileName(desiredName)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val relPath = "${Environment.DIRECTORY_DOWNLOADS}/SanepoDM/${category.subFolder}"
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType.ifBlank { "application/octet-stream" })
                put(MediaStore.Downloads.RELATIVE_PATH, relPath)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            if (itemUri != null) {
                try {
                    resolver.openOutputStream(itemUri)?.use { out ->
                        FileInputStream(partFile).use { input ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                if (n > 0) out.write(buf, 0, n)
                            }
                            out.flush()
                        }
                    } ?: throw IllegalStateException("Gagal membuka keluaran MediaStore")
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(itemUri, values, null, null)
                    partFile.delete()
                    return itemUri.toString()
                } catch (t: Throwable) {
                    try {
                        resolver.delete(itemUri, null, null)
                    } catch (_: Throwable) {
                    }
                    throw t
                }
            }
        }

        // Legacy API 23-28 direct Downloads path (or fallback if MediaStore unavailable)
        @Suppress("DEPRECATION")
        val rootDownloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val targetDir = File(rootDownloads, "SanepoDM/${category.subFolder}").apply { mkdirs() }
        val destFile = resolveUniqueFile(targetDir, safeName)
        if (!partFile.renameTo(destFile)) {
            FileInputStream(partFile).use { input ->
                FileOutputStream(destFile).use { out ->
                    input.copyTo(out, bufferSize = 64 * 1024)
                }
            }
            partFile.delete()
        }
        return destFile.absolutePath
    }

    private fun resolveUniqueFile(dir: File, desiredName: String): File {
        var candidate = File(dir, desiredName)
        if (!candidate.exists()) return candidate
        val base = desiredName.substringBeforeLast('.', desiredName)
        val ext = desiredName.substringAfterLast('.', "")
        var idx = 1
        while (candidate.exists() && idx < 500) {
            val nextName = if (ext.isNotEmpty() && base != desiredName) {
                "$base ($idx).$ext"
            } else {
                "$desiredName ($idx)"
            }
            candidate = File(dir, nextName)
            idx++
        }
        return candidate
    }

    fun buildOpenFileIntent(context: Context, uriOrPath: String, mimeType: String): Intent? {
        return try {
            val uri = if (uriOrPath.startsWith("content://")) {
                Uri.parse(uriOrPath)
            } else {
                val f = File(uriOrPath)
                if (!f.exists()) return null
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
            }
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mimeType.ifBlank { "*/*" })
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } catch (_: Throwable) {
            null
        }
    }
}
