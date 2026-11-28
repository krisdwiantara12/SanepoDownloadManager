package com.sanepo.download.engine

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.sanepo.download.model.ZipPreviewInfo
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.ZipInputStream

object ZipArchiveHelper {

    /** Sanitizes relative ZIP entry path and blocks Zip-Slip (`..` or absolute paths). Returns null if unsafe. */
    fun sanitizeZipEntryPath(rawEntryName: String): String? {
        val normalized = rawEntryName.replace('\\', '/').trimStart('/')
        if (normalized.isBlank()) return null
        val segments = normalized.split('/')
        val cleanSegments = ArrayList<String>(segments.size)
        for (seg in segments) {
            val trimmed = seg.trim()
            if (trimmed.isEmpty() || trimmed == ".") continue
            if (trimmed == "..") return null
            cleanSegments.add(DownloadUtils.sanitizeFileName(trimmed))
        }
        if (cleanSegments.isEmpty()) return null
        return cleanSegments.joinToString("/")
    }

    fun inspectZip(context: Context, uriOrPath: String, maxSample: Int = 100): ZipPreviewInfo {
        var count = 0
        var totalSize = 0L
        val samples = ArrayList<String>()
        openStream(context, uriOrPath)?.use { rawIn ->
            ZipInputStream(rawIn).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (!entry.isDirectory) {
                        val safeRel = sanitizeZipEntryPath(entry.name)
                        if (safeRel != null) {
                            count++
                            val entrySize = entry.size.takeIf { it > 0L } ?: 0L
                            totalSize += entrySize
                            if (samples.size < maxSample) {
                                val sizeStr = if (entrySize > 0L) " (${DownloadUtils.formatBytes(entrySize)})" else ""
                                samples.add("$safeRel$sizeStr")
                            }
                        }
                    }
                    zis.closeEntry()
                }
            }
        } ?: throw IllegalStateException("Tidak dapat membuka berkas ZIP")
        return ZipPreviewInfo(
            totalEntries = count,
            totalUncompressedBytes = totalSize,
            sampleEntries = samples
        )
    }

    /** Extracts ZIP archive into Download/SanepoDM/Arsip/<ArchiveBaseName>/ with Zip-Slip protection. */
    fun extractZipToDownloads(
        context: Context,
        uriOrPath: String,
        archiveFileName: String
    ): Pair<Int, String> {
        val baseFolder = DownloadUtils.sanitizeFileName(
            archiveFileName.substringBeforeLast('.', archiveFileName).ifBlank { "Ekstrak_ZIP" }
        )
        var extractedFiles = 0
        val buf = ByteArray(32 * 1024)

        openStream(context, uriOrPath)?.use { rawIn ->
            ZipInputStream(rawIn).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (entry.isDirectory) {
                        zis.closeEntry()
                        continue
                    }
                    val safeRel = sanitizeZipEntryPath(entry.name)
                    if (safeRel == null) {
                        zis.closeEntry()
                        continue
                    }
                    val subDir = safeRel.substringBeforeLast('/', "")
                    val leafName = safeRel.substringAfterLast('/')

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val relDir = buildString {
                            append("${Environment.DIRECTORY_DOWNLOADS}/SanepoDM/Arsip/$baseFolder")
                            if (subDir.isNotEmpty()) append("/$subDir")
                        }
                        val values = ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, leafName)
                            put(MediaStore.Downloads.MIME_TYPE, StorageExportHelper.resolveEffectiveMimeType(leafName, null))
                            put(MediaStore.Downloads.RELATIVE_PATH, relDir)
                            put(MediaStore.Downloads.IS_PENDING, 1)
                        }
                        val resolver = context.contentResolver
                        val outUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        if (outUri != null) {
                            resolver.openOutputStream(outUri)?.use { out ->
                                while (true) {
                                    val n = zis.read(buf)
                                    if (n < 0) break
                                    if (n > 0) out.write(buf, 0, n)
                                }
                                out.flush()
                            }
                            values.clear()
                            values.put(MediaStore.Downloads.IS_PENDING, 0)
                            resolver.update(outUri, values, null, null)
                            extractedFiles++
                        }
                    } else {
                        @Suppress("DEPRECATION")
                        val rootDownloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                        val targetDir = File(
                            rootDownloads,
                            if (subDir.isNotEmpty()) "SanepoDM/Arsip/$baseFolder/$subDir" else "SanepoDM/Arsip/$baseFolder"
                        ).apply { mkdirs() }
                        val outFile = StorageExportHelper.resolveUniqueFile(targetDir, leafName)
                        FileOutputStream(outFile).use { out ->
                            while (true) {
                                val n = zis.read(buf)
                                if (n < 0) break
                                if (n > 0) out.write(buf, 0, n)
                            }
                            out.flush()
                        }
                        extractedFiles++
                    }
                    zis.closeEntry()
                }
            }
        } ?: throw IllegalStateException("Tidak dapat membaca sumber arsip ZIP")

        return extractedFiles to "Download/SanepoDM/Arsip/$baseFolder"
    }

    private fun openStream(context: Context, uriOrPath: String): InputStream? {
        return if (uriOrPath.startsWith("content://")) {
            context.contentResolver.openInputStream(Uri.parse(uriOrPath))
        } else {
            val f = File(uriOrPath)
            if (f.exists()) FileInputStream(f) else null
        }
    }
}
