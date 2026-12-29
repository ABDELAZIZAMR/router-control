package com.zizo.zyxel

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

/**
 * Read-only provider for export files in cacheDir/exports, so CSV/PDF
 * can be shared through the Android share sheet without any external
 * storage permission. Only plain file names inside that folder are
 * served; no other app data is reachable through it.
 */
class ExportProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String? = when {
        uri.lastPathSegment?.endsWith(".csv", true) == true -> "text/csv"
        uri.lastPathSegment?.endsWith(".pdf", true) == true -> "application/pdf"
        else -> "application/octet-stream"
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val name = uri.lastPathSegment
            ?: throw FileNotFoundException("No file name")
        if (name.contains("/") || name.contains("..")) {
            throw FileNotFoundException("Invalid file name")
        }
        val ctx = context ?: throw FileNotFoundException("No context")
        val file = File(File(ctx.cacheDir, "exports"), name)
        if (!file.exists()) throw FileNotFoundException(name)
        return ParcelFileDescriptor.open(
            file, ParcelFileDescriptor.MODE_READ_ONLY
        )
    }

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(
        uri: Uri, values: ContentValues?, selection: String?,
        args: Array<out String>?
    ) = 0
}
