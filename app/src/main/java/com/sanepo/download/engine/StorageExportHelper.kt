package com.sanepo.download.engine

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.sanepo.download.model.DownloadCategory
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale

data class PublishedFileResult(
    val uriOrPath: String,
    val sha256Hex: String,
    val md5Hex: String
)

object StorageExportHelper {

    fun partsDirectory(context: Context): File {
        val dir = context.getExternalFilesDir("parts") ?: File(context.filesDir, "parts")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun allocatePartFile(context: Context, taskId: String): File {
        return File(partsDirectory(context), "$taskId.sdm.part")
    }

    fun ytDlpWorkDir(context: Context, taskId: String): File {
        return File(partsDirectory(context), "ytdlp_$taskId").apply { mkdirs() }
    }

    fun deleteTaskTempArtifacts(context: Context, taskId: String, partFilePath: String) {
        if (partFilePath.isNotBlank()) {
            runCatching { File(partFilePath).delete() }
        }
        runCatching {
            val dir = File(partsDirectory(context), "ytdlp_$taskId")
            if (dir.exists()) dir.deleteRecursively()
        }
    }

    fun cleanupOrphanPartFiles(context: Context, validTaskIds: Set<String>) {
        try {
            val dir = partsDirectory(context)
            val files = dir.listFiles() ?: return
            for (f in files) {
                if (f.isFile && f.name.endsWith(".sdm.part")) {
                    val idPart = f.name.removeSuffix(".sdm.part")
                    if (!validTaskIds.contains(idPart)) {
                        f.delete()
                    }
                } else if (f.isDirectory && f.name.startsWith("ytdlp_")) {
                    val idPart = f.name.removePrefix("ytdlp_")
                    if (!validTaskIds.contains(idPart)) {
                        f.deleteRecursively()
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    fun getAvailableDiskBytes(context: Context): Long {
        return try {
            val dir = partsDirectory(context)
            val stat = StatFs(dir.absolutePath)
            stat.availableBytes
        } catch (_: Throwable) {
            Long.MAX_VALUE
        }
    }

    fun hasEnoughDiskSpace(
        context: Context,
        remainingBytesNeeded: Long,
        safetyReserveBytes: Long = 50L * 1024L * 1024L
    ): Boolean {
        if (remainingBytesNeeded <= 0L) return true
        val avail = getAvailableDiskBytes(context)
        return avail >= (remainingBytesNeeded + safetyReserveBytes)
    }

    fun resolveEffectiveMimeType(fileName: String, rawMimeType: String?): String {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val cleanMime = rawMimeType?.substringBefore(';')?.trim().orEmpty()
        return when {
            ext == "apk" -> "application/vnd.android.package-archive"
            ext == "zip" && (cleanMime.isBlank() || cleanMime == "application/octet-stream") -> "application/zip"
            ext == "pdf" && (cleanMime.isBlank() || cleanMime == "application/octet-stream") -> "application/pdf"
            ext == "mp4" && (cleanMime.isBlank() || cleanMime == "application/octet-stream") -> "video/mp4"
            ext == "mp3" && (cleanMime.isBlank() || cleanMime == "application/octet-stream") -> "audio/mpeg"
            cleanMime.isNotBlank() -> cleanMime
            else -> "application/octet-stream"
        }
    }

    fun computeHashes(file: File): Pair<String, String> {
        val sha = MessageDigest.getInstance("SHA-256")
        val md5 = MessageDigest.getInstance("MD5")
        val buf = ByteArray(64 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n > 0) {
                    sha.update(buf, 0, n)
                    md5.update(buf, 0, n)
                }
            }
        }
        return sha.digest().joinToString("") { "%02x".format(it) } to
            md5.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Publishes finished temp part into public Downloads/SanepoDM/<Category>/ while computing SHA-256 and MD5
     * simultaneously in a single streaming read pass (50% less storage I/O & battery usage).
     */
    fun publishAndHashSinglePass(
        context: Context,
        partFile: File,
        desiredName: String,
        mimeType: String,
        category: DownloadCategory
    ): PublishedFileResult {
        val safeName = DownloadUtils.sanitizeFileName(desiredName)
        val effectiveMime = resolveEffectiveMimeType(safeName, mimeType)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val relPath = "${Environment.DIRECTORY_DOWNLOADS}/SanepoDM/${category.subFolder}"
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.MIME_TYPE, effectiveMime)
                put(MediaStore.Downloads.RELATIVE_PATH, relPath)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            if (itemUri != null) {
                try {
                    val sha = MessageDigest.getInstance("SHA-256")
                    val md5 = MessageDigest.getInstance("MD5")
                    resolver.openOutputStream(itemUri)?.use { out ->
                        FileInputStream(partFile).use { input ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                if (n > 0) {
                                    sha.update(buf, 0, n)
                                    md5.update(buf, 0, n)
                                    out.write(buf, 0, n)
                                }
                            }
                            out.flush()
                        }
                    } ?: throw IllegalStateException("Gagal membuka keluaran MediaStore")
                    val shaHex = sha.digest().joinToString("") { "%02x".format(it) }
                    val md5Hex = md5.digest().joinToString("") { "%02x".format(it) }
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(itemUri, values, null, null)
                    partFile.delete()
                    return PublishedFileResult(itemUri.toString(), shaHex, md5Hex)
                } catch (t: Throwable) {
                    try {
                        resolver.delete(itemUri, null, null)
                    } catch (_: Throwable) {
                    }
                    throw t
                }
            }
        }

        @Suppress("DEPRECATION")
        val rootDownloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val targetDir = File(rootDownloads, "SanepoDM/${category.subFolder}").apply { mkdirs() }
        val destFile = resolveUniqueFile(targetDir, safeName)
        if (partFile.renameTo(destFile)) {
            val (shaHex, md5Hex) = computeHashes(destFile)
            return PublishedFileResult(destFile.absolutePath, shaHex, md5Hex)
        }

        val sha = MessageDigest.getInstance("SHA-256")
        val md5 = MessageDigest.getInstance("MD5")
        FileInputStream(partFile).use { input ->
            FileOutputStream(destFile).use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n > 0) {
                        sha.update(buf, 0, n)
                        md5.update(buf, 0, n)
                        out.write(buf, 0, n)
                    }
                }
                out.flush()
            }
        }
        partFile.delete()
        val shaHex = sha.digest().joinToString("") { "%02x".format(it) }
        val md5Hex = md5.digest().joinToString("") { "%02x".format(it) }
        return PublishedFileResult(destFile.absolutePath, shaHex, md5Hex)
    }

    fun doesPublishedOutputExist(context: Context, uriOrPath: String?): Boolean {
        if (uriOrPath.isNullOrBlank()) return false
        return try {
            if (uriOrPath.startsWith("content://")) {
                context.contentResolver.openAssetFileDescriptor(Uri.parse(uriOrPath), "r")?.use { true } ?: false
            } else {
                File(uriOrPath).exists()
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun deletePublishedOutput(context: Context, uriOrPath: String?): Boolean {
        if (uriOrPath.isNullOrBlank()) return false
        return try {
            if (uriOrPath.startsWith("content://")) {
                context.contentResolver.delete(Uri.parse(uriOrPath), null, null) > 0
            } else {
                File(uriOrPath).delete()
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun resolveUniqueFile(dir: File, desiredName: String): File {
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

    fun buildOpenFileIntent(
        context: Context,
        uriOrPath: String,
        mimeType: String,
        fileName: String = ""
    ): Intent? {
        return try {
            if (!doesPublishedOutputExist(context, uriOrPath)) return null
            val uri = if (uriOrPath.startsWith("content://")) {
                Uri.parse(uriOrPath)
            } else {
                val f = File(uriOrPath)
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
            }
            val effectiveMime = resolveEffectiveMimeType(
                fileName.ifBlank { uriOrPath.substringAfterLast('/') },
                mimeType
            )
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, effectiveMime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } catch (_: Throwable) {
            null
        }
    }
}
