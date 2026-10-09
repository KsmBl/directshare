package io.github.ksmbl.directshare.core

import java.net.DatagramPacket
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.StandardSocketOptions
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject

/**
 * Finds other DirectShare instances on the cable via IPv6 link-local multicast beacons.
 *
 * Link-local addresses exist as soon as the cable is plugged in, without DHCP or any
 * manual configuration, which is what makes the plug-and-click workflow possible.
 */
data class Peer(
    val id: String,
    val host: String,
    val user: String,
    val address: Inet6Address,
    val ifname: String,
    val controlPort: Int,
) {
    val title: String get() = "$user@$host"
}

class Discovery(
    private val id: String,
    private val host: String,
    private val user: String,
    private val controlPort: Int,
    private val onLinks: (List<Link>) -> Unit,
    private val onPeers: (List<Peer>) -> Unit,
) {
    @Volatile private var links: List<Link> = emptyList()
    private val joined = mutableSetOf<String>()
    private val peersMap = ConcurrentHashMap<String, Pair<Peer, Long>>()
    private val lock = Any()
    @Volatile private var stopped = false
    @Volatile private var nextBeacon = 0L
    private var socket: MulticastSocket? = null
    private var thread: Thread? = null

    fun start() {
        val sock = MulticastSocket(null)
        sock.reuseAddress = true
        sock.bind(InetSocketAddress(Protocol.DISCOVERY_PORT))
        sock.setOption(StandardSocketOptions.IP_MULTICAST_LOOP, false)
        sock.timeToLive = 1
        sock.soTimeout = 500
        socket = sock
        nextBeacon = 0L
        thread = Thread { run() }.apply {
            name = "discovery"
            isDaemon = true
            start()
        }
    }

    fun stop() {
        stopped = true
        socket?.close()
        thread?.join(3000)
    }

    fun links(): List<Link> = links

    fun peers(): List<Peer> {
        synchronized(lock) {
            return peersMap.values.map { it.first }
        }
    }

    fun peer(id: String): Peer? {
        synchronized(lock) {
            return peersMap[id]?.first
        }
    }

    /** Send beacons and re-scan links on the next loop iteration. */
    fun refreshNow() {
        nextBeacon = 0L
    }

    private fun run() {
        while (!stopped) {
            try {
                val now = System.currentTimeMillis()
                if (now >= nextBeacon) {
                    nextBeacon = now + Protocol.BEACON_INTERVAL_MS
                    updateLinks()
                    sendBeacons()
                    expirePeers(now)
                }
                try {
                    receive()
                } catch (e: SocketTimeoutException) {
                    continue
                }
            } catch (e: Exception) {
                // Ignore exceptions in loop iteration
            }
        }
    }

    private fun updateLinks() {
        val currentLinks = Links.list()
        val group = InetAddress.getByName(Protocol.DISCOVERY_GROUP)
        for (link in currentLinks) {
            if (link.usable && !joined.contains(link.name)) {
                try {
                    val ni = NetworkInterface.getByName(link.name)
                    if (ni != null) {
                        socket?.joinGroup(InetSocketAddress(group, 0), ni)
                        joined.add(link.name)
                    }
                } catch (e: Exception) {
                    // Retry next tick
                }
            }
        }
        val currentUsableNames = currentLinks.filter { it.usable }.map { it.name }.toSet()
        joined.retainAll(currentUsableNames)
        if (currentLinks != links) {
            links = currentLinks
            onLinks(currentLinks)
        }
    }

    private fun sendBeacons() {
        val payload = JSONObject().apply {
            put("app", Protocol.APP_ID)
            put("v", Protocol.VERSION)
            put("id", id)
            put("host", host)
            put("user", user)
            put("control_port", controlPort)
        }.toString().toByteArray()

        for (link in links) {
            if (!link.usable) continue
            try {
                val ni = NetworkInterface.getByName(link.name)
                if (ni == null) continue
                val groupAddr = Inet6Address.getByAddress(null, InetAddress.getByName(Protocol.DISCOVERY_GROUP).address, ni)
                val dest = InetSocketAddress(groupAddr, Protocol.DISCOVERY_PORT)
                socket?.send(DatagramPacket(payload, payload.size, dest))
            } catch (e: Exception) {
                // Ignore send errors per link
            }
        }
    }

    private fun receive() {
        val sock = socket ?: return
        try {
            val data = ByteArray(4096)
            val packet = DatagramPacket(data, data.size)
            sock.receive(packet)
            val sender = packet.address
            if (sender !is Inet6Address || !sender.isLinkLocalAddress) return

            val json = JSONObject(String(data, 0, packet.length))
            if (json.optString("app") != Protocol.APP_ID) return
            if (json.optString("id") == id) return

            val peerId = json.optString("id")
            if (peerId.isEmpty() || !json.has("control_port")) return
            val peerHost = json.optString("host").take(64)
            val peerUser = json.optString("user").take(64)
            val peerControlPort = json.optInt("control_port")

            val scopeId = sender.scopeId
            val scopedName = sender.scopedInterface?.name
            val link = links.find { it.index == scopeId || it.name == scopedName }
            if (link == null) return

            val ni = NetworkInterface.getByName(link.name)
            if (ni == null) return
            val address = Inet6Address.getByAddress(null, sender.address, ni)

            val peer = Peer(peerId, peerHost, peerUser, address, link.name, peerControlPort)

            synchronized(lock) {
                val known = peersMap[peer.id]
                peersMap[peer.id] = Pair(peer, System.currentTimeMillis())
                if (known == null || known.first != peer) {
                    onPeers(peersMap.values.map { it.first })
                }
            }
        } catch (e: Exception) {
            // Ignore invalid packets
        }
    }

    private fun expirePeers(now: Long) {
        synchronized(lock) {
            val stale = peersMap.entries.filter { now - it.value.second > Protocol.PEER_TIMEOUT_MS }.map { it.key }
            if (stale.isNotEmpty()) {
                stale.forEach { peersMap.remove(it) }
                onPeers(peersMap.values.map { it.first })
            }
        }
    }
}
