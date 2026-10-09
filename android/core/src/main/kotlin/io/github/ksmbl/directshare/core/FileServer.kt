package io.github.ksmbl.directshare.core

import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.pubkey.PublickeyAuthenticator
import org.apache.sshd.server.forward.RejectAllForwardingFilter
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import java.io.IOException
import java.net.Inet6Address
import java.nio.file.Path
import java.security.KeyPair
import java.security.PublicKey

/**
 * SFTP-only server for one peer: accepts exactly one public key, serves [root] as "/",
 * listens only on the cable's link-local address. Same rules as the Linux side's sshd.
 */
class FileServer(private val root: Path, private val hostKey: KeyPair) {
    private var server: SshServer? = null

    val port: Int get() = server?.port ?: 0

    /** Starts on the first free port from [Protocol.SSH_PORT]; returns the port. */
    fun start(bindAddress: Inet6Address, authorizedKey: PublicKey): Int {
        var lastError: IOException? = null
        for (port in Protocol.SSH_PORT until Protocol.SSH_PORT + Protocol.PORT_SCAN_RANGE) {
            val s = SshServer.setUpDefaultServer()
            s.host = bindAddress.hostAddress  // includes the %scope
            s.port = port
            s.keyPairProvider = KeyPairProvider.wrap(hostKey)
            s.publickeyAuthenticator = PublickeyAuthenticator { _, key, _ -> Keys.same(key, authorizedKey) }
            s.passwordAuthenticator = null
            s.keyboardInteractiveAuthenticator = null
            s.forwardingFilter = RejectAllForwardingFilter.INSTANCE
            s.subsystemFactories = listOf(SftpSubsystemFactory.Builder().build())
            s.fileSystemFactory = VirtualFileSystemFactory(root)
            try {
                s.start()
                server = s
                return port
            } catch (e: IOException) {
                lastError = e
                runCatching { s.stop(true) }
            }
        }
        throw IOException("Could not start the file server", lastError)
    }

    fun stop() {
        runCatching { server?.stop(true) }
        server = null
    }
}
