package org.agentmailbox.app

import android.content.*
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File

/** Non-exported, one read grant per random, expiring PNG copy. */
class ShareProvider : ContentProvider() {
    override fun onCreate() = true
    private fun file(uri: Uri): File {
        val name = requireNotNull(uri.lastPathSegment)
        require(name.matches(Regex("[0-9a-f-]{36}\\.png")) && uri.pathSegments.size==1)
        val file = File(requireNotNull(context).cacheDir,"outbox/"+name)
        require(file.isFile && System.currentTimeMillis()-file.lastModified() < 86400000)
        return file
    }
    override fun openFile(uri: Uri,mode: String): ParcelFileDescriptor {
        require(mode=="r")
        return ParcelFileDescriptor.open(file(uri),ParcelFileDescriptor.MODE_READ_ONLY)
    }
    override fun getType(uri: Uri) = "image/png"
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): MatrixCursor {
        val source = file(uri)
        val cols = (projection?.toList() ?: listOf(OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE))
            .filter { it==OpenableColumns.DISPLAY_NAME || it==OpenableColumns.SIZE }
        return MatrixCursor(cols.toTypedArray()).apply {
            addRow(cols.map { if(it==OpenableColumns.SIZE) source.length() else "Mailbox.png" })
        }
    }
    override fun insert(uri: Uri,values: ContentValues?): Uri = throw SecurityException()
    override fun delete(uri: Uri,selection: String?,args: Array<out String>?): Int = throw SecurityException()
    override fun update(uri: Uri,values: ContentValues?,selection: String?,args: Array<out String>?): Int = throw SecurityException()
}
