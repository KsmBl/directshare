package io.github.ksmbl.directshare

import android.content.pm.ServiceInfo
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.github.ksmbl.directshare.core.Engine
import io.github.ksmbl.directshare.core.EngineListener
import io.github.ksmbl.directshare.core.IncomingRequest
import io.github.ksmbl.directshare.core.Keys
import io.github.ksmbl.directshare.core.Peer
import io.github.ksmbl.directshare.core.SessionInfo
import io.github.ksmbl.directshare.core.SessionState
import java.nio.file.Path
import kotlin.concurrent.thread
import java.util.concurrent.ConcurrentHashMap

class ShareService : Service() {

    companion object {
        const val ACTION_STOP = "io.github.ksmbl.directshare.STOP"
        const val ACTION_ACCEPT = "io.github.ksmbl.directshare.ACCEPT"
        const val ACTION_DECLINE = "io.github.ksmbl.directshare.DECLINE"
        const val EXTRA_REQUEST_ID = "request_id"

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, ShareService::class.java))
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, ShareService::class.java).setAction(ACTION_STOP)
            )
        }

        fun answer(requestId: String, accept: Boolean) {
            AppState.engine?.answerRequest(requestId, accept)
            AppState.requests.value = AppState.requests.value.filter { it.id != requestId }
        }
    }

    private var engine: Engine? = null
    private val requestNotifications = ConcurrentHashMap<String, Int>()

    override fun onCreate() {
        super.onCreate()

        val nm = NotificationManagerCompat.from(this)
        nm.createNotificationChannel(
            NotificationChannelCompat.Builder("service", NotificationManagerCompat.IMPORTANCE_LOW)
                .setName("Sharing status").build()
        )
        nm.createNotificationChannel(
            NotificationChannelCompat.Builder("requests", NotificationManagerCompat.IMPORTANCE_HIGH)
                .setName("Share requests").build()
        )

        ServiceCompat.startForeground(
            this, 1, statusNotification("Starting…"),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
        )

        thread {
            try {
                Keys.init(java.io.File(filesDir, "ssh-home"))
                val deviceName = Settings.Global.getString(contentResolver, Settings.Global.DEVICE_NAME)
                    ?.takeUnless { it.isBlank() } ?: Build.MODEL
                val root: Path = android.os.Environment.getExternalStorageDirectory().toPath()
                engine = Engine(deviceName, "android", root, filesDir, listener)
                engine?.start()
                AppState.engine = engine
                AppState.deviceName.value = deviceName
                AppState.running.value = true
                updateStatusNotification()
            } catch (e: Exception) {
                AppState.notices.tryEmit("Could not start: ${e.message}")
                stopSelf()
            }
        }
    }

    private val listener = object : EngineListener {
        override fun linksChanged(links: List<io.github.ksmbl.directshare.core.Link>) {
            AppState.links.value = links
        }

        override fun peersChanged(peers: List<Peer>) {
            AppState.peers.value = peers
            val peerIds = peers.map { it.id }.toSet()
            AppState.sessions.value = AppState.sessions.value.filter {
                it.value.state != SessionState.ENDED || it.key in peerIds
            }
        }

        override fun sessionChanged(session: SessionInfo) {
            AppState.sessions.value = AppState.sessions.value + (session.peerId to session)
            updateStatusNotification()
            contentResolver.notifyChange(
                android.provider.DocumentsContract.buildRootsUri(AppState.DOCUMENTS_AUTHORITY), null
            )
            if (session.state == SessionState.ENDED && session.message.isNotEmpty()) {
                AppState.notices.tryEmit(session.message)
            }
        }

        override fun incomingRequest(request: IncomingRequest) {
            AppState.requests.value = AppState.requests.value + request
            postRequestNotification(request)
        }

        override fun requestCancelled(requestId: String) {
            AppState.requests.value = AppState.requests.value.filter { it.id != requestId }
            val id = requestNotifications.remove(requestId)
            if (id != null) {
                NotificationManagerCompat.from(this@ShareService).cancel(id)
            }
            AppState.notices.tryEmit("The other computer withdrew its request")
        }

        override fun notice(text: String) {
            AppState.notices.tryEmit(text)
        }
    }

    private fun postRequestNotification(request: IncomingRequest) {
        if (!canNotify()) return
        val notifId = (1000 + request.id.hashCode()) and 0x7fff
        requestNotifications[request.id] = notifId

        val openAppIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val declineIntent = PendingIntent.getService(
            this, request.id.hashCode() * 2,
            Intent(this, ShareService::class.java).setAction(ACTION_DECLINE)
                .putExtra(EXTRA_REQUEST_ID, request.id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val acceptIntent = PendingIntent.getService(
            this, request.id.hashCode() * 2 + 1,
            Intent(this, ShareService::class.java).setAction(ACTION_ACCEPT)
                .putExtra(EXTRA_REQUEST_ID, request.id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification = NotificationCompat.Builder(this, "requests")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("${request.peerHost} wants to share files")
            .setContentText("Code ${request.code} · tap to review")
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent)
            .addAction(0, "Decline", declineIntent)
            .addAction(0, "Accept", acceptIntent)
            .build()

        NotificationManagerCompat.from(this).notify(notifId, notification)
    }

    private fun updateStatusNotification() {
        val text = when {
            AppState.sessions.value.values.any { it.state == SessionState.CONNECTED } -> {
                val hosts = AppState.sessions.value.values
                    .filter { it.state == SessionState.CONNECTED }
                    .map { it.peerHost }
                "Sharing with ${hosts.joinToString(", ")}"
            }
            AppState.running.value -> "Waiting for a computer on the cable"
            else -> "Starting…"
        }
        if (canNotify()) NotificationManagerCompat.from(this).notify(1, statusNotification(text))
    }

    private fun statusNotification(text: String): android.app.Notification {
        val openAppIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this, 0,
            Intent(this, ShareService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, "service")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("DirectShare")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openAppIntent)
            .addAction(0, "Stop", stopIntent)
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopSelf()  // onDestroy shuts the engine down off the main thread
            ACTION_ACCEPT, ACTION_DECLINE -> {
                val id = intent.getStringExtra(EXTRA_REQUEST_ID)
                if (id != null) {
                    val accept = intent.action == ACTION_ACCEPT
                    answer(id, accept)
                    val notifId = requestNotifications.remove(id)
                    if (notifId != null) {
                        NotificationManagerCompat.from(this).cancel(notifId)
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        thread {
            engine?.shutdown()
        }
        AppState.engine = null
        AppState.running.value = false
        AppState.links.value = emptyList()
        AppState.peers.value = emptyList()
        AppState.sessions.value = emptyMap()
        AppState.requests.value = emptyList()
        for (id in requestNotifications.values) {
            NotificationManagerCompat.from(this).cancel(id)
        }
        requestNotifications.clear()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @SuppressLint("MissingPermission")
    private fun canNotify(): Boolean {
        return Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
    }
}
