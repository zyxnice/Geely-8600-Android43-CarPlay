package com.shilapi.xcertplay

import android.content.Context
import java.io.File
import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import java.io.IOException
import java.io.OutputStream
import java.io.OutputStreamWriter
import com.shilapi.xcertplay.forensics.ForensicsRuntime

/** Saves an app-owned report without depending on an OEM's document-picker activity. */
internal object DiagnosticExportStore {
    /** API18: save directly to the shared user-storage root without DocumentsUI. */
    fun saveLegacy(context: Context, fileName: String, report: String): Uri {
        require(File(fileName).name == fileName)
        if (Environment.getExternalStorageState() != Environment.MEDIA_MOUNTED) {
            throw IOException("User storage is not mounted or writable")
        }
        return Uri.fromFile(writeLegacyFile(Environment.getExternalStorageDirectory(), fileName, report))
    }

    private fun writeLegacyFile(directory: File, fileName: String, report: String): File {
        // Count using the same UTF-8 encoder without allocating another entire report byte array.
        var bytes = 0L
        OutputStreamWriter(object : OutputStream() {
            override fun write(value: Int) { bytes++ }
            override fun write(data: ByteArray, off: Int, len: Int) { bytes += len }
        }, Charsets.UTF_8).use { it.write(report) }
        val runtime = ForensicsRuntime.current() ?: throw IOException("Diagnostic storage owner unavailable")
        val opened = runtime.openReport(fileName, bytes)
        // The only production root is Environment's shared root; never accept arbitrary alternate roots.
        // The owner resolves the platform's own alias of that root (e.g. /sdcard), so compare resolved paths.
        if (!runCatching { opened.file.parentFile?.canonicalFile == directory.canonicalFile }.getOrDefault(false)) {
            opened.stream.close()
            throw IOException("Diagnostic report destination changed")
        }
        // No outer buffer can flush after provider release. Partial new files stay counted on failure.
        opened.stream.use { output ->
            OutputStreamWriter(output, Charsets.UTF_8).use { it.write(report) }
        }
        return opened.file
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    fun saveToDownloads(resolver: ContentResolver, fileName: String, report: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/DiPlay")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Downloads could not create the report")
        try {
            write(resolver, uri, report)
            val published = resolver.update(uri, ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }, null, null)
            if (published != 1) throw IOException("Downloads could not publish the report")
            return uri
        } catch (error: Exception) {
            // Only remove the entry created by this call; never leave a partial report behind.
            runCatching { resolver.delete(uri, null, null) }
            throw error
        }
    }

    fun write(resolver: ContentResolver, uri: Uri, report: String) {
        val stream = resolver.openOutputStream(uri, "wt")
            ?: throw IOException("Report destination is unavailable")
        stream.bufferedWriter(Charsets.UTF_8).use { it.write(report) }
    }
}
