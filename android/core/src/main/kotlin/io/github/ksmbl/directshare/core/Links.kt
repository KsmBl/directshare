package io.github.ksmbl.directshare.core

import java.net.Inet6Address
import java.net.NetworkInterface

/** kind: "usb" (USB tethering) or "ethernet" (USB Ethernet adapter). address is null until usable. */
data class Link(val name: String, val index: Int, val kind: String, val address: Inet6Address?) {
    val usable: Boolean get() = address != null
    val label: String get() = if (kind == "usb") "USB" else "Ethernet"
}

object Links {
    /** Returns the kind for an interface name, or null if the interface is not a cable. */
    fun kindOf(name: String): String? {
        val override = System.getProperty("directshare.ifaces") ?: System.getenv("DIRECTSHARE_IFACES")
        if (override != null && override.isNotBlank()) {
            val map = override.split(",").map { it.trim() }.filter { it.isNotEmpty() }.associate { item ->
                val parts = item.split(":", limit = 2)
                val ifaceName = parts[0].trim()
                val kind = if (parts.size > 1) parts[1].trim() else "ethernet"
                ifaceName to kind
            }
            return map[name]
        }
        return when {
            name.startsWith("rndis") || name.startsWith("ncm") || name.startsWith("usb") -> "usb"
            name.startsWith("eth") -> "ethernet"
            else -> null
        }
    }

    /** All cable interfaces that exist right now and are up, sorted by name. */
    fun list(): List<Link> {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            val links = mutableListOf<Link>()
            for (iface in interfaces) {
                try {
                    val kind = kindOf(iface.name)
                    if (kind == null) continue
                    if (iface.isLoopback) continue
                    if (!iface.isUp) continue
                    val address = iface.inetAddresses.toList()
                        .filterIsInstance<Inet6Address>()
                        .firstOrNull { it.isLinkLocalAddress }
                        ?.let { Inet6Address.getByAddress(null, it.address, iface) }
                    links.add(Link(iface.name, iface.index, kind, address))
                } catch (_: Exception) {
                    continue
                }
            }
            links.sortedBy { it.name }
        } catch (_: Exception) {
            emptyList()
        }
    }
}
