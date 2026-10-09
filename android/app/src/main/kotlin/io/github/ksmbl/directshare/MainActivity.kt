package io.github.ksmbl.directshare

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cable
import androidx.compose.material.icons.filled.SettingsEthernet
import androidx.compose.material.icons.filled.Usb
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.ksmbl.directshare.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.ui.unit.em

class MainActivity : ComponentActivity() {
    private val storagePermissionGranted = mutableStateOf(false)

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            // Permission granted
        }
    }

    private val storagePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        storagePermissionGranted.value = permissions.values.all { it }
    }

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        ShareService.start(this)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        checkStoragePermission()

        setContent {
            val dynamicColors = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val context = LocalContext.current
                if (isSystemInDarkTheme()) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            } else {
                if (isSystemInDarkTheme()) darkColorScheme(primary = Color(0xFF3B82F6))
                else lightColorScheme(primary = Color(0xFF2563EB))
            }

            MaterialTheme(colorScheme = dynamicColors) {
                MainScreen()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        checkStoragePermission()
    }

    private fun checkStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            storagePermissionGranted.value = Environment.isExternalStorageManager()
        } else {
            val readGranted = checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
            val writeGranted = checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
            storagePermissionGranted.value = readGranted && writeGranted
        }
    }

    @Composable
    private fun MainScreen() {
        val context = LocalContext.current
        val deviceName = AppState.deviceName.collectAsState().value
        val links = AppState.links.collectAsState().value
        val peers = AppState.peers.collectAsState().value
        val sessions = AppState.sessions.collectAsState().value
        val requests = AppState.requests.collectAsState().value
        val notices = AppState.notices

        val snackbarHostState = remember { SnackbarHostState() }

        LaunchedEffect(notices) {
            notices.collect { text ->
                snackbarHostState.showSnackbar(text)
            }
        }

        Scaffold(
            snackbarHost = { SnackbarHost(snackbarHostState) },
            modifier = Modifier.fillMaxSize()
        ) { innerPadding ->
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item {
                    HeaderRow(context, deviceName)
                }

                if (!storagePermissionGranted.value) {
                    item {
                        StoragePermissionCard(context)
                    }
                }

                item {
                    SectionLabel("CABLE")
                }

                items(links) { link ->
                    LinkRow(link)
                }

                if (links.none { it.usable }) {
                    item {
                        TetheringCard(context)
                    }
                }

                item {
                    SectionLabel("COMPUTERS ON THE CABLE")
                }

                if (peers.isEmpty() && sessions.isEmpty()) {
                    if (links.any { it.usable }) {
                        item {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    "Looking for a computer running DirectShare…",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                CircularProgressIndicator(modifier = Modifier.size(24.dp))
                            }
                        }
                    }
                } else {
                    items(peers) { peer ->
                        PeerCard(peer, sessions[peer.id], context)
                    }

                    val goneSessions = sessions.values.filter { session ->
                        peers.none { it.id == session.peerId }
                    }
                    items(goneSessions) { session ->
                        SessionCard(session, context)
                    }
                }
            }
            // Outside the LazyColumn: lazy items are only composed while visible.
            if (requests.isNotEmpty()) {
                IncomingRequestDialog(requests.first(), context)
            }
        }
    }

    @Composable
    private fun HeaderRow(context: android.content.Context, deviceName: String) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .background(MaterialTheme.colorScheme.primary, shape = androidx.compose.foundation.shape.CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Filled.Cable,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(24.dp)
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text("DirectShare", style = MaterialTheme.typography.headlineMedium)
                Text(
                    "This phone: $deviceName",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            TextButton(onClick = {
                ShareService.stop(context)
                (context as? ComponentActivity)?.finish()
            }) {
                Text("Stop")
            }
        }
    }

    @Composable
    private fun SectionLabel(text: String) {
        Text(
            text,
            style = MaterialTheme.typography.labelMedium,
            letterSpacing = 0.1.em,
            color = MaterialTheme.colorScheme.primary
        )
    }

    @Composable
    private fun StoragePermissionCard(context: android.content.Context) {
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    "DirectShare needs access to your files so the computer can see them.",
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(modifier = Modifier.height(8.dp))
                Button(
                    onClick = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            try {
                                val intent = Intent(
                                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                    Uri.parse("package:${context.packageName}")
                                )
                                context.startActivity(intent)
                            } catch (e: Exception) {
                                try {
                                    val intent = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                                    context.startActivity(intent)
                                } catch (e2: Exception) {
                                    Toast.makeText(context, "Cannot open settings", Toast.LENGTH_SHORT).show()
                                }
                            }
                        } else {
                            storagePermissionLauncher.launch(
                                arrayOf(
                                    Manifest.permission.READ_EXTERNAL_STORAGE,
                                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                                )
                            )
                        }
                    }
                ) {
                    Text("Allow access to all files")
                }
            }
        }
    }

    @Composable
    private fun LinkRow(link: Link) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(
                imageVector = if (link.kind == "usb") Icons.Filled.Usb else Icons.Filled.SettingsEthernet,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                "${link.label}  ${link.name}",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f)
            )
            if (link.usable) {
                Text(
                    "● Connected",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color(0xFF16A34A)
                )
            } else {
                Text(
                    "No address yet",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }

    @Composable
    private fun TetheringCard(context: android.content.Context) {
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    "Connect the phone to the computer with a USB cable, then turn on USB tethering.",
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(modifier = Modifier.height(8.dp))
                Button(
                    onClick = {
                        try {
                            val intent = Intent().setComponent(
                                ComponentName("com.android.settings", "com.android.settings.TetherSettings")
                            )
                            context.startActivity(intent)
                        } catch (e: ActivityNotFoundException) {
                            try {
                                val intent = Intent(Settings.ACTION_WIRELESS_SETTINGS)
                                context.startActivity(intent)
                            } catch (e2: Exception) {
                                Toast.makeText(context, "Cannot open settings", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                ) {
                    Text("Open tethering settings")
                }
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    "A USB Ethernet adapter with a network cable works too.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }

    @Composable
    private fun PeerCard(peer: Peer, session: SessionInfo?, context: android.content.Context) {
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .background(MaterialTheme.colorScheme.primary, shape = androidx.compose.foundation.shape.CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            peer.host.take(1).uppercase(),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onPrimary,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(peer.host, style = MaterialTheme.typography.titleMedium)
                        Text(
                            "${peer.user} · via ${peer.ifname}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                if (session == null || session.state == SessionState.ENDED) {
                    if (session != null && session.message.isNotEmpty()) {
                        Text(
                            session.message,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                    }
                    Button(
                        onClick = {
                            Thread {
                                AppState.engine?.requestShare(peer.id)
                            }.start()
                        },
                    ) {
                        Text("Share files")
                    }
                } else {
                    SessionStateContent(session, context)
                }
            }
        }
    }

    @Composable
    private fun SessionCard(session: SessionInfo, context: android.content.Context) {
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .background(MaterialTheme.colorScheme.primary, shape = androidx.compose.foundation.shape.CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            session.peerHost.take(1).uppercase(),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onPrimary,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(session.peerHost, style = MaterialTheme.typography.titleMedium)
                        Text(
                            session.peerTitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                SessionStateContent(session, context)
            }
        }
    }

    @Composable
    private fun SessionStateContent(session: SessionInfo, context: android.content.Context) {
        when (session.state) {
            SessionState.WAITING -> {
                Text(
                    "Waiting for ${session.peerHost} to accept…",
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text("Verification code", style = MaterialTheme.typography.bodyMedium)
                Text(
                    session.code,
                    style = MaterialTheme.typography.bodyLarge,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    "The same code must be shown on the computer.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = {
                        AppState.engine?.cancel(session.peerId)
                    }
                ) {
                    Text("Cancel")
                }
            }
            SessionState.CONNECTING -> {
                Text(
                    session.message.ifEmpty { "Connecting…" },
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(modifier = Modifier.height(8.dp))
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = {
                        AppState.engine?.stopShare(session.peerId)
                    }
                ) {
                    Text("Cancel")
                }
            }
            SessionState.CONNECTED -> {
                Text(
                    "● Sharing",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color(0xFF16A34A)
                )
                Spacer(modifier = Modifier.height(4.dp))
                if (session.peerMounted) {
                    Text(
                        "Your files are visible on ${session.peerHost}.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                } else {
                    Text(
                        "${session.peerHost} is still connecting…",
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
                Text(
                    "Open the Files app to browse ${session.peerHost}.",
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            Thread {
                                AppState.engine?.stopShare(session.peerId)
                            }.start()
                        }
                    ) {
                        Text("Stop sharing")
                    }
                    Button(
                        onClick = {
                            try {
                                val intent = Intent(Intent.ACTION_VIEW)
                                intent.setDataAndType(
                                    DocumentsContract.buildRootUri(
                                        AppState.DOCUMENTS_AUTHORITY,
                                        "${session.peerId}|home"
                                    ),
                                    "vnd.android.document/root"
                                )
                                context.startActivity(intent)
                            } catch (e: Exception) {
                                try {
                                    val intent = Intent(
                                        Intent.ACTION_VIEW,
                                        DocumentsContract.buildRootsUri(AppState.DOCUMENTS_AUTHORITY)
                                    )
                                    context.startActivity(intent)
                                } catch (e2: Exception) {
                                    Toast.makeText(
                                        context,
                                        "Open the Files app and pick ${session.peerHost} in the menu",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            }
                        }
                    ) {
                        Text("Open Files")
                    }
                }
            }
            SessionState.ENDED -> {
                if (session.message.isNotEmpty()) {
                    Text(
                        session.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }

    @Composable
    private fun IncomingRequestDialog(request: IncomingRequest, context: android.content.Context) {
        AlertDialog(
            onDismissRequest = {},
            title = {
                Text("Share files?")
            },
            text = {
                Column {
                    Text(
                        "${request.peerHost} wants to share files with you.\n\n" +
                        "If you accept, ${request.peerHost} can read and change the files on this phone, " +
                        "and you can browse the files of ${request.peerUser} on ${request.peerHost}.\n\n" +
                        "Verification code"
                    )
                    Text(
                        request.code,
                        style = MaterialTheme.typography.headlineMedium,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        "Only accept if the computer shows the same code.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        ShareService.answer(request.id, true)
                    }
                ) {
                    Text("Accept")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        ShareService.answer(request.id, false)
                    }
                ) {
                    Text("Decline")
                }
            }
        )
    }
}
