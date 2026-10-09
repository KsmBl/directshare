package io.github.ksmbl.directshare

import android.content.pm.ProviderInfo
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ksmbl.directshare.core.FileServer
import io.github.ksmbl.directshare.core.Keys
import io.github.ksmbl.directshare.core.PeerClient
import io.github.ksmbl.directshare.core.SessionInfo
import io.github.ksmbl.directshare.core.SessionState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.Inet6Address
import java.net.InetAddress

/** The Files-app view of a connected computer, backed by a real SFTP connection over loopback. */
@RunWith(AndroidJUnit4::class)
class DocumentsProviderTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var server: FileServer
    private lateinit var client: PeerClient
    private lateinit var root: File
    private lateinit var provider: PeerDocumentsProvider
    private val peer = "peer1"

    @Before
    fun setUp() {
        Keys.init(File(context.filesDir, "ssh-home"))
        root = File(context.cacheDir, "pc").apply { deleteRecursively(); mkdirs() }
        File(root, "docs").mkdirs()
        File(root, "docs/report.txt").writeText("quarterly numbers")
        File(root, "photo.jpg").writeBytes(ByteArray(300_000) { (it % 251).toByte() })
        val hostKey = Keys.generate()
        val clientKey = Keys.generate()
        val loopback = InetAddress.getByName("::1") as Inet6Address
        server = FileServer(root.toPath(), hostKey)
        val port = server.start(loopback, clientKey.public)
        client = PeerClient.connect("pc", loopback, port, hostKey.public, clientKey)
        AppState.testFs[peer] = client
        AppState.sessions.value = mapOf(peer to SessionInfo(peer, "alice@laptop", "laptop", SessionState.CONNECTED))
        provider = PeerDocumentsProvider()
        provider.attachInfo(context, ProviderInfo().apply {
            authority = AppState.DOCUMENTS_AUTHORITY
            exported = true
            grantUriPermissions = true
            readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
            writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
        })
    }

    @After
    fun tearDown() {
        AppState.testFs.clear()
        AppState.sessions.value = emptyMap()
        client.close()
        server.stop()
    }

    private fun names(parent: String, projection: Array<String>? = null): Map<String, String> {
        val result = mutableMapOf<String, String>()
        provider.queryChildDocuments(parent, projection, null as String?).use { c ->
            val id = c.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID)
            val name = c.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME)
            while (c.moveToNext()) result[c.getString(name)] = c.getString(id)
        }
        return result
    }

    @Test
    fun rootsListOneEntryPerView() {
        provider.queryRoots(null).use { c ->
            assertEquals(2, c.count)
            val ids = mutableListOf<String>()
            while (c.moveToNext()) ids += c.getString(c.getColumnIndexOrThrow(Root.COLUMN_DOCUMENT_ID))
            assertTrue(ids.contains("$peer|/"))
        }
    }

    @Test
    fun browseIntoFoldersWithCallerProjection() {
        // The Files app passes its own projection, in its own column order.
        val projection = arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_DOCUMENT_ID)
        val top = names("$peer|/", projection)
        assertTrue(top.keys.containsAll(listOf("docs", "photo.jpg")))
        val docs = names(top.getValue("docs"), projection)       // the child id must be usable
        assertEquals("$peer|/docs/report.txt", docs["report.txt"])
        provider.queryDocument(docs.getValue("report.txt"), null).use { c ->
            c.moveToFirst()
            assertEquals("text/plain", c.getString(c.getColumnIndexOrThrow(Document.COLUMN_MIME_TYPE)))
            assertEquals(17L, c.getLong(c.getColumnIndexOrThrow(Document.COLUMN_SIZE)))
        }
    }

    @Test
    fun readLargeFileAndWriteNewOne() {
        val pfd = provider.openDocument("$peer|/photo.jpg", "r", null)
        val bytes = ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes() }
        assertEquals(300_000, bytes.size)
        assertTrue(bytes.withIndex().all { (i, b) -> b == (i % 251).toByte() })

        val newId = provider.createDocument("$peer|/docs", "text/plain", "note.txt")
        assertEquals("$peer|/docs/note.txt", newId)
        ParcelFileDescriptor.AutoCloseOutputStream(provider.openDocument(newId, "w", null)).use {
            it.write("written from the phone".toByteArray())
        }
        Thread.sleep(300)
        assertEquals("written from the phone", File(root, "docs/note.txt").readText())
        // Same name again gets a free name instead of overwriting.
        assertEquals("$peer|/docs/note (1).txt", provider.createDocument("$peer|/docs", "text/plain", "note.txt"))
    }

    @Test
    fun renameAndDelete() {
        val renamed = provider.renameDocument("$peer|/docs/report.txt", "final.txt")
        assertEquals("$peer|/docs/final.txt", renamed)
        assertTrue(File(root, "docs/final.txt").exists())
        provider.deleteDocument("$peer|/docs")
        assertTrue(!File(root, "docs").exists())
        assertTrue(provider.isChildDocument("$peer|/", "$peer|/photo.jpg"))
    }
}
