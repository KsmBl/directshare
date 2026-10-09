package io.github.ksmbl.directshare.core

import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.config.keys.PublicKeyEntry
import org.apache.sshd.common.config.keys.PublicKeyEntryResolver
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.common.util.io.PathUtils
import org.apache.sshd.common.util.security.SecurityUtils
import java.io.File
import java.security.KeyPair
import java.security.PublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

/** ed25519 keys in the formats the Linux side speaks (OpenSSH public key lines). */
object Keys {
    /** Call once at startup. MINA looks for a home folder, which Android doesn't have. */
    fun init(homeDir: File) {
        homeDir.mkdirs()
        System.setProperty("user.home", homeDir.absolutePath)
        PathUtils.setUserHomeFolderResolver { homeDir.toPath() }
    }

    fun generate(): KeyPair = KeyUtils.generateKeyPair(KeyPairProvider.SSH_ED25519, 256)

    /** "ssh-ed25519 AAAA... comment" */
    fun publicKeyLine(key: PublicKey, comment: String): String =
        PublicKeyEntry.toString(key) + if (comment.isNotEmpty()) " $comment" else ""

    /** Parses an OpenSSH public key line; only ssh-ed25519 is accepted. */
    fun parsePublicKey(line: String): PublicKey {
        val trimmed = line.trim()
        require(Regex("ssh-ed25519 [A-Za-z0-9+/=]+( [^\\n]*)?").matches(trimmed)) { "invalid public key" }
        return PublicKeyEntry.parsePublicKeyEntry(trimmed)
            .resolvePublicKey(null, emptyMap(), PublicKeyEntryResolver.FAILING)
            ?: throw IllegalArgumentException("invalid public key")
    }

    fun same(a: PublicKey, b: PublicKey): Boolean = KeyUtils.compareKeys(a, b)

    /** Host key, created on first use and kept in [file]. */
    fun loadOrCreate(file: File): KeyPair {
        if (file.exists()) {
            runCatching { return decode(file.readBytes()) }
        }
        val pair = generate()
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.writeBytes(encode(pair))
        tmp.renameTo(file)
        return pair
    }

    private fun encode(pair: KeyPair): ByteArray {
        val pub = pair.public.encoded
        val priv = pair.private.encoded
        return byteArrayOf((pub.size shr 8).toByte(), pub.size.toByte()) + pub + priv
    }

    private fun decode(data: ByteArray): KeyPair {
        val pubLen = ((data[0].toInt() and 0xff) shl 8) or (data[1].toInt() and 0xff)
        val factory = SecurityUtils.getKeyFactory(SecurityUtils.EDDSA)
        val pub = factory.generatePublic(X509EncodedKeySpec(data.copyOfRange(2, 2 + pubLen)))
        val priv = factory.generatePrivate(PKCS8EncodedKeySpec(data.copyOfRange(2 + pubLen, data.size)))
        return KeyPair(pub, priv)
    }
}
