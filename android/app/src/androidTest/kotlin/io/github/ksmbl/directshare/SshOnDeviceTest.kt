package io.github.ksmbl.directshare

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ksmbl.directshare.core.FileServer
import io.github.ksmbl.directshare.core.Keys
import io.github.ksmbl.directshare.core.PeerClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.Inet6Address
import java.net.InetAddress

/** The SSH stack (MINA SSHD + EdDSA) on Android's runtime: server and client over loopback. */
@RunWith(AndroidJUnit4::class)
class SshOnDeviceTest {
    @Test
    fun serverAndClientWorkOnAndroid() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        Keys.init(File(context.filesDir, "ssh-home"))
        val root = File(context.cacheDir, "share-root").apply { deleteRecursively(); mkdirs() }
        File(root, "hello.txt").writeText("from android")

        val hostKey = Keys.loadOrCreate(File(context.filesDir, "test-host.key"))
        val clientKey = Keys.generate()
        val parsed = Keys.parsePublicKey(Keys.publicKeyLine(clientKey.public, "test"))
        val loopback = InetAddress.getByName("::1") as Inet6Address

        val server = FileServer(root.toPath(), hostKey)
        val port = server.start(loopback, parsed)
        try {
            PeerClient.connect("android", loopback, port, hostKey.public, clientKey).use { fs ->
                assertTrue(fs.list("/").any { it.name == "hello.txt" })
                val buf = ByteArray(64)
                val n = fs.openRead("/hello.txt").use { it.read(0, buf, buf.size) }
                assertEquals("from android", String(buf, 0, n))
                fs.openWrite("/new.txt", truncate = true).use { it.write(0, "x".toByteArray(), 1) }
                assertEquals("x", File(root, "new.txt").readText())
                assertEquals("/", fs.home())
            }
        } finally {
            server.stop()
        }
    }
}
