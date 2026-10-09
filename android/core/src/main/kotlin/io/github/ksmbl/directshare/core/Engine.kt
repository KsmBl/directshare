package io.github.ksmbl.directshare.core

import java.net.InetSocketAddress
import java.net.Socket
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.security.KeyPair
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.json.JSONObject

enum class SessionState { WAITING, CONNECTING, CONNECTED, ENDED }

data class SessionInfo(
    val peerId: String, val peerTitle: String, val peerHost: String, val state: SessionState,
    val code: String = "", val peerMounted: Boolean = false, val message: String = "", val linkName: String = "",
)

data class IncomingRequest(
    val id: String, val peerId: String, val peerHost: String, val peerUser: String,
    val ifname: String, val code: String,
) {
    val peerTitle: String get() = "$peerUser@$peerHost"
}

interface EngineListener {
    fun linksChanged(links: List<Link>)
    fun peersChanged(peers: List<Peer>)
    fun incomingRequest(request: IncomingRequest)
    fun requestCancelled(requestId: String)
    fun sessionChanged(session: SessionInfo)
    fun notice(text: String)
}

/** host: device name shown to the PC. storageRoot: what the PC sees as "/". dataDir: private app folder. */
class Engine(
    private val host: String,
    private val user: String,
    private val storageRoot: java.nio.file.Path,
    private val dataDir: java.io.File,
    private val listener: EngineListener,
) {
    val id: String = UUID.randomUUID().toString().replace("-", "")

    private val sessions = mutableMapOf<String, Session>()
    private val pending = mutableMapOf<String, PendingRequest>()
    private val lock = Any()
    @Volatile private var stopping = false
    @Volatile private var links: List<Link> = emptyList()
    private var serverSocket: ServerSocket? = null
    private var controlPort = 0
    private var discovery: Discovery? = null
    private var hostKey: KeyPair? = null

    private class Session(val peer: Peer) {
        @Volatile var info: SessionInfo = SessionInfo(peer.id, peer.title, peer.host, SessionState.WAITING)
        var channel: Channel? = null
        var server: FileServer? = null
        @Volatile var client: PeerClient? = null
        var keyPair: KeyPair? = null
        @Volatile var ended = false
        val lock = Any()
    }

    private class PendingRequest(val request: IncomingRequest, val latch: CountDownLatch, val answer: MutableList<Boolean>)

    /** Start the engine: bind control port, start accept loop, start discovery. */
    fun start() {
        hostKey = Keys.loadOrCreate(java.io.File(dataDir, "host.key"))
        serverSocket = listen()
        thread(isDaemon = true, name = "control-accept") { acceptLoop() }
        discovery = Discovery(id, host, user, controlPort, ::onLinks, listener::peersChanged)
        discovery?.start()
    }

    /** Shut down: decline pending, end sessions, stop discovery, close server socket. */
    fun shutdown() {
        stopping = true
        val pendingCopy: List<PendingRequest>
        val sessionCopy: List<Session>
        synchronized(lock) {
            pendingCopy = pending.values.toList()
            sessionCopy = sessions.values.toList()
        }
        for (p in pendingCopy) {
            p.answer.add(false)
            p.latch.countDown()
        }
        for (s in sessionCopy) {
            end(s, "This computer closed the share", true)
        }
        discovery?.stop()
        serverSocket?.close()
    }

    /** Request a share from a known peer. */
    fun requestShare(peerId: String) {
        val peer = discovery?.peer(peerId)
        if (peer == null) {
            listener.notice("That computer is no longer reachable")
            return
        }
        synchronized(lock) {
            if (sessions.containsKey(peerId)) return
        }
        thread(isDaemon = true, name = "session-out") { initiate(peer) }
    }

    /** Answer a pending incoming request. */
    fun answerRequest(requestId: String, accept: Boolean) {
        val entry = synchronized(lock) { pending[requestId] }
        if (entry != null) {
            entry.answer.add(accept)
            entry.latch.countDown()
        }
    }

    /** Stop sharing with a peer. */
    fun stopShare(peerId: String) {
        val session = synchronized(lock) { sessions[peerId] }
        if (session != null) {
            thread(isDaemon = true, name = "session-stop") { end(session, "Sharing stopped", true) }
        }
    }

    /** Cancel a session (alias for stopShare). */
    fun cancel(peerId: String) = stopShare(peerId)

    /** List current sessions. */
    fun sessions(): List<SessionInfo> {
        synchronized(lock) {
            return sessions.values.map { it.info }
        }
    }

    /** The connected peer's file system for the document provider, or null. */
    fun remoteFs(peerId: String): RemoteFs? {
        val session = synchronized(lock) { sessions[peerId] }
        if (session != null && session.info.state == SessionState.CONNECTED) {
            return session.client
        }
        return null
    }

    private fun listen(): ServerSocket {
        for (port in Protocol.CONTROL_PORT until Protocol.CONTROL_PORT + Protocol.PORT_SCAN_RANGE) {
            val sock = ServerSocket()
            sock.setReuseAddress(true)
            try {
                sock.bind(InetSocketAddress("::", port))
            } catch (e: Exception) {
                sock.close()
                continue
            }
            controlPort = port
            return sock
        }
        throw java.io.IOException("No free control port")
    }

    private fun acceptLoop() {
        val sock = serverSocket ?: return
        while (!stopping) {
            try {
                val socket = sock.accept()
                val remote = socket.inetAddress
                if (remote is java.net.Inet6Address && remote.isLinkLocalAddress) {
                    val scopeId = remote.scopeId
                    val link = links.find { it.index == scopeId }
                    if (link != null) {
                        thread(isDaemon = true, name = "session-in") { respond(socket, link) }
                    } else {
                        socket.close()
                    }
                } else {
                    socket.close()
                }
            } catch (e: Exception) {
                if (stopping) return  // server socket closed by shutdown(); otherwise keep accepting
            }
        }
    }

    private fun onLinks(newLinks: List<Link>) {
        links = newLinks
        listener.linksChanged(newLinks)
        val usable = newLinks.filter { it.usable }.map { it.index }.toSet()
        val sessionCopy: List<Session>
        synchronized(lock) {
            sessionCopy = sessions.values.toList()
        }
        for (s in sessionCopy) {
            if (s.peer.ifname in newLinks.filter { it.usable }.map { it.name }.toSet()) continue
            if (s.peer.address != null && s.peer.address.scopeId !in usable) {
                end(s, "The cable was disconnected", false)
            }
        }
    }

    private fun newSession(peer: Peer, state: SessionState, code: String): Session {
        val link = links.find { it.index == peer.address?.scopeId }
        val info = SessionInfo(peer.id, peer.title, peer.host, state, code = code, linkName = link?.name ?: "")
        val session = Session(peer)
        session.info = info
        synchronized(lock) {
            sessions[peer.id] = session
        }
        publish(session)
        return session
    }

    private fun publish(session: Session) {
        listener.sessionChanged(session.info)
    }

    private fun initiate(peer: Peer) {
        val nonce = randomHex(32)
        val session = newSession(peer, SessionState.WAITING, "")
        try {
            val keyPair = Keys.generate()
            session.keyPair = keyPair
            val ourPubkeyLine = Keys.publicKeyLine(keyPair.public, "$user@$host")
            session.info = session.info.copy(code = Protocol.verificationCode(ourPubkeyLine, nonce))
            publish(session)

            val socket = Socket()
            try {
                socket.connect(InetSocketAddress(peer.address, peer.controlPort), 5000)
            } catch (e: java.net.ConnectException) {
                socket.close()
                throw e
            }
            val channel = Channel(socket)
            session.channel = channel
            if (session.ended) {
                channel.close()
                return
            }

            val request = JSONObject()
            request.put("t", "request")
            request.put("v", Protocol.VERSION)
            request.put("id", id)
            request.put("host", host)
            request.put("user", user)
            request.put("pubkey", ourPubkeyLine)
            request.put("hostkey", Keys.publicKeyLine(hostKey!!.public, "directshare-host@$host"))
            request.put("nonce", nonce)
            request.put("modes", listOf("ssh"))
            channel.send(request)

            val reply = channel.recv(Protocol.REQUEST_TIMEOUT_MS + 10000)
            if (reply == null || reply.optString("t") == "decline") {
                val reason = if (reply == null) "did not answer" else "declined"
                end(session, "${peer.title} $reason", false)
                return
            }
            if (reply.optString("t") != "accept") {
                throw java.io.IOException("Unexpected answer from the other computer")
            }
            val mode = reply.optString("mode", "ssh")
            if (mode != "ssh") {
                throw java.io.IOException("The other computer asked for an unsupported connection mode")
            }

            setSessionState(session, SessionState.CONNECTING, "Starting file server…")
            val served = startServer(session, "ssh", reply.optString("pubkey", ""))
            if (session.ended) {
                session.server?.stop()
                return
            }

            val ready = JSONObject()
            ready.put("t", "ready")
            ready.put("ssh_port", served["ssh_port"])
            channel.send(ready)

            mountPeer(session, reply.optString("user", ""), reply.optString("hostkey", ""), served["ssh_port"] as Int)
            serve(session)
        } catch (e: SocketTimeoutException) {
            end(session, "${peer.title} did not answer", true)
        } catch (e: Exception) {
            end(session, describe(e), true)
        }
    }

    private fun respond(socket: Socket, link: Link) {
        val channel = Channel(socket)
        val msg: JSONObject
        val peer: Peer
        val request: IncomingRequest
        try {
            msg = channel.recv(10000) ?: run { channel.close(); return }
            if (msg.optString("t") != "request") {
                channel.close()
                return
            }
            val peerId = msg.optString("id", "")
            val known = discovery?.peer(peerId)
            peer = Peer(
                peerId,
                msg.optString("host", "").take(64),
                msg.optString("user", "").take(64),
                socket.inetAddress as java.net.Inet6Address,
                link.name,
                known?.controlPort ?: 0,
            )
            synchronized(lock) {
                if (sessions.containsKey(peerId)) {
                    channel.send(JSONObject().put("t", "decline").put("reason", "busy"))
                    channel.close()
                    return
                }
            }

            request = IncomingRequest(
                randomHex(8),
                peer.id,
                peer.host,
                peer.user,
                link.name,
                Protocol.verificationCode(msg.optString("pubkey", ""), msg.optString("nonce", "")),
            )
            if (!askUser(request, channel)) {
                try {
                    channel.send(JSONObject().put("t", "decline"))
                } catch (e: Exception) {
                }
                channel.close()
                return
            }
        } catch (e: Exception) {
            channel.close()
            return
        }

        val session = newSession(peer, SessionState.CONNECTING, request.code)
        session.channel = channel
        try {
            setSessionState(session, SessionState.CONNECTING, "Starting file server…")
            val served = startServer(session, "ssh", msg.optString("pubkey", ""))
            if (session.ended) {
                session.server?.stop()
                return
            }

            val keyPair = Keys.generate()
            session.keyPair = keyPair
            val accept = JSONObject()
            accept.put("t", "accept")
            accept.put("user", user)
            accept.put("pubkey", Keys.publicKeyLine(keyPair.public, "$user@$host"))
            accept.put("hostkey", Keys.publicKeyLine(hostKey!!.public, "directshare-host@$host"))
            accept.put("mode", "ssh")
            accept.put("ssh_port", served["ssh_port"])
            channel.send(accept)

            val ready = channel.recv(30000)
            if (ready == null || ready.optString("t") != "ready") {
                throw java.io.IOException("${peer.title} cancelled")
            }

            mountPeer(session, peer.user, msg.optString("hostkey", ""), ready.optInt("ssh_port", 0))
            serve(session)
        } catch (e: SocketTimeoutException) {
            end(session, "${peer.title} stopped responding", true)
        } catch (e: Exception) {
            end(session, describe(e), true)
        }
    }

    private fun askUser(request: IncomingRequest, channel: Channel): Boolean {
        val latch = CountDownLatch(1)
        val answer = mutableListOf<Boolean>()
        synchronized(lock) {
            pending[request.id] = PendingRequest(request, latch, answer)
        }
        listener.incomingRequest(request)
        try {
            var waited = 0L
            while (!latch.await(500, TimeUnit.MILLISECONDS)) {
                waited += 500
                if (channel.peerClosed() || waited > Protocol.REQUEST_TIMEOUT_MS) {
                    listener.requestCancelled(request.id)
                    return false
                }
            }
            return answer.isNotEmpty() && answer[0]
        } finally {
            synchronized(lock) {
                pending.remove(request.id)
            }
        }
    }

    private fun startServer(session: Session, mode: String, peerPubkey: String): Map<String, Any> {
        val peer = session.peer
        // Our own address on the cable the peer is on (never the peer's address).
        val address = links.find { it.name == peer.ifname && it.usable }?.address
            ?: throw java.io.IOException("The cable is not connected")
        val server = FileServer(storageRoot, hostKey!!)
        session.server = server
        val port = server.start(address, Keys.parsePublicKey(peerPubkey))
        return mapOf("ssh_port" to port)
    }

    private fun mountPeer(session: Session, peerUser: String, hostkeyLine: String, sshPort: Int) {
        setSessionState(session, SessionState.CONNECTING, "Mounting the other computer…")
        val client = PeerClient.connect(
            peerUser,
            session.peer.address,
            sshPort,
            Keys.parsePublicKey(hostkeyLine),
            session.keyPair!!,
        )
        session.client = client
        if (session.ended) {
            client.close()
            return
        }
        setSessionState(session, SessionState.CONNECTED, "")
        session.channel?.send(JSONObject().put("t", "mounted"))
    }

    private fun serve(session: Session) {
        val channel = session.channel ?: return
        while (!session.ended) {
            try {
                val msg = channel.recv(0)
                if (session.ended) return
                if (msg == null) {
                    end(session, "Connection to ${session.peer.title} lost", false)
                    return
                }
                when (msg.optString("t")) {
                    "bye" -> {
                        end(session, "${session.peer.title} stopped sharing", false)
                        return
                    }
                    "mounted" -> {
                        session.info = session.info.copy(peerMounted = true)
                        publish(session)
                    }
                }
            } catch (e: Exception) {
                if (session.ended) return
                end(session, "Connection to ${session.peer.title} lost", false)
                return
            }
        }
    }

    private fun setSessionState(session: Session, state: SessionState, message: String) {
        session.info = session.info.copy(state = state, message = message)
        publish(session)
    }

    private fun end(session: Session, message: String, notifyPeer: Boolean) {
        synchronized(session.lock) {
            if (session.ended) return
            session.ended = true
        }
        val channel = session.channel
        if (channel != null) {
            if (notifyPeer) {
                try {
                    channel.send(JSONObject().put("t", "bye"))
                } catch (e: Exception) {
                }
            }
            channel.close()
        }
        session.client?.close()
        session.server?.stop()
        synchronized(lock) {
            if (sessions[session.peer.id] === session) {
                sessions.remove(session.peer.id)
            }
        }
        session.info = session.info.copy(state = SessionState.ENDED, message = message)
        publish(session)
    }

    private fun describe(exc: Exception): String {
        if (exc is java.net.ConnectException) {
            return "The other computer refused the connection"
        }
        return "Sharing failed: ${exc.message}"
    }

    private fun randomHex(len: Int): String {
        val bytes = ByteArray(len / 2)
        java.security.SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
