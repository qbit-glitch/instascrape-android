package com.instaloader.mobile.data

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.instaloader.mobile.runtime.Paths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Discovers downloaded media inside the rootfs and copies it to a SAF tree URI on demand.
 */
class MediaIndexer(private val ctx: Context) {

    /** Lists all media files for a given profile, ordered by filename. */
    fun listFor(profile: String): List<File> {
        val dir = Paths.scrapedImagesDir(ctx, profile)
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles()
            .orEmpty()
            .filter {
                it.isFile && MEDIA_EXTENSIONS.any { ext ->
                    it.name.endsWith(ext, ignoreCase = true)
                }
            }
            .sortedBy { it.name }
    }

    /**
     * Copies all listed files for the profile to the user-chosen SAF folder.
     * Skips entries whose name already exists in the destination tree.
     */
    suspend fun exportTo(
        treeUri: Uri,
        profile: String,
        onProgress: suspend (current: Int, total: Int) -> Unit,
    ): ExportResult = withContext(Dispatchers.IO) {
        val files = listFor(profile)
        if (files.isEmpty()) {
            return@withContext ExportResult(total = 0, errors = listOf("No downloaded files for @$profile."))
        }

        runCatching {
            val tree = DocumentFile.fromTreeUri(ctx, treeUri)
                ?: return@runCatching ExportResult(
                    total = files.size,
                    failed = files.size,
                    errors = listOf("Selected export folder is unavailable. Choose it again."),
                )
            if (!tree.canWrite()) {
                return@runCatching ExportResult(
                    total = files.size,
                    failed = files.size,
                    errors = listOf("No write permission for the selected export folder. Choose it again."),
                )
            }

            val dirName = profile.ifBlank { "instagram" }
            val existingEntry = tree.findFile(dirName)
            val profileDir = when {
                existingEntry == null -> tree.createDirectory(dirName)
                existingEntry.isDirectory -> existingEntry
                else -> null
            } ?: return@runCatching ExportResult(
                total = files.size,
                failed = files.size,
                errors = listOf("Cannot create export folder '$dirName'."),
            )

            val existing = profileDir.listFiles().mapNotNull { it.name }.toHashSet()
            var copied = 0
            var skipped = 0
            var failed = 0
            val errors = mutableListOf<String>()

            files.forEachIndexed { i, src ->
                if (src.name in existing) {
                    skipped += 1
                    onProgress(i + 1, files.size)
                    return@forEachIndexed
                }

                val mime = when {
                    src.name.endsWith(".mp4", ignoreCase = true) -> "video/mp4"
                    src.name.endsWith(".png", ignoreCase = true) -> "image/png"
                    src.name.endsWith(".webp", ignoreCase = true) -> "image/webp"
                    else -> "image/jpeg"
                }
                val dst = profileDir.createFile(mime, src.name)
                if (dst == null) {
                    failed += 1
                    errors += "Could not create ${src.name}"
                    onProgress(i + 1, files.size)
                    return@forEachIndexed
                }

                runCatching {
                    ctx.contentResolver.openOutputStream(dst.uri)?.use { out ->
                        src.inputStream().use { input -> input.copyTo(out) }
                    } ?: error("Could not open destination stream")
                }.onSuccess {
                    copied += 1
                    existing += src.name
                }.onFailure { e ->
                    failed += 1
                    dst.delete()
                    errors += "${src.name}: ${e.message ?: e.javaClass.simpleName}"
                }
                onProgress(i + 1, files.size)
            }

            ExportResult(
                total = files.size,
                copied = copied,
                skipped = skipped,
                failed = failed,
                errors = errors.take(MAX_ERRORS),
            )
        }.getOrElse { e ->
            ExportResult(
                total = files.size,
                failed = files.size,
                errors = listOf(e.message ?: e.javaClass.simpleName),
            )
        }
    }

    data class ExportResult(
        val total: Int,
        val copied: Int = 0,
        val skipped: Int = 0,
        val failed: Int = 0,
        val errors: List<String> = emptyList(),
    ) {
        fun summary(): String {
            if (total == 0) return errors.firstOrNull() ?: "No files to export."
            if (failed == 0) return "Export complete: $copied copied, $skipped skipped."
            val firstError = errors.firstOrNull()?.let { " $it" }.orEmpty()
            return "Export incomplete: $copied copied, $skipped skipped, $failed failed.$firstError"
        }
    }

    private companion object {
        const val MAX_ERRORS = 3
        val MEDIA_EXTENSIONS = listOf(".jpg", ".jpeg", ".png", ".webp", ".mp4")
    }
}
