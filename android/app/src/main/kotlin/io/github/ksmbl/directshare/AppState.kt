package io.github.ksmbl.directshare

import io.github.ksmbl.directshare.core.Engine
import io.github.ksmbl.directshare.core.IncomingRequest
import io.github.ksmbl.directshare.core.Link
import io.github.ksmbl.directshare.core.Peer
import io.github.ksmbl.directshare.core.SessionInfo
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow

/** Shared between ShareService (writes), MainActivity and PeerDocumentsProvider (read). */
object AppState {
    @Volatile var engine: Engine? = null
    val running = MutableStateFlow(false)
    val deviceName = MutableStateFlow("")
    val links = MutableStateFlow<List<Link>>(emptyList())
    val peers = MutableStateFlow<List<Peer>>(emptyList())
    /** Latest SessionInfo per peer id (ENDED sessions stay until the peer leaves or a new session starts). */
    val sessions = MutableStateFlow<Map<String, SessionInfo>>(emptyMap())
    /** Requests waiting for the user's answer, oldest first. */
    val requests = MutableStateFlow<List<IncomingRequest>>(emptyList())
    val notices = MutableSharedFlow<String>(extraBufferCapacity = 8)

    /** Test hook: file systems the document provider uses when the engine has none for a peer. */
    val testFs = java.util.concurrent.ConcurrentHashMap<String, io.github.ksmbl.directshare.core.RemoteFs>()

    fun remoteFs(peerId: String) = engine?.remoteFs(peerId) ?: testFs[peerId]

    const val DOCUMENTS_AUTHORITY = "io.github.ksmbl.directshare.documents"
}
