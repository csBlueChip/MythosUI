package com.cyborgsystems.bluechip.mythosui

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File

/**
 * Serves exactly one file, the shared log (cache/share/MythosUI-log.txt), read-only,
 * to the app the user picks in the share sheet. Not exported: access only by a
 * per-share URI grant. No library needed.
 */
class LogProvider : ContentProvider() {
    companion object {
        const val NAME = "MythosUI-log.txt"
        fun authority(pkg: String) = "$pkg.log"
        fun file(dir: File) = File(File(dir, "share").apply { mkdirs() }, NAME)
    }

    private fun f() = file(context!!.cacheDir)
    private fun ok(u: Uri) = u.lastPathSegment == NAME

    override fun onCreate() = true
    override fun getType(u: Uri) = if (ok(u)) "text/plain" else null

    override fun openFile(u: Uri, mode: String): ParcelFileDescriptor {
        if (!ok(u) || mode != "r") throw SecurityException("read-only: $NAME")
        return ParcelFileDescriptor.open(f(), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(u: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? {
        if (!ok(u)) return null
        return MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply { addRow(arrayOf(NAME, f().length())) }
    }

    override fun insert(u: Uri, v: ContentValues?): Uri? = null
    override fun delete(u: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
}
