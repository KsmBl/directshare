package io.github.ksmbl.directshare.jvmpeer

import io.github.ksmbl.directshare.core.Engine
import io.github.ksmbl.directshare.core.EngineListener
import io.github.ksmbl.directshare.core.IncomingRequest
import io.github.ksmbl.directshare.core.Keys
import io.github.ksmbl.directshare.core.Link
import io.github.ksmbl.directshare.core.Peer
import io.github.ksmbl.directshare.core.SessionInfo
import io.github.ksmbl.directshare.core.SessionState
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Headless phone engine for end-to-end tests against the Linux app (tests/e2e_android_jvm.sh).
 * Mirrors tests/headless_peer.py: --role initiator|responder --marker-dir DIR [--decline].
 * The "phone storage" is "/" so the Linux side's path-based checks work unchanged.
 */
fun main(args: Array<String>) {
    val opts = args.toList()
    val role = opts[opts.indexOf("--role") + 1]
    val markerDir = File(opts[opts.indexOf("--marker-dir") + 1])
    val decline = "--decline" in opts
    val peerRole = if (role == "initiator") "responder" else "initiator"
    val name = "jvm-$role"
    fun log(vararg parts: Any?) = println("[$name] " + parts.joinToString(" "))

    File(markerDir, "marker-$role").writeText("marker-$role\n")
    val home = System.getenv("DIRECTSHARE_HOME")?.let { File(it) } ?: Files.createTempDirectory("ds").toFile()
    Keys.init(File(home, "home"))

    val connected = CountDownLatch(1)
    val peerMounted = CountDownLatch(1)
    val ended = CountDownLatch(1)
    var last: SessionInfo? = null
    var peers: List<Peer> = emptyList()
    lateinit var engine: Engine

    val listener = object : EngineListener {
        override fun linksChanged(links: List<Link>) = log("links:", links.map { "${it.name} ${it.address}" })
        override fun peersChanged(peers_: List<Peer>) { peers = peers_; log("peers:", peers_.map { it.title }) }
        override fun incomingRequest(request: IncomingRequest) {
            log("incoming request from", request.peerTitle, "code", request.code)
            engine.answerRequest(request.id, !decline)
        }
        override fun requestCancelled(requestId: String) = log("request cancelled")
        override fun sessionChanged(session: SessionInfo) {
            log("session:", session.state, if (session.peerMounted) "peer_mounted" else "", session.message)
            last = session
            if (session.state == SessionState.CONNECTED) connected.countDown()
            if (session.peerMounted) peerMounted.countDown()
            if (session.state == SessionState.ENDED) ended.countDown()
        }
        override fun notice(text: String) = log("notice:", text)
    }
    engine = Engine("phone-$role", System.getProperty("user.name"), Paths.get("/"), File(home, "data"), listener)
    engine.start()

    var ok = true
    fun check(): Boolean {
        val peerId = last!!.peerId
        val fs = engine.remoteFs(peerId) ?: run { log("FAIL no remote fs"); return false }
        var good = true
        val marker = "${markerDir.path}/marker-$peerRole"
        val buf = ByteArray(256)
        val n = fs.openRead(marker).use { it.read(0, buf, buf.size) }
        if (n > 0 && String(buf, 0, n).trim() == "marker-$peerRole") log("OK read peer file", marker)
        else { log("FAIL read peer file", marker); good = false }
        val written = "${markerDir.path}/written-by-$name"
        fs.openWrite(written, truncate = true).use { it.write(0, "hello".toByteArray(), 5) }
        if (fs.stat(written).size == 5L) log("OK wrote", written) else { log("FAIL write"); good = false }
        val listed = fs.list(markerDir.path).map { it.name }
        if ("marker-$peerRole" in listed) log("OK listed", listed.size, "entries") else { log("FAIL list", listed); good = false }
        if (runCatching { fs.list("/root") }.isFailure) log("OK /root is denied")
        else { log("FAIL /root readable"); good = false }
        return good
    }

    try {
        if (role == "initiator") {
            val deadline = System.currentTimeMillis() + 20_000
            while (peers.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(200)
            if (peers.isEmpty()) { log("FAIL no peer discovered"); exitProcess(1) }
            engine.requestShare(peers[0].id)
            if (decline) {
                ended.await(30, TimeUnit.SECONDS)
                ok = last?.message?.contains("declined") == true
                log(if (ok) "OK declined" else "FAIL expected decline: ${last?.message}")
            } else {
                if (!connected.await(40, TimeUnit.SECONDS)) { log("FAIL not connected: ${last?.message}"); exitProcess(1) }
                ok = check() && ok
                peerMounted.await(20, TimeUnit.SECONDS)
                Thread.sleep(4000)
                engine.stopShare(peers[0].id)
                if (!ended.await(15, TimeUnit.SECONDS)) { log("FAIL did not end"); ok = false }
                if (engine.remoteFs(peers[0].id) != null) { log("FAIL remote fs still open"); ok = false }
                else log("OK closed after stop")
            }
        } else {
            if (decline) {
                Thread.sleep(15_000)
            } else {
                if (!connected.await(60, TimeUnit.SECONDS)) { log("FAIL not connected: ${last?.message}"); exitProcess(1) }
                ok = check() && ok
                if (!ended.await(40, TimeUnit.SECONDS)) { log("FAIL session did not end"); ok = false }
                else log("OK ended after peer stopped:", last?.message)
            }
        }
    } finally {
        engine.shutdown()
    }
    log("RESULT", if (ok) "PASS" else "FAIL")
    exitProcess(if (ok) 0 else 1)
}
