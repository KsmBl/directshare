package io.github.ksmbl.directshare

import android.content.ContentResolver
import android.content.Context
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
import android.system.ErrnoException
import android.system.OsConstants
import android.webkit.MimeTypeMap
import android.os.storage.StorageManager
import io.github.ksmbl.directshare.core.RemoteEntry
import io.github.ksmbl.directshare.core.RemoteFile
import io.github.ksmbl.directshare.core.RemoteFs
import io.github.ksmbl.directshare.core.SessionState
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

class PeerDocumentsProvider : DocumentsProvider() {

    private val homeCache = ConcurrentHashMap<String, String>()
    private val handlerThread by lazy {
        HandlerThread("directshare-io").apply { start() }
    }
    private val handler by lazy { Handler(handlerThread.looper) }

    override fun onCreate(): Boolean = true

    override fun queryRoots(projection: Array<String>?): Cursor {
        val cols = projection ?: arrayOf(
            DocumentsContract.Root.COLUMN_ROOT_ID,
            DocumentsContract.Root.COLUMN_TITLE,
            DocumentsContract.Root.COLUMN_SUMMARY,
            DocumentsContract.Root.COLUMN_DOCUMENT_ID,
            DocumentsContract.Root.COLUMN_FLAGS,
            DocumentsContract.Root.COLUMN_ICON
        )
        val cursor = MatrixCursor(cols)
        val flags = DocumentsContract.Root.FLAG_SUPPORTS_CREATE or
            DocumentsContract.Root.FLAG_SUPPORTS_IS_CHILD or
            DocumentsContract.Root.FLAG_LOCAL_ONLY
        val icon = R.mipmap.ic_launcher

        for (session in AppState.sessions.value.values) {
            if (session.state != SessionState.CONNECTED) continue
            val peerId = session.peerId
            val fs = AppState.remoteFs(peerId) ?: continue

            val homePath = homeCache.getOrPut(peerId) {
                try { fs.home() } catch (e: IOException) { "/" }
            }

            for ((rootId, summary, docId) in listOf(
                Triple("$peerId|home", "Home folder", "$peerId|$homePath"),
                Triple("$peerId|all", "Whole computer", "$peerId|/"),
            )) {
                cursor.newRow()
                    .add(DocumentsContract.Root.COLUMN_ROOT_ID, rootId)
                    .add(DocumentsContract.Root.COLUMN_TITLE, session.peerHost)
                    .add(DocumentsContract.Root.COLUMN_SUMMARY, summary)
                    .add(DocumentsContract.Root.COLUMN_DOCUMENT_ID, docId)
                    .add(DocumentsContract.Root.COLUMN_FLAGS, flags)
                    .add(DocumentsContract.Root.COLUMN_ICON, icon)
            }
        }

        cursor.setNotificationUri(
            context!!.contentResolver,
            DocumentsContract.buildRootsUri(AppState.DOCUMENTS_AUTHORITY)
        )
        return cursor
    }

    override fun queryDocument(documentId: String, projection: Array<String>?): Cursor {
        val cols = projection ?: arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_FLAGS
        )
        val cursor = MatrixCursor(cols)
        val (fs, path) = resolve(documentId)
        try {
            val entry = fs.stat(path)
            val flags = if (entry.isDirectory) {
                DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE or
                    DocumentsContract.Document.FLAG_SUPPORTS_DELETE or
                    DocumentsContract.Document.FLAG_SUPPORTS_RENAME
            } else {
                DocumentsContract.Document.FLAG_SUPPORTS_WRITE or
                    DocumentsContract.Document.FLAG_SUPPORTS_DELETE or
                    DocumentsContract.Document.FLAG_SUPPORTS_RENAME
            }
            val mimeType = if (entry.isDirectory) {
                DocumentsContract.Document.MIME_TYPE_DIR
            } else {
                val ext = path.substringAfterLast('.', "")
                MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext.lowercase()) ?: "application/octet-stream"
            }
            val size = if (entry.isDirectory) null else entry.size
            addDocumentRow(cursor, documentId, nameOf(path), mimeType, size, entry.modified, flags)
        } catch (e: IOException) {
            throw FileNotFoundException(e.message)
        }
        return cursor
    }

    override fun queryChildDocuments(
        parentId: String,
        projection: Array<String>?,
        sortOrder: String?
    ): Cursor {
        val cols = projection ?: arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_FLAGS
        )
        val cursor = MatrixCursor(cols)
        val (fs, parentPath) = resolve(parentId)
        try {
            val entries = fs.list(parentPath)
            for (entry in entries) {
                val childPath = parentPath.trimEnd('/') + "/" + entry.name
                val childId = "${peerOf(parentId)}|$childPath"
                val flags = if (entry.isDirectory) {
                    DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE or
                        DocumentsContract.Document.FLAG_SUPPORTS_DELETE or
                        DocumentsContract.Document.FLAG_SUPPORTS_RENAME
                } else {
                    DocumentsContract.Document.FLAG_SUPPORTS_WRITE or
                        DocumentsContract.Document.FLAG_SUPPORTS_DELETE or
                        DocumentsContract.Document.FLAG_SUPPORTS_RENAME
                }
                val mimeType = if (entry.isDirectory) {
                    DocumentsContract.Document.MIME_TYPE_DIR
                } else {
                    val ext = entry.name.substringAfterLast('.', "")
                    MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext.lowercase()) ?: "application/octet-stream"
                }
                val size = if (entry.isDirectory) null else entry.size
                addDocumentRow(cursor, childId, entry.name, mimeType, size, entry.modified, flags)
            }
        } catch (e: IOException) {
            throw FileNotFoundException(e.message)
        }
        cursor.setNotificationUri(
            context!!.contentResolver,
            DocumentsContract.buildChildDocumentsUri(AppState.DOCUMENTS_AUTHORITY, parentId)
        )
        return cursor
    }

    override fun isChildDocument(parentId: String, documentId: String): Boolean {
        val (parentPeer, parentPath) = resolve(parentId)
        val (docPeer, docPath) = resolve(documentId)
        if (parentPeer != docPeer) return false
        if (docPath == parentPath) return true
        val normalizedParent = parentPath.trimEnd('/') + "/"
        return docPath.startsWith(normalizedParent)
    }

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?
    ): ParcelFileDescriptor {
        val (fs, path) = resolve(documentId)
        val file: RemoteFile
        val initialSize: Long
        try {
            if (mode.contains('w')) {
                val truncate = mode.contains('t') || mode == "w"
                file = fs.openWrite(path, truncate)
                initialSize = if (truncate) 0L else fs.stat(path).size
            } else {
                file = fs.openRead(path)
                initialSize = fs.stat(path).size
            }
        } catch (e: IOException) {
            throw FileNotFoundException(e.message)
        }
        val callback = object : ProxyFileDescriptorCallback() {
            @Volatile
            private var currentSize: Long = initialSize

            override fun onGetSize(): Long = currentSize

            override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                try {
                    var total = 0
                    while (total < size) {
                        val remaining = (size - total).toInt()
                        val temp = ByteArray(remaining)
                        val read = file.read(offset + total, temp, remaining)
                        if (read <= 0) break
                        System.arraycopy(temp, 0, data, total, read)
                        total += read
                    }
                    return total
                } catch (e: IOException) {
                    throw ErrnoException("io", OsConstants.EIO)
                }
            }

            override fun onWrite(offset: Long, size: Int, data: ByteArray): Int {
                try {
                    file.write(offset, data, size)
                    currentSize = maxOf(currentSize, offset + size)
                    return size
                } catch (e: IOException) {
                    throw ErrnoException("io", OsConstants.EIO)
                }
            }

            override fun onFsync() {}

            override fun onRelease() {
                try {
                    file.close()
                } catch (_: Exception) {}
            }
        }

        val storageManager = context!!.getSystemService(StorageManager::class.java)
        return storageManager.openProxyFileDescriptor(
            ParcelFileDescriptor.parseMode(mode),
            callback,
            handler
        )
    }

    override fun createDocument(
        parentId: String,
        mimeType: String,
        displayName: String
    ): String {
        val (fs, parentPath) = resolve(parentId)
        try {
            val ext = displayName.substringAfterLast('.', "")
            val baseName = displayName.substringBeforeLast('.', displayName)
            var candidate = displayName
            var counter = 1
            while (true) {
                try {
                    fs.stat(parentPath.trimEnd('/') + "/" + candidate)
                    candidate = if (ext.isNotEmpty()) {
                        "$baseName ($counter).$ext"
                    } else {
                        "$baseName ($counter)"
                    }
                    counter++
                } catch (_: IOException) {
                    break
                }
            }
            val newPath = parentPath.trimEnd('/') + "/" + candidate
            if (mimeType == DocumentsContract.Document.MIME_TYPE_DIR) {
                fs.mkdir(newPath)
            } else {
                fs.createFile(newPath)
            }
            notifyParent(parentId)
            return "${peerOf(parentId)}|$newPath"
        } catch (e: IOException) {
            throw FileNotFoundException(e.message)
        }
    }

    override fun deleteDocument(documentId: String) {
        val (fs, path) = resolve(documentId)
        try {
            fs.delete(path)
            notifyParent("${peerOf(documentId)}|${parentOf(path)}")
        } catch (e: IOException) {
            throw FileNotFoundException(e.message)
        }
    }

    override fun renameDocument(documentId: String, displayName: String): String {
        val (fs, path) = resolve(documentId)
        try {
            val parentPath = parentOf(path)
            val newPath = parentPath.trimEnd('/') + "/" + displayName
            fs.rename(path, newPath)
            notifyParent("${peerOf(documentId)}|$parentPath")
            return "${peerOf(documentId)}|$newPath"
        } catch (e: IOException) {
            throw FileNotFoundException(e.message)
        }
    }

    private fun peerOf(id: String) = id.substringBefore('|')

    private fun parentOf(path: String) = path.trimEnd('/').substringBeforeLast('/').ifEmpty { "/" }

    private fun nameOf(path: String) = path.trimEnd('/').substringAfterLast('/').ifEmpty { "/" }

    private fun addDocumentRow(cursor: MatrixCursor, id: String, name: String, mime: String, size: Long?,
                               modified: Long, flags: Int) {
        cursor.newRow()
            .add(DocumentsContract.Document.COLUMN_DOCUMENT_ID, id)
            .add(DocumentsContract.Document.COLUMN_DISPLAY_NAME, name)
            .add(DocumentsContract.Document.COLUMN_MIME_TYPE, mime)
            .add(DocumentsContract.Document.COLUMN_SIZE, size)
            .add(DocumentsContract.Document.COLUMN_LAST_MODIFIED, modified)
            .add(DocumentsContract.Document.COLUMN_FLAGS, flags)
    }

    private fun resolve(id: String): Pair<RemoteFs, String> {
        val peerId = id.substringBefore('|')
        val path = id.substringAfter('|')
        val fs = AppState.remoteFs(peerId)
            ?: throw FileNotFoundException("Peer not connected")
        return Pair(fs, path)
    }

    private fun notifyParent(parentId: String) {
        context!!.contentResolver.notifyChange(
            DocumentsContract.buildChildDocumentsUri(AppState.DOCUMENTS_AUTHORITY, parentId),
            null
        )
    }
}
