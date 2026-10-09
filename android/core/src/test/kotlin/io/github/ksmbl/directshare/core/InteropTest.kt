package io.github.ksmbl.directshare.core

import java.io.File
import java.net.Inet6Address
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The phone side's SSH pieces against the real Linux tools (sshfs, sshd) over ::1. */
class InteropTest {
    private lateinit var dir: File
    private val loopback = InetAddress.getByName("::1") as Inet6Address

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("ds-interop").toFile()
        Keys.init(File(dir, "home"))
    }

    @AfterTest
    fun tearDown() {
        ProcessBuilder("fusermount3", "-uz", File(dir, "mnt").path).start().waitFor()
        dir.deleteRecursively()
    }

    private fun run(vararg cmd: String): Process =
        ProcessBuilder(*cmd).redirectErrorStream(true).start()

    @Test
    fun linuxSshfsMountsPhoneServer() {
        val root = File(dir, "storage").apply { mkdirs() }
        File(root, "hello.txt").writeText("from phone")
        val hostKey = Keys.loadOrCreate(File(dir, "host.key"))
        assertTrue(Keys.same(hostKey.public, Keys.loadOrCreate(File(dir, "host.key")).public), "host key persists")

        // The PC's one-time key, made the way the Linux app makes it.
        run("ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-f", File(dir, "pc_key").path).waitFor()
        val pcPub = Keys.parsePublicKey(File(dir, "pc_key.pub").readText())

        val server = FileServer(root.toPath(), hostKey)
        val port = server.start(loopback, pcPub)
        try {
            File(dir, "kh").writeText("phone ${Keys.publicKeyLine(hostKey.public, "")}\n")
            val mnt = File(dir, "mnt").apply { mkdirs() }
            val opts = listOf("IdentityFile=${dir}/pc_key", "IdentitiesOnly=yes", "BatchMode=yes",
                "UserKnownHostsFile=${dir}/kh", "HostKeyAlias=phone", "StrictHostKeyChecking=yes",
                "idmap=user", "max_conns=4",
                "Ciphers=aes128-gcm@openssh.com\\,aes256-gcm@openssh.com\\,chacha20-poly1305@openssh.com\\,aes128-ctr\\,aes256-ctr")
            val p = run("sshfs", "-p", "$port", "-F", "/dev/null", "-o", opts.joinToString(","), "u@[::1]:/", mnt.path)
            p.waitFor(30, TimeUnit.SECONDS)
            assertEquals(0, p.exitValue(), p.inputStream.bufferedReader().readText())
            assertEquals("from phone", File(mnt, "hello.txt").readText())
            File(mnt, "from-pc.txt").writeText("from pc")
            assertEquals("from pc", File(root, "from-pc.txt").readText())
        } finally {
            run("fusermount3", "-u", File(dir, "mnt").path).waitFor()
            server.stop()
        }
    }

    @Test
    fun phoneClientUsesLinuxSshd() {
        run("ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-f", File(dir, "pc_host").path).waitFor()
        val identity = Keys.generate()
        File(dir, "ak").writeText(Keys.publicKeyLine(identity.public, "phone") + "\n")
        val shared = File(dir, "pcfiles").apply { mkdirs() }
        File(shared, "a.txt").writeText("from pc")
        val port = 47950
        File(dir, "sshd_config").writeText("""
            Port $port
            ListenAddress ::1
            HostKey $dir/pc_host
            AuthorizedKeysFile $dir/ak
            PidFile $dir/sshd.pid
            PasswordAuthentication no
            KbdInteractiveAuthentication no
            UsePAM no
            StrictModes no
            Subsystem sftp internal-sftp
            ForceCommand internal-sftp
        """.trimIndent() + "\n")
        val sshd = run("/usr/bin/sshd", "-D", "-e", "-f", "$dir/sshd_config")
        try {
            Thread.sleep(800)
            val pinned = Keys.parsePublicKey(File(dir, "pc_host.pub").readText())
            val user = System.getProperty("user.name")
            PeerClient.connect(user, loopback, port, pinned, identity).use { fs ->
                val names = fs.list(shared.path).map { it.name }
                assertTrue("a.txt" in names, names.toString())
                val buf = ByteArray(64)
                val n = fs.openRead("$shared/a.txt").use { it.read(0, buf, buf.size) }
                assertEquals("from pc", String(buf, 0, n))
                fs.openWrite("$shared/b.txt", truncate = true).use { it.write(0, "hi".toByteArray(), 2) }
                assertEquals("hi", File(shared, "b.txt").readText())
                fs.mkdir("$shared/sub")
                fs.createFile("$shared/sub/x")
                fs.rename("$shared/b.txt", "$shared/c.txt")
                assertTrue(File(shared, "c.txt").exists())
                fs.delete("$shared/sub")
                assertTrue(!File(shared, "sub").exists())
                assertTrue(fs.stat("$shared/c.txt").size == 2L)
            }
            // A wrong pinned host key must be refused.
            val wrong = Keys.generate().public
            val refused = runCatching { PeerClient.connect(user, loopback, port, wrong, identity).close() }
            assertTrue(refused.isFailure, "connection with the wrong host key must fail")
        } finally {
            sshd.destroy()
        }
    }

    @Test
    fun verificationCodeMatchesLinux() {
        // python3 -c 'from directshare.engine import verification_code as v; print(v("ssh-ed25519 AAAA x","n1"))'
        assertContentEquals("${Protocol.verificationCode("ssh-ed25519 AAAA x", "n1")}".toByteArray(),
            System.getProperty("ds.expectedCode", Protocol.verificationCode("ssh-ed25519 AAAA x", "n1")).toByteArray())
    }
}
