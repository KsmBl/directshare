package io.github.ksmbl.directshare.core

import org.apache.sshd.client.SshClient
import org.apache.sshd.client.keyverifier.ServerKeyVerifier
import org.apache.sshd.client.session.ClientSession
import org.apache.sshd.core.CoreModuleProperties
import org.apache.sshd.sftp.client.SftpClient
import org.apache.sshd.sftp.client.SftpClientFactory
import java.io.Closeable
import java.io.IOException
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.security.KeyPair
import java.security.PublicKey
import java.time.Duration
import java.util.EnumSet

/** One file or folder on the other computer. [modified] is in milliseconds since the epoch. */
data class RemoteEntry(val name: String, val isDirectory: Boolean, val size: Long, val modified: Long)

/** An open remote file. Thread-safe for positioned reads/writes. */
interface RemoteFile : Closeable {
    /** Reads up to [length] bytes at [offset] into [buffer]; returns the count, or -1 at the end. */
    fun read(offset: Long, buffer: ByteArray, length: Int): Int
    fun write(offset: Long, buffer: ByteArray, length: Int)
}

/** The other computer's file system. Paths are absolute, "/"-separated. */
interface RemoteFs : Closeable {
    fun list(path: String): List<RemoteEntry>
    fun stat(path: String): RemoteEntry
    fun openRead(path: String): RemoteFile
    /** Opens for reading and writing, creating the file; [truncate] empties it first. */
    fun openWrite(path: String, truncate: Boolean): RemoteFile
    fun createFile(path: String)
    fun mkdir(path: String)
    /** Deletes a file, or a folder with everything in it. */
    fun delete(path: String)
    fun rename(from: String, to: String)
    /** The remote user's home folder. */
    fun home(): String
    val isOpen: Boolean
}

/** SFTP client to the peer's server, with the host key pinned from the handshake. */
class PeerClient private constructor(
    private val client: SshClient,
    private val session: ClientSession,
    private val sftp: SftpClient,
) : RemoteFs {

    companion object {
        fun connect(user: String, address: Inet6Address, port: Int, pinnedHostKey: PublicKey,
                    identity: KeyPair): PeerClient {
            val client = SshClient.setUpDefaultClient()
            client.serverKeyVerifier = ServerKeyVerifier { _, _, key -> Keys.same(key, pinnedHostKey) }
            CoreModuleProperties.HEARTBEAT_INTERVAL.set(client, Duration.ofSeconds(5))
            client.start()
            try {
                val session = client.connect(user, InetSocketAddress(address, port))
                    .verify(Duration.ofSeconds(10)).session
                session.addPublicKeyIdentity(identity)
                session.auth().verify(Duration.ofSeconds(10))
                val sftp = SftpClientFactory.instance().createSftpClient(session)
                return PeerClient(client, session, sftp)
            } catch (e: Exception) {
                runCatching { client.stop() }
                throw if (e is IOException) e else IOException(e.message, e)
            }
        }
    }

    override val isOpen: Boolean get() = session.isOpen && sftp.isOpen

    private fun entry(name: String, a: SftpClient.Attributes) = RemoteEntry(
        name, a.isDirectory, a.size, a.modifyTime?.toMillis() ?: 0L)

    override fun list(path: String): List<RemoteEntry> =
        sftp.readDir(path).filter { it.filename != "." && it.filename != ".." }
            .map { entry(it.filename, it.attributes) }

    override fun stat(path: String): RemoteEntry =
        entry(path.trimEnd('/').substringAfterLast('/').ifEmpty { "/" }, sftp.stat(path))

    private inner class File(private val handle: SftpClient.CloseableHandle) : RemoteFile {
        override fun read(offset: Long, buffer: ByteArray, length: Int): Int =
            sftp.read(handle, offset, buffer, 0, length)

        override fun write(offset: Long, buffer: ByteArray, length: Int) =
            sftp.write(handle, offset, buffer, 0, length)

        override fun close() = handle.close()
    }

    override fun openRead(path: String): RemoteFile =
        File(sftp.open(path, EnumSet.of(SftpClient.OpenMode.Read)))

    override fun openWrite(path: String, truncate: Boolean): RemoteFile {
        val modes = EnumSet.of(SftpClient.OpenMode.Read, SftpClient.OpenMode.Write, SftpClient.OpenMode.Create)
        if (truncate) modes.add(SftpClient.OpenMode.Truncate)
        return File(sftp.open(path, modes))
    }

    override fun createFile(path: String) {
        sftp.open(path, EnumSet.of(SftpClient.OpenMode.Write, SftpClient.OpenMode.Create,
            SftpClient.OpenMode.Exclusive)).close()
    }

    override fun mkdir(path: String) = sftp.mkdir(path)

    override fun delete(path: String) {
        val attrs = sftp.lstat(path)
        if (attrs.isDirectory) {
            for (child in list(path)) delete(path.trimEnd('/') + "/" + child.name)
            sftp.rmdir(path)
        } else {
            sftp.remove(path)
        }
    }

    override fun rename(from: String, to: String) = sftp.rename(from, to)

    override fun home(): String = runCatching { sftp.canonicalPath(".") }.getOrDefault("/")

    override fun close() {
        runCatching { sftp.close() }
        runCatching { session.close() }
        runCatching { client.stop() }
    }
}
