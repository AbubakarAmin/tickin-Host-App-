package com.tickin.host

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.HorizontalDivider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.Alignment
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.asImageBitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import org.json.JSONObject
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import org.mindrot.jbcrypt.BCrypt
import androidx.lifecycle.lifecycleScope
import com.tickin.core.GateLogic
import com.tickin.core.Scan
import com.tickin.core.Ticket
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.io.BufferedReader
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

private val scanTimeFormatter = DateTimeFormatter.ofPattern("dd MMM, HH:mm:ss")

private fun formatScanTime(value: String): String =
    runCatching {
        Instant.parse(value).atZone(ZoneId.systemDefault()).format(scanTimeFormatter)
    }.getOrElse { value.replace('T', ' ').take(19) }

class MainActivity : ComponentActivity() {
    private val recoveryImportLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            lifecycleScope.launch {
                val message = withContext(Dispatchers.IO) { importRecoveryBundle(uri) }
                getSharedPreferences(HostService.PREFERENCES, MODE_PRIVATE).edit()
                    .putString("error", message)
                    .apply()
            }

        }
    }

    @Composable
    private fun HostNotice(message: String, isError: Boolean) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = if (isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer
        ) {
            Text(
                message,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
            )
        }
    }

    private enum class HostDestination(val label: String, val shortLabel: String) {
        Overview("Overview", "O"),
        Guards("Guards", "G"),
        Tickets("Tickets", "T"),
        Event("Event", "E"),
        More("More", "+")
    }

    @Composable
    private fun HostSection(
        title: String,
        subtitle: String,
        content: @Composable ColumnScope.() -> Unit
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                content()
            }
        }
    }

    @Composable
    private fun HostMetric(label: String, value: String, modifier: Modifier = Modifier) {
        Surface(
            modifier = modifier,
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceVariant
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(value, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }

    @Composable
    private fun HostStatusPill(status: String) {
        val active = status == "Running" || status == "LIVE"
        val container = when {
            active -> Color(0xFFD8F2E8)
            else -> MaterialTheme.colorScheme.surfaceVariant
        }
        val foreground = when {
            active -> Color(0xFF07533F)
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        }
        Surface(shape = RoundedCornerShape(50), color = container) {
            Text(
                status.uppercase(),
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                style = MaterialTheme.typography.labelMedium,
                color = foreground,
                fontWeight = FontWeight.Bold
            )
        }
    }

    @Composable
    private fun HostReadinessRow(label: String, ready: Boolean) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Surface(
                    modifier = Modifier.size(9.dp),
                    shape = CircleShape,
                    color = if (ready) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                ) {}
                Text(label, style = MaterialTheme.typography.bodyMedium)
            }
            Spacer(Modifier.width(8.dp))
            Text(
                if (ready) "Ready" else "Check",
                style = MaterialTheme.typography.labelMedium,
                color = if (ready) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                fontWeight = FontWeight.SemiBold
            )
        }
    }

    @Composable
    private fun AdminSignInScreen(
        email: String,
        onEmailChange: (String) -> Unit,
        password: String,
        onPasswordChange: (String) -> Unit,
        serviceState: String,
        serviceAddresses: String,
        serviceError: String,
        error: String,
        isLoading: Boolean,
        onStartHost: () -> Unit,
        onStopHost: () -> Unit,
        onSignIn: () -> Unit
    ) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(
                modifier = Modifier.fillMaxSize()
                    .imePadding()
                    .verticalScroll(rememberScrollState())
                    .padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically)
            ) {
                HostSection("Host service", "You can control the local host before cloud sign-in") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Service: $serviceState")
                        HostStatusPill(serviceState)
                    }
                    Text("Host address(es): $serviceAddresses")
                    if (serviceError.isNotBlank()) HostNotice(serviceError, isError = true)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            modifier = Modifier.weight(1f),
                            enabled = serviceState == "Stopped" || serviceState == "Failed",
                            onClick = onStartHost
                        ) { Text("Start host") }
                        OutlinedButton(
                            modifier = Modifier.weight(1f),
                            enabled = serviceState != "Stopped",
                            onClick = onStopHost
                        ) { Text("Stop host") }
                    }
                }
                HostSection("Admin sign-in", "Connect this host to the event's Supabase project") {
                    Text(
                        "Sign in with the Supabase Auth admin account registered for this event. " +
                            "After setup, the refresh session is stored encrypted so the host can keep operating offline."
                    )
                    OutlinedTextField(
                        modifier = Modifier.fillMaxWidth(),
                        value = email,
                        onValueChange = onEmailChange,
                        label = { Text("Admin email") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email)
                    )
                    OutlinedTextField(
                        modifier = Modifier.fillMaxWidth(),
                        value = password,
                        onValueChange = onPasswordChange,
                        label = { Text("Password") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
                    )
                    if (error.isNotBlank()) HostNotice(error, isError = true)
                    Button(
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !isLoading && email.isNotBlank() && password.isNotBlank(),
                        onClick = onSignIn
                    ) {
                        Text(if (isLoading) "Signing in and syncing…" else "Sign in and sync")
                    }
                }
            }
        }
    }

    private fun GateTicketEntity.toAdminTicket() = Ticket(
        id = id,
        ticketNo = ticketNo,
        codeVersion = codeVersion,
        status = status,
        classCode = classCode,
        className = className,
        rollNo = rollNo,
        name = name,
        entryCount = entryCount,
        inside = inside,
        firstEntryAt = firstEntryAt?.let(Instant::parse)
    )

    private fun GateScanEntity.toAdminScan() = Scan(
        scanId = scanId,
        ticketRef = ticketRef ?: ticketId.orEmpty(),
        codeVersion = codeVersion ?: 1,
        direction = direction,
        accepted = accepted,
        reason = reason,
        scannedAt = Instant.parse(scannedAt),
        voided = voided,
        source = source,
        isConflict = isConflict
    )

    private fun recomputeTicket(
        ticket: GateTicketEntity,
        settings: GateSettingsEntity?,
        scans: List<GateScanEntity>
    ) = GateLogic.recompute(
        ticket.toAdminTicket(),
        scans.map { it.toAdminScan() },
        settings?.liveFrom?.let(Instant::parse),
        settings?.exitScanning == true,
        settings?.maxEntries ?: 1
    )

    private fun recomputeAllTickets(dao: HostGateDao, settings: GateSettingsEntity) {
        dao.tickets().forEach { ticket ->
            val counters = recomputeTicket(ticket, settings, dao.scansForTicket(ticket.id))
            dao.saveTicket(
                ticket.copy(
                    entryCount = counters.entryCount,
                    inside = counters.inside,
                    firstEntryAt = counters.firstEntryAt?.toString()
                )
            )
        }
    }

    private suspend fun manualAdmit(ticketId: String) = withContext(Dispatchers.IO) {
        val database = HostSyncDatabase.get(applicationContext)
        val dao = database.gateDao()
        val now = Instant.now()
        val scan = GateScanEntity(
            scanId = UUID.randomUUID().toString(),
            ticketId = ticketId,
            ticketRef = ticketId,
            codeVersion = dao.ticket(ticketId)?.codeVersion ?: 1,
            direction = "IN",
            accepted = true,
            reason = "MANUAL_ADMIN",
            source = "ADMIN",
            staffId = null,
            deviceId = "host-admin",
            scannedAt = now.toString(),
            receivedAt = now.toString(),
            updatedAt = now.toString(),
            isConflict = false,
            voided = false,
            synced = false
        )
        database.runInTransaction {
            val stored = dao.ticket(ticketId) ?: throw IllegalStateException("Ticket no longer exists.")
            val settings = dao.settings()
            val decision = GateLogic.decide(
                stored.toAdminTicket(),
                stored.codeVersion,
                "IN",
                settings?.maxEntries ?: 1,
                settings?.exitScanning == true
            )
            if (!decision.accepted) throw IllegalStateException("Manual admission rejected: ${decision.reason}")
            dao.saveScan(scan)
            val counters = recomputeTicket(stored, settings, dao.scansForTicket(ticketId))
            dao.saveTicket(
                stored.copy(
                    entryCount = counters.entryCount,
                    inside = counters.inside,
                    firstEntryAt = counters.firstEntryAt?.toString()
                )
            )
        }
    }

    private suspend fun undoLatestEntry(ticketId: String) = withContext(Dispatchers.IO) {
        val database = HostSyncDatabase.get(applicationContext)
        val dao = database.gateDao()
        val now = Instant.now().toString()
        database.runInTransaction {
            val latest = dao.scansByTicket(ticketId, ticketId)
                .firstOrNull { it.accepted && !it.voided }
                ?: throw IllegalStateException("There is no entry to undo.")
            dao.saveScan(latest.copy(voided = true, synced = false, updatedAt = now))
            dao.ticket(ticketId)?.let { stored ->
                val counters = recomputeTicket(stored, dao.settings(), dao.scansForTicket(ticketId))
                dao.saveTicket(
                    stored.copy(
                        entryCount = counters.entryCount,
                        inside = counters.inside,
                        firstEntryAt = counters.firstEntryAt?.toString()
                    )
                )
            }
        }
    }

    private fun importRecoveryBundle(uri: Uri): String {
            return try {
                val text = contentResolver.openInputStream(uri)?.bufferedReader(StandardCharsets.UTF_8)?.use { reader -> reader.readText() }
                    ?: throw IllegalStateException("Could not open the recovery file.")
                val bundle = JSONObject(text)
                if (bundle.optString("format") != "ADB1") throw IllegalStateException("This is not an ADB1 recovery bundle.")
                val payload = bundle.getString("payload")
                val signature = base64UrlDecode(bundle.getString("sig"))
                val database = HostSyncDatabase.get(applicationContext)
                val dao = database.gateDao()
                val settings = dao.settings()
                    ?: throw IllegalStateException("Sync settings and the ticket public key before importing.")
                val publicKeyBytes = base64UrlDecode(settings.ticketPublicKey
                    ?: throw IllegalStateException("This host has no ticket public key."))
                val verifier = Ed25519Signer()
                verifier.init(false, Ed25519PublicKeyParameters(publicKeyBytes, 0))
                verifier.update(payload.toByteArray(Charsets.US_ASCII), 0, payload.toByteArray(Charsets.US_ASCII).size)
                if (!verifier.verifySignature(signature)) throw IllegalStateException("Bundle signature verification failed.")

                val payloadJson = JSONObject(String(base64UrlDecode(payload), StandardCharsets.UTF_8))
                val eventCode = payloadJson.optString("event_code")
                val revision = payloadJson.optLong("roster_rev", -1)
                val hash = payloadJson.optString("roster_hash")
                val ticketsJson = payloadJson.optJSONArray("tickets")
                    ?: throw IllegalStateException("Recovery bundle has no ticket roster.")
                if (eventCode.isBlank() || eventCode != settings.eventCode) throw IllegalStateException("Bundle event code does not match this host.")
                if (revision < settings.rosterRevision) throw IllegalStateException("Bundle is older than the host roster.")
                val incoming = (0 until ticketsJson.length()).map { index ->
                    val item = ticketsJson.getJSONObject(index)
                    Ticket(
                        id = item.getString("id"),
                        ticketNo = item.getInt("ticket_no"),
                        codeVersion = item.getInt("code_version"),
                        status = item.getString("status"),
                        classCode = item.getString("class_code"),
                        className = item.getString("class_name"),
                        rollNo = item.getString("roll_no"),
                        name = item.getString("name"),
                        entryCount = item.optInt("entry_count", 0),
                        inside = item.optBoolean("is_inside", false),
                        firstEntryAt = item.optString("first_entry_at").takeIf { it.isNotBlank() && it != "null" }?.let(Instant::parse)
                    )
                }
                if (!GateLogic.rosterHash(incoming).equals(hash, ignoreCase = true)) {
                    throw IllegalStateException("Bundle roster hash verification failed.")
                }
                database.runInTransaction {
                    val existingStatuses = dao.tickets().associate { ticket ->
                        ticket.id to (ticket.status to ticket.statusChangedAt)
                    }
                    dao.clearTickets()
                    incoming.forEach { ticket ->
                        val statusChangedAt = ticketsJson.getJSONObject(incoming.indexOf(ticket))
                            .optString("status_changed_at", Instant.EPOCH.toString())
                        val cloudAt = runCatching { Instant.parse(statusChangedAt) }.getOrElse { Instant.EPOCH }
                        val existing = existingStatuses[ticket.id]
                        val localAt = existing?.second?.let { runCatching { Instant.parse(it) }.getOrElse { Instant.EPOCH } }
                            ?: Instant.EPOCH
                        val statusWins = when {
                            existing == null -> false
                            localAt.isAfter(cloudAt) -> true
                            localAt == cloudAt -> existing.first == "revoked"
                            else -> false
                        }
                        val chosenStatus = if (statusWins) existing?.first ?: ticket.status else ticket.status
                        val chosenStatusChangedAt = if (statusWins) existing?.second ?: statusChangedAt else statusChangedAt
                        dao.saveTicket(ticket.toRecoveryEntity(chosenStatusChangedAt).copy(status = chosenStatus))
                    }
                    dao.tickets().forEach { stored ->
                        val counters = GateLogic.recompute(
                            Ticket(
                                id = stored.id, ticketNo = stored.ticketNo,
                                codeVersion = stored.codeVersion, status = stored.status,
                                classCode = stored.classCode, className = stored.className,
                                rollNo = stored.rollNo, name = stored.name,
                                entryCount = stored.entryCount, inside = stored.inside,
                                firstEntryAt = stored.firstEntryAt?.let(Instant::parse)
                            ),
                            dao.scansForTicket(stored.id).map { scan ->
                                Scan(
                                    scanId = scan.scanId,
                                    ticketRef = scan.ticketRef ?: scan.ticketId.orEmpty(),
                                    codeVersion = scan.codeVersion ?: 1,
                                    direction = scan.direction,
                                    accepted = scan.accepted,
                                    reason = scan.reason,
                                    scannedAt = Instant.parse(scan.scannedAt),
                                    voided = scan.voided,
                                    source = scan.source,
                                    isConflict = scan.isConflict
                                )
                            },
                            settings.liveFrom?.let(Instant::parse),
                            settings.exitScanning,
                            settings.maxEntries
                        )
                        dao.saveTicket(stored.copy(
                            entryCount = counters.entryCount,
                            inside = counters.inside,
                            firstEntryAt = counters.firstEntryAt?.toString()
                        ))
                    }
                    dao.saveSettings(settings.copy(rosterRevision = revision, rosterHash = hash, updatedAt = Instant.now().toString()))
                }
                "Recovery bundle accepted: revision r$revision, ${incoming.size} tickets."
            } catch (error: Exception) {
                "Recovery import rejected: ${error.message ?: error.javaClass.simpleName}"
            }
        }

    private fun Ticket.toRecoveryEntity(statusChangedAt: String) = GateTicketEntity(
            id = id,
            ticketNo = ticketNo,
            codeVersion = codeVersion,
            status = status,
            statusChangedAt = statusChangedAt,
            classCode = classCode,
            className = className,
            rollNo = rollNo,
            name = name,
            entryCount = entryCount,
            inside = inside,
            firstEntryAt = firstEntryAt?.toString()
        )

    private fun base64UrlDecode(value: String): ByteArray =
            Base64.getUrlDecoder().decode(value + "=".repeat((4 - value.length % 4) % 4))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        setContent {
            val context = LocalContext.current
            val coroutineScope = androidx.compose.runtime.rememberCoroutineScope()
            var state by remember { mutableStateOf("Stopped") }
            var addresses by remember { mutableStateOf("Start the host service and enable the hotspot.") }
            var error by remember { mutableStateOf("") }
            var syncError by remember { mutableStateOf("") }
            var email by remember { mutableStateOf("") }
            var password by remember { mutableStateOf("") }
            var syncing by remember { mutableStateOf(false) }
            var hasSession by remember { mutableStateOf(SupabaseSync.hasSavedSession(context)) }
            var lastSync by remember { mutableStateOf<HostSyncResult?>(null) }
            var guardName by remember { mutableStateOf("") }
            var guardGate by remember { mutableStateOf("") }
            var guardUsername by remember { mutableStateOf("") }
            var guardPassword by remember { mutableStateOf("") }
            var guardError by remember { mutableStateOf("") }
            var staffMembers by remember { mutableStateOf(emptyList<GateStaffEntity>()) }
            var resetPasswordFor by remember { mutableStateOf<GateStaffEntity?>(null) }
            var resetPassword by remember { mutableStateOf("") }
            var ticketSearch by remember { mutableStateOf("") }
            var ticketPage by remember { mutableStateOf(0) }
            var allTickets by remember { mutableStateOf(emptyList<GateTicketEntity>()) }
            var tickets by remember { mutableStateOf(emptyList<GateTicketEntity>()) }
            var scanHistory by remember { mutableStateOf(emptyList<GateScanEntity>()) }
            var historyTicket by remember { mutableStateOf<GateTicketEntity?>(null) }
            var alerts by remember { mutableStateOf(emptyList<GateAlertEntity>()) }
            var settings by remember { mutableStateOf<GateSettingsEntity?>(null) }
            var tabDataLoading by remember { mutableStateOf(false) }
            var tabDataError by remember { mutableStateOf("") }
            var maxEntries by remember { mutableStateOf("1") }
            var allowOffline by remember { mutableStateOf(false) }
            var exitScanning by remember { mutableStateOf(false) }
            var overrideCode by remember { mutableStateOf("") }
            var goLiveConfirmation by remember { mutableStateOf("") }
            var hostId by remember { mutableStateOf("loading") }
            var selectedDestination by remember { mutableStateOf(HostDestination.Overview) }
            var serviceStartRequestedAt by remember { mutableStateOf(0L) }
            fun filterTickets(all: List<GateTicketEntity>): List<GateTicketEntity> {
                val query = ticketSearch.trim().lowercase()
                if (query.isEmpty()) return all
                return all.filter {
                    it.name.lowercase().contains(query) ||
                        it.rollNo.lowercase().contains(query) ||
                        it.ticketNo.toString().contains(query)
                }
            }
            fun startHostService() {
                serviceStartRequestedAt = System.currentTimeMillis()
                getSharedPreferences(HostService.PREFERENCES, MODE_PRIVATE).edit()
                    .putString("state", "Starting")
                    .putString("addresses", "Starting host service…")
                    .putString("error", "")
                    .apply()
                state = "Starting"
                addresses = "Starting host service…"
                error = ""
                val intent = Intent(this@MainActivity, HostService::class.java)
                    .setAction(HostService.ACTION_START)
                try {
                    ContextCompat.startForegroundService(this@MainActivity, intent)
                } catch (failure: Exception) {
                    val message = "Could not start host service: " +
                        (failure.message ?: failure.javaClass.simpleName)
                    getSharedPreferences(HostService.PREFERENCES, MODE_PRIVATE).edit()
                        .putString("state", "Failed")
                        .putString("addresses", "Host service did not start.")
                        .putString("error", message)
                        .apply()
                    state = "Failed"
                    addresses = "Host service did not start."
                    error = message
                    serviceStartRequestedAt = 0L
                }
            }
            fun stopHostService() {
                serviceStartRequestedAt = 0L
                val prefs = getSharedPreferences(HostService.PREFERENCES, MODE_PRIVATE)
                try {
                    startService(
                        Intent(this@MainActivity, HostService::class.java)
                            .setAction(HostService.ACTION_STOP)
                    )
                } catch (_: Exception) {
                }
                stopService(Intent(this@MainActivity, HostService::class.java))
                prefs.edit()
                    .putString("state", "Stopped")
                    .putString("addresses", "Host service stopped. Start it when ready.")
                    .putString("error", "")
                    .apply()
                state = "Stopped"
                addresses = "Host service stopped. Start it when ready."
                error = ""
            }
            fun reconcileServiceState() {
                val prefs = getSharedPreferences(HostService.PREFERENCES, MODE_PRIVATE)
                val stored = prefs.getString("state", "Stopped") ?: "Stopped"
                val startGrace = serviceStartRequestedAt > 0L &&
                    System.currentTimeMillis() - serviceStartRequestedAt < 10_000L
                if (!HostService.isRunning && !startGrace) {
                    if (stored == "Running" || stored == "Starting") {
                        startHostService()
                        return
                    } else {
                        state = stored
                        addresses = prefs.getString("addresses", addresses) ?: addresses
                        error = prefs.getString("error", "") ?: ""
                    }
                } else {
                    state = stored
                    addresses = prefs.getString("addresses", addresses) ?: addresses
                    error = prefs.getString("error", "") ?: ""
                    if (HostService.isRunning) serviceStartRequestedAt = 0L
                }
            }
            fun syncNow() {
                if (syncing) return
                syncing = true
                syncError = ""
                coroutineScope.launch {
                    try {
                        val result = withContext(Dispatchers.IO) {
                            SupabaseSync.sync(context.applicationContext, email, password)
                        }
                        lastSync = result
                        hasSession = true
                        password = ""
                        val dao = HostSyncDatabase.get(applicationContext).gateDao()
                        staffMembers = withContext(Dispatchers.IO) { dao.staffMembers() }
                        val loadedTickets = withContext(Dispatchers.IO) { dao.tickets() }
                        allTickets = loadedTickets
                        tickets = filterTickets(loadedTickets)
                        scanHistory = withContext(Dispatchers.IO) {
                            val selectedId = historyTicket?.id
                            if (selectedId != null) dao.scansByTicket(selectedId, selectedId)
                            else dao.recentScans(100)
                        }
                        alerts = withContext(Dispatchers.IO) { dao.alertHistory(100) }
                        settings = withContext(Dispatchers.IO) { dao.settings() }
                        settings?.let { saved ->
                            maxEntries = saved.maxEntries.toString()
                            allowOffline = saved.allowOfflineAdmit
                            exitScanning = saved.exitScanning
                        }
                    } catch (failure: Exception) {
                        syncError = failure.message ?: "Sync failed."
                        hasSession = SupabaseSync.hasSavedSession(context)
                    } finally {
                        syncing = false
                    }
                }
            }
            LaunchedEffect(Unit) {
                try {
                    val dao = HostSyncDatabase.get(applicationContext).gateDao()
                    staffMembers = withContext(Dispatchers.IO) { dao.staffMembers() }
                    val loadedTickets = withContext(Dispatchers.IO) { dao.tickets() }
                    allTickets = loadedTickets
                    tickets = loadedTickets
                    scanHistory = withContext(Dispatchers.IO) { dao.recentScans(100) }
                    alerts = withContext(Dispatchers.IO) { dao.alertHistory(100) }
                    val savedSettings = withContext(Dispatchers.IO) { dao.settings() }
                    settings = savedSettings
                    maxEntries = savedSettings?.maxEntries?.toString() ?: "1"
                    allowOffline = savedSettings?.allowOfflineAdmit == true
                    exitScanning = savedSettings?.exitScanning == true
                    hostId = getSharedPreferences(HostService.PREFERENCES, MODE_PRIVATE)
                        .getString("host_id", null) ?: UUID.randomUUID().toString().also { id ->
                            getSharedPreferences(HostService.PREFERENCES, MODE_PRIVATE).edit()
                                .putString("host_id", id).apply()
                        }
                } catch (failure: Exception) {
                    guardError = "Could not read guard accounts: ${failure.message ?: "unknown error"}"
                }
                while (true) {
                    reconcileServiceState()
                    delay(1_000)
                }
            }
            LaunchedEffect(selectedDestination, hasSession, ticketSearch) {
                if (!hasSession || (
                        selectedDestination != HostDestination.Tickets &&
                            selectedDestination != HostDestination.Event
                    )
                ) {
                    return@LaunchedEffect
                }
                var firstLoad = true
                while (true) {
                    if (firstLoad && tickets.isEmpty() && settings == null) tabDataLoading = true
                    try {
                        val dao = HostSyncDatabase.get(applicationContext).gateDao()
                        val loadedTickets = withContext(Dispatchers.IO) { dao.tickets() }
                        allTickets = loadedTickets
                        tickets = if (selectedDestination == HostDestination.Tickets) {
                            filterTickets(loadedTickets)
                        } else {
                            loadedTickets
                        }
                        scanHistory = withContext(Dispatchers.IO) {
                            val selectedId = historyTicket?.id
                            if (selectedId != null) dao.scansByTicket(selectedId, selectedId)
                            else dao.recentScans(100)
                        }
                        settings = withContext(Dispatchers.IO) { dao.settings() }
                        val snapshot = withContext(Dispatchers.IO) {
                            HostSyncDatabase.get(applicationContext).snapshotDao().get()
                        }
                        if (snapshot != null) lastSync = SupabaseSync.toResult(snapshot)
                        tabDataError = ""
                    } catch (failure: Exception) {
                        tabDataError = "Could not load ${selectedDestination.label.lowercase()}: " +
                            (failure.message ?: failure.javaClass.simpleName)
                    } finally {
                        tabDataLoading = false
                    }
                    firstLoad = false
                    delay(2_000)
                }
            }
            LaunchedEffect(Unit) {
                try {
                    val saved = withContext(Dispatchers.IO) {
                        HostSyncDatabase.get(applicationContext).snapshotDao().get()
                    }
                    lastSync = saved?.let(SupabaseSync::toResult)
                } catch (failure: Exception) {
                    syncError = "Could not read the saved sync state: ${failure.message ?: "unknown error"}"
                }
            }
            HostTheme {
                if (!hasSession) {
                    AdminSignInScreen(
                        email = email,
                        onEmailChange = { email = it },
                        password = password,
                        onPasswordChange = { password = it },
                        serviceState = state,
                        serviceAddresses = addresses,
                        serviceError = error,
                        error = syncError,
                        isLoading = syncing,
                        onStartHost = { startHostService() },
                        onStopHost = { stopHostService() },
                        onSignIn = { syncNow() }
                    )
                } else {
                Scaffold(
                    containerColor = MaterialTheme.colorScheme.background,
                    topBar = {
                        Surface(
                            modifier = Modifier.fillMaxWidth().statusBarsPadding(),
                            color = MaterialTheme.colorScheme.surface
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        Text("TICKIN", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                                        Text("Event operations", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                                    }
                                    Button(
                                        enabled = !syncing,
                                        onClick = { syncNow() }
                                    ) {
                                        Text(if (syncing) "Syncing…" else "Sync now")
                                    }
                                    HostStatusPill(state)
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("Host service: $state", style = MaterialTheme.typography.bodySmall)
                                    OutlinedButton(
                                        enabled = state != "Stopped",
                                        onClick = { stopHostService() }
                                    ) { Text("Stop host") }
                                }
                            }
                        }
                    },
                    bottomBar = {
                        NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                            HostDestination.values().forEach { destination ->
                                NavigationBarItem(
                                    selected = selectedDestination == destination,
                                    onClick = { selectedDestination = destination },
                                    icon = {
                                        Surface(
                                            shape = CircleShape,
                                            color = if (selectedDestination == destination) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant
                                        ) {
                                            Text(
                                                destination.shortLabel,
                                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.primary,
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                    },
                                    label = { Text(destination.label, maxLines = 1) }
                                )
                            }
                        }
                    }
                ) { contentPadding ->
                    Column(
                        modifier = Modifier.fillMaxSize()
                            .padding(contentPadding)
                            .imePadding()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 18.dp, vertical = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        if (error.isNotBlank()) HostNotice(error, isError = true)
                        if (syncError.isNotBlank()) {
                            HostNotice(
                                syncError,
                                isError = syncError.contains("failed", ignoreCase = true) ||
                                    syncError.contains("could not", ignoreCase = true) ||
                                    syncError.contains("error", ignoreCase = true)
                            )
                        }
                        if (selectedDestination == HostDestination.Tickets ||
                            selectedDestination == HostDestination.Event
                        ) {
                            Text(
                                selectedDestination.label,
                                style = MaterialTheme.typography.headlineSmall,
                                fontWeight = FontWeight.Bold
                            )
                            if (tabDataLoading) {
                                Text("Loading saved ${selectedDestination.label.lowercase()} data…")
                            }
                            if (tabDataError.isNotBlank()) HostNotice(tabDataError, isError = true)
                        }
                        if (selectedDestination == HostDestination.Overview) {
                            HostSection("Host service", "Local gate connection") {
                        Text("Service: $state")
                        SelectionContainer {
                            Column {
                                Text("Host address(es):")
                                Text(addresses)
                            }
                        }
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            enabled = state == "Stopped" || state == "Failed",
                            onClick = { startHostService() }
                        ) { Text("Start local HTTP host") }
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            enabled = state != "Stopped",
                            onClick = { stopHostService() }
                        ) { Text("Stop host") }
                            }
                        }
                        if (selectedDestination == HostDestination.Guards) {
                            HostSection("Guard accounts", "Create and manage gate staff") {
                        Text("Create the guard account here, then use Sync now to enable cloud fallback.")
                        OutlinedTextField(
                            modifier = Modifier.fillMaxWidth(),
                            value = guardName,
                            onValueChange = { guardName = it },
                            label = { Text("Display name") },
                            singleLine = true
                        )
                        OutlinedTextField(
                            modifier = Modifier.fillMaxWidth(),
                            value = guardGate,
                            onValueChange = { guardGate = it },
                            label = { Text("Gate name") },
                            singleLine = true
                        )
                        OutlinedTextField(
                            modifier = Modifier.fillMaxWidth(),
                            value = guardUsername,
                            onValueChange = {
                                guardUsername = it.lowercase()
                                    .filter { char -> char in 'a'..'z' || char in '0'..'9' || char in "._-" }
                                    .take(32)
                            },
                            label = { Text("Username") },
                            singleLine = true
                        )
                        OutlinedTextField(
                            modifier = Modifier.fillMaxWidth(),
                            value = guardPassword,
                            onValueChange = { guardPassword = it },
                            label = { Text("Initial password (8+ characters)") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
                        )
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            enabled = guardName.isNotBlank() && guardUsername.length >= 3 && guardPassword.length >= 8,
                            onClick = {
                                guardError = ""
                                coroutineScope.launch {
                                    try {
                                        val updated = withContext(Dispatchers.IO) {
                                            val dao = HostSyncDatabase.get(applicationContext).gateDao()
                                            require(dao.staffByUsername(guardUsername) == null) {
                                                "That username already exists on this host."
                                            }
                                            val staff = GateStaffEntity(
                                                id = UUID.randomUUID().toString(),
                                                username = guardUsername,
                                                displayName = guardName.trim(),
                                                gateName = guardGate.trim().ifBlank { null },
                                                passwordHash = BCrypt.hashpw(guardPassword, BCrypt.gensalt(10)),
                                                active = true,
                                                failedAttempts = 0,
                                                lockedUntil = null,
                                                updatedAt = Instant.now().toString(),
                                                cloudSynced = false
                                            )
                                            dao.saveStaff(staff)
                                            dao.staffMembers()
                                        }
                                        staffMembers = updated
                                        guardName = ""
                                        guardGate = ""
                                        guardUsername = ""
                                        guardPassword = ""
                                    } catch (failure: Exception) {
                                        guardError = failure.message ?: "Could not save this guard account."
                                    }
                                }
                            }
                        ) { Text("Create guard account") }
                        if (guardError.isNotBlank()) {
                            Text("Guard account error: $guardError", color = MaterialTheme.colorScheme.error)
                        }
                        staffMembers.forEach { staff ->
                            Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                                Text("${staff.displayName} · ${staff.username} · ${staff.gateName ?: "No gate"}")
                                Text(if (staff.cloudSynced) "Synced to cloud" else "Not yet synced to cloud")
                                Button(onClick = {
                                    resetPasswordFor = staff
                                    resetPassword = ""
                                }) { Text("Reset password") }
                                if (resetPasswordFor?.id == staff.id) {
                                    OutlinedTextField(
                                        modifier = Modifier.fillMaxWidth(),
                                        value = resetPassword,
                                        onValueChange = { resetPassword = it },
                                        label = { Text("New password (8+ characters)") },
                                        visualTransformation = PasswordVisualTransformation(),
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
                                    )
                                    Button(
                                        enabled = resetPassword.length >= 8,
                                        onClick = {
                                            coroutineScope.launch {
                                                try {
                                                    staffMembers = withContext(Dispatchers.IO) {
                                                        val dao = HostSyncDatabase.get(applicationContext).gateDao()
                                                        val updated = staff.copy(
                                                            passwordHash = BCrypt.hashpw(resetPassword, BCrypt.gensalt(10)),
                                                            failedAttempts = 0,
                                                            lockedUntil = null,
                                                            updatedAt = Instant.now().toString(),
                                                            cloudSynced = false
                                                        )
                                                        dao.saveStaff(updated)
                                                        dao.deleteSessionsForStaff(staff.id)
                                                        dao.staffMembers()
                                                    }
                                                    resetPasswordFor = null
                                                    resetPassword = ""
                                                } catch (failure: Exception) {
                                                    guardError = failure.message ?: "Could not reset the password."
                                                }
                                            }
                                        }
                                    ) { Text("Save reset") }
                                }
                                if (staff.active) {
                                    Button(onClick = {
                                        coroutineScope.launch {
                                            try {
                                                staffMembers = withContext(Dispatchers.IO) {
                                                    val database = HostSyncDatabase.get(applicationContext)
                                                    val dao = database.gateDao()
                                                    database.runInTransaction {
                                                        dao.saveStaff(
                                                            staff.copy(
                                                                active = false,
                                                                updatedAt = Instant.now().toString(),
                                                                cloudSynced = false
                                                            )
                                                        )
                                                        dao.deleteSessionsForStaff(staff.id)
                                                    }
                                                    dao.staffMembers()
                                                }
                                            } catch (failure: Exception) {
                                                guardError = failure.message ?: "Could not disable this account."
                                            }
                                        }
                                    }) { Text("Disable") }
                                } else {
                                    Text("Disabled")
            }
        }
    }
}
}

                        if (selectedDestination == HostDestination.Overview) {
                            HostSection("Cloud sync", "Keep this phone, Supabase, and the roster in sync") {
                        Text(
                            if (hasSession) {
                                "Admin session is saved securely. Tap Sync now to push local changes and pull the latest event data."
                            } else {
                                "Sign in with the Supabase Auth user registered in the admins table."
                            }
                        )
                        if (!hasSession) {
                        OutlinedTextField(
                            modifier = Modifier.fillMaxWidth(),
                            value = email,
                            onValueChange = { email = it },
                            label = { Text("Admin email") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email)
                        )
                        OutlinedTextField(
                            modifier = Modifier.fillMaxWidth(),
                            value = password,
                            onValueChange = { password = it },
                            label = { Text("Password (first sign-in or re-authentication)") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
                        )
                        }
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !syncing,
                            onClick = { syncNow() }
                        ) { Text(if (syncing) "Syncing..." else "Sync now") }
                        Text(
                            "Automatic cloud sync retries every 5 seconds while the host service is running and this admin session is saved.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (hasSession) {
                            Button(
                                modifier = Modifier.fillMaxWidth(),
                                enabled = !syncing,
                                onClick = {
                                    SupabaseSync.signOut(context)
                                    hasSession = false
                                    password = ""
                                }
                            ) { Text("Forget saved session") }
                        }
                        lastSync?.let { result ->
                            Text("Last cloud sync: ${result.syncedAt}")
                            Text("Server time: ${result.serverTime}")
                            Text("Roster revision: ${result.rosterRevision}; tickets: ${result.ticketCount}")
                            Text("Scans: ${result.scanCount}; staff: ${result.staffCount}")
                            SelectionContainer { Text("Roster hash: ${result.rosterHash}") }
                        } ?: Text("No Supabase sync has completed on this phone.")
                            }
                        }
                        if (selectedDestination == HostDestination.Overview) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            HostSection("Event overview", "Live gate status and readiness") {
                        val entered = tickets.sumOf { it.entryCount }
                        val inside = tickets.count { it.inside }
                        val arrived = tickets.count { it.entryCount > 0 }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            HostMetric("Entered", entered.toString(), Modifier.weight(1f))
                            HostMetric("Inside", inside.toString(), Modifier.weight(1f))
                            HostMetric("Not arrived", (tickets.size - arrived).toString(), Modifier.weight(1f))
                        }
                        Text(
                            "Pending: ${scanHistory.count { !it.synced }} scans · ${staffMembers.count { !it.cloudSynced }} guards",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text("Roster: r${settings?.rosterRevision ?: 0} · ${tickets.size} tickets · ${settings?.rosterHash?.take(8) ?: "unavailable"}")
                        if (settings?.liveFrom != null) HostStatusPill("LIVE")

                        Text("Ready check", style = MaterialTheme.typography.titleMedium)
                        val readyItems = listOf(
                            "Admin session" to hasSession,
                            "Roster loaded" to (settings != null),
                            "Roster matches last cloud sync" to (lastSync != null && lastSync?.rosterRevision == settings?.rosterRevision && lastSync?.rosterHash == settings?.rosterHash),
                            "Guard accounts synced" to staffMembers.all { it.cloudSynced },
                            "Host service running" to (state == "Running"),
                            "Automatic phone time" to (Settings.Global.getInt(contentResolver, Settings.Global.AUTO_TIME, 0) == 1),
                            "Host pending scans" to (scanHistory.none { !it.synced })
                        )
                        readyItems.forEach { (label, ready) ->
                            HostReadinessRow(label, ready)
                        }
                            }
                        }
                        if (selectedDestination == HostDestination.Event) {
                            HostSection("Event status", "Know which event is loaded before changing its rules") {
                                Text("Event code: ${settings?.eventCode ?: "Not synced yet"}")
                                if (settings?.liveFrom != null) HostStatusPill("LIVE")
                                Text(
                                    settings?.let {
                                        "Roster r${it.rosterRevision} · ${tickets.size} tickets · ${it.rosterHash.take(8)}"
                                    } ?: "Event settings and roster have not been downloaded to this host yet.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            HostSection("Event rules", "Changes are saved on this host and published on sync") {
                        if (settings == null) {
                            Text("Sync the event configuration before changing admission rules or starting the event.")
                            Button(
                                modifier = Modifier.fillMaxWidth(),
                                enabled = !syncing,
                                onClick = { syncNow() }
                            ) { Text(if (syncing) "Syncing..." else "Sync event settings") }
                        } else {
                        OutlinedTextField(
                            modifier = Modifier.fillMaxWidth(),
                            value = maxEntries,
                            onValueChange = { maxEntries = it.filter(Char::isDigit).take(3) },
                            label = { Text("Maximum entries per ticket") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text("Allow offline admission", style = MaterialTheme.typography.titleSmall)
                                Text("Let guards record admissions when both servers are unreachable.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Switch(checked = allowOffline, onCheckedChange = { allowOffline = it })
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text("Exit scanning", style = MaterialTheme.typography.titleSmall)
                                Text("Enable IN/OUT scans to track who is currently inside.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Switch(checked = exitScanning, onCheckedChange = { exitScanning = it })
                        }
                        OutlinedTextField(
                            modifier = Modifier.fillMaxWidth(),
                            value = overrideCode,
                            onValueChange = { overrideCode = it.filter(Char::isDigit).take(16) },
                            label = { Text("New supervisor override code (6+ digits)") },
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword)
                        )
                        Text(
                            "Optional. Set a new code for temporary offline admission on guard phones; leave blank to keep the current code.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            enabled = maxEntries.isNotBlank() && (overrideCode.isBlank() || overrideCode.length >= 6),
                            onClick = {
                                coroutineScope.launch {
                                    try {
                                        val base = settings ?: throw IllegalStateException("Sync the cloud settings before editing.")
                                        val updated = base.copy(
                                            maxEntries = maxEntries.toInt().coerceAtLeast(1),
                                            allowOfflineAdmit = allowOffline,
                                            exitScanning = exitScanning,
                                            overrideHash = overrideCode.takeIf { it.isNotBlank() }?.let {
                                                BCrypt.hashpw(it, BCrypt.gensalt(10))
                                            } ?: base.overrideHash,
                                            updatedAt = Instant.now().toString()
                                        )
                                        withContext(Dispatchers.IO) {
                                            HostSyncDatabase.get(applicationContext).gateDao().saveSettings(updated)
                                        }
                                        settings = updated
                                        overrideCode = ""
                                        syncError = "Settings saved locally. Use Sync now to publish them."
                                    } catch (failure: Exception) {
                                        syncError = failure.message ?: "Could not save settings."
                                    }
                                }
                            }
                        ) { Text("Save event settings") }

                        Text("Go live", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        if (settings?.liveFrom != null) {
                            Text(
                                "Resetting the live start time hides earlier scans from live counts; it does not delete scan history.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                        OutlinedTextField(
                            modifier = Modifier.fillMaxWidth(),
                            value = goLiveConfirmation,
                            onValueChange = { goLiveConfirmation = it },
                            label = { Text(if (settings?.liveFrom == null) "Type GO LIVE to confirm" else "Type RESET LIVE to confirm") },
                            singleLine = true
                        )
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            enabled = settings != null &&
                                goLiveConfirmation == (if (settings?.liveFrom == null) "GO LIVE" else "RESET LIVE"),
                            onClick = {
                                coroutineScope.launch {
                                    try {
                                        val now = Instant.now()
                                        val updated = (settings ?: throw IllegalStateException("No settings loaded."))
                                            .copy(liveFrom = now.toString(), updatedAt = now.toString())
                                        withContext(Dispatchers.IO) {
                                            val database = HostSyncDatabase.get(applicationContext)
                                            val dao = database.gateDao()
                                            database.runInTransaction {
                                                dao.saveSettings(updated)
                                                recomputeAllTickets(dao, updated)
                                                dao.addAlert(
                                                    GateAlertEntity(
                                                        kind = "GO_LIVE",
                                                        message = "Event went live at ${updated.liveFrom}",
                                                        createdAt = updated.liveFrom!!
                                                    )
                                                )
                                            }
                                        }
                                        settings = updated
                                        val loadedTickets = withContext(Dispatchers.IO) {
                                            HostSyncDatabase.get(applicationContext).gateDao().tickets()
                                        }
                                        allTickets = loadedTickets
                                        tickets = filterTickets(loadedTickets)
                                        goLiveConfirmation = ""
                                    } catch (failure: Exception) {
                                        syncError = failure.message ?: "Could not go live."
                                    }
                                }
                            }
                        ) { Text(if (settings?.liveFrom == null) "Start live event" else "Reset live start time") }
                        }
                            }
                        }
                        if (selectedDestination == HostDestination.Tickets) {
                            val ticketPageSize = 50
                            val ticketPageCount = if (tickets.isEmpty()) 0 else (tickets.size + ticketPageSize - 1) / ticketPageSize
                            val safeTicketPage = if (ticketPageCount == 0) 0 else ticketPage.coerceIn(0, ticketPageCount - 1)
                            val pageStart = safeTicketPage * ticketPageSize
                            val visibleTickets = tickets.drop(pageStart).take(ticketPageSize)
                            val ticketById = allTickets.associateBy { it.id }
                            HostSection("Ticket management", "Search, review, and manage ticket entry") {
                        if (tickets.isEmpty()) {
                            if (ticketSearch.isNotBlank()) {
                                Text(
                                    "No tickets match '${ticketSearch.trim()}'. Check the spelling or clear the search.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            } else {
                                Text(
                                    "No tickets are loaded on this host yet. Sync from Supabase to download the event roster.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Button(
                                    modifier = Modifier.fillMaxWidth(),
                                    enabled = !syncing,
                                    onClick = { syncNow() }
                                ) { Text(if (syncing) "Syncing..." else "Sync roster now") }
                                lastSync?.let { result ->
                                    Text(
                                        "Last confirmed pull: revision r${result.rosterRevision} A� " +
                                            "${result.ticketCount} tickets A� ${result.rosterHash.take(8)}"
                                    )
                                } ?: Text("No successful Supabase pull is recorded on this phone.")
                            }
                        }

                        OutlinedTextField(
                            modifier = Modifier.fillMaxWidth(),
                            value = ticketSearch,
                            singleLine = true,
                            onValueChange = { value ->
                                ticketSearch = value
                                ticketPage = 0
                            },
                            label = { Text("Search name, roll or ticket number") }
                        )
                        if (tickets.isNotEmpty()) {
                            Text(
                                "Showing ${pageStart + 1}-${pageStart + visibleTickets.size} of ${tickets.size} tickets",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        visibleTickets.forEach { ticket ->
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(18.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant
                            ) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(9.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(ticket.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                        Text("Ticket ${ticket.ticketNo} · ${ticket.rollNo}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    HostStatusPill(ticket.status)
                                }
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(modifier = Modifier.weight(1f), onClick = {
                                        coroutineScope.launch {
                                            val updated = ticket.copy(
                                                status = if (ticket.status == "revoked") "active" else "revoked",
                                                statusChangedAt = Instant.now().toString()
                                            )
                                            withContext(Dispatchers.IO) {
                                                HostSyncDatabase.get(applicationContext).gateDao().saveTicket(updated)
                                            }
                                            tickets = tickets.map { if (it.id == ticket.id) updated else it }
                                            syncError = "Ticket status saved locally; Sync now will publish it."
                                        }
                                    }) { Text(if (ticket.status == "revoked") "Restore" else "Revoke") }
                                    Button(modifier = Modifier.weight(1f), onClick = {
                                        coroutineScope.launch {
                                            historyTicket = ticket
                                            scanHistory = withContext(Dispatchers.IO) {
                                                HostSyncDatabase.get(applicationContext).gateDao()
                                                    .scansByTicket(ticket.id, ticket.id)
                                            }
                                        }
                                    }) { Text("History") }
                                }
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(modifier = Modifier.weight(1f), onClick = {
                                        coroutineScope.launch {
                                            try {
                                                val now = Instant.now()
                                                val scan = GateScanEntity(
                                                    scanId = UUID.randomUUID().toString(),
                                                    ticketId = ticket.id,
                                                    ticketRef = ticket.id,
                                                    codeVersion = ticket.codeVersion,
                                                    direction = "IN",
                                                    accepted = true,
                                                    reason = "MANUAL_ADMIN",
                                                    source = "ADMIN",
                                                    staffId = null,
                                                    deviceId = "host-admin",
                                                    scannedAt = now.toString(),
                                                    receivedAt = now.toString(),
                                                    updatedAt = now.toString(),
                                                    isConflict = false,
                                                    voided = false,
                                                    synced = false
                                                )
                                                withContext(Dispatchers.IO) {
                                                    val database = HostSyncDatabase.get(applicationContext)
                                                    val dao = database.gateDao()
                                                    database.runInTransaction {
                                                        dao.ticket(ticket.id)?.let { stored ->
                                                            val settingsValue = dao.settings()
                                                            val decision = GateLogic.decide(
                                                                Ticket(
                                                                    id = stored.id,
                                                                    ticketNo = stored.ticketNo,
                                                                    codeVersion = stored.codeVersion,
                                                                    status = stored.status,
                                                                    classCode = stored.classCode,
                                                                    className = stored.className,
                                                                    rollNo = stored.rollNo,
                                                                    name = stored.name,
                                                                    entryCount = stored.entryCount,
                                                                    inside = stored.inside,
                                                                    firstEntryAt = stored.firstEntryAt?.let(Instant::parse)
                                                                ),
                                                                stored.codeVersion,
                                                                "IN",
                                                                settingsValue?.maxEntries ?: 1,
                                                                settingsValue?.exitScanning == true
                                                            )
                                                            if (!decision.accepted) {
                                                                throw IllegalStateException("Manual admission rejected: ${decision.reason}")
                                                            }
                                                            dao.saveScan(scan)
                                                            val counters = GateLogic.recompute(
                                                                Ticket(
                                                                    id = stored.id, ticketNo = stored.ticketNo,
                                                                    codeVersion = stored.codeVersion, status = stored.status,
                                                                    classCode = stored.classCode, className = stored.className,
                                                                    rollNo = stored.rollNo, name = stored.name,
                                                                    entryCount = stored.entryCount, inside = stored.inside,
                                                                    firstEntryAt = stored.firstEntryAt?.let(Instant::parse)
                                                                ),
                                                                dao.scansForTicket(ticket.id).map { scan ->
                                                                    Scan(
                                                                        scanId = scan.scanId,
                                                                        ticketRef = scan.ticketRef ?: scan.ticketId.orEmpty(),
                                                                        codeVersion = scan.codeVersion ?: 1,
                                                                        direction = scan.direction,
                                                                        accepted = scan.accepted,
                                                                        reason = scan.reason,
                                                                        scannedAt = Instant.parse(scan.scannedAt),
                                                                        voided = scan.voided,
                                                                        source = scan.source,
                                                                        isConflict = scan.isConflict
                                                                    )
                                                                },
                                                                settingsValue?.liveFrom?.let(Instant::parse),
                                                                settingsValue?.exitScanning == true,
                                                                settingsValue?.maxEntries ?: 1
                                                            )
                                                            dao.saveTicket(stored.copy(
                                                                entryCount = counters.entryCount,
                                                                inside = counters.inside,
                                                                firstEntryAt = counters.firstEntryAt?.toString()
                                                            ))
                                                        }
                                                    }
                                                }
                                                     val dao = HostSyncDatabase.get(applicationContext).gateDao()
                                                     val loadedTickets = withContext(Dispatchers.IO) { dao.tickets() }
                                                     allTickets = loadedTickets
                                                     tickets = filterTickets(loadedTickets)
                                                     scanHistory = withContext(Dispatchers.IO) {
                                                    val selectedId = historyTicket?.id
                                                    if (selectedId != null) dao.scansByTicket(selectedId, selectedId)
                                                    else dao.recentScans(100)
                                                }
                                                syncError = "Manual admission saved locally; Sync now will publish it."
                                            } catch (failure: Exception) {
                                                syncError = failure.message ?: "Could not manually admit this ticket."
                                            }
                                        }
                                    }) { Text("Manual admit") }
                                    Button(
                                        modifier = Modifier.weight(1f),
                                        onClick = {
                                            coroutineScope.launch {
                                                try {
                                                    undoLatestEntry(ticket.id)
                                                    val dao = HostSyncDatabase.get(applicationContext).gateDao()
                                                    val loadedTickets = withContext(Dispatchers.IO) { dao.tickets() }
                        allTickets = loadedTickets
                        tickets = filterTickets(loadedTickets)
                                                    scanHistory = withContext(Dispatchers.IO) {
                                                        val selectedId = historyTicket?.id
                                                        if (selectedId != null) dao.scansByTicket(selectedId, selectedId)
                                                        else dao.recentScans(100)
                                                    }
                                                    syncError = "Latest entry voided locally; Sync now will publish it."
                                                } catch (failure: Exception) {
                                                    syncError = failure.message ?: "Could not undo this entry."
                                                }
                                            }
                                        }
                                    ) { Text("Undo entry") }
                                    }
                                    }
                                }
                            }
                            }
                            if (ticketPageCount > 1) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    OutlinedButton(
                                        enabled = safeTicketPage > 0,
                                        onClick = { ticketPage = safeTicketPage - 1 }
                                    ) { Text("Previous") }
                                    Text(
                                        "Page ${safeTicketPage + 1} of $ticketPageCount",
                                        modifier = Modifier.weight(1f),
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                    OutlinedButton(
                                        enabled = safeTicketPage < ticketPageCount - 1,
                                        onClick = { ticketPage = safeTicketPage + 1 }
                                    ) { Text("Next") }
                                }
                            }
                        }
                        if (scanHistory.isNotEmpty() || historyTicket != null) {
                            HostSection(
                                "Scan history",
                                historyTicket?.let { "Entry history for ${it.name} - ${it.rollNo}" }
                                    ?: "Latest gate activity across all tickets"
                            ) {
                                if (historyTicket != null) {
                                    OutlinedButton(onClick = {
                                        historyTicket = null
                                        coroutineScope.launch {
                                            scanHistory = withContext(Dispatchers.IO) {
                                                HostSyncDatabase.get(applicationContext).gateDao().recentScans(100)
                                            }
                                        }
                                    }) { Text("Show recent activity") }
                                }
                                if (scanHistory.isEmpty()) {
                                    Text("No scans recorded for this ticket yet.")
                                } else {
                                    scanHistory.take(50).forEach { scan ->
                                        val related = scan.ticketId?.let { ticketById[it] }
                                            ?: scan.ticketRef?.let { ticketById[it] }
                                        Surface(
                                            modifier = Modifier.fillMaxWidth(),
                                            shape = RoundedCornerShape(16.dp),
                                            color = MaterialTheme.colorScheme.surfaceVariant
                                        ) {
                                            Column(
                                                modifier = Modifier.fillMaxWidth().padding(12.dp),
                                                verticalArrangement = Arrangement.spacedBy(4.dp)
                                            ) {
                                                Text(
                                                    related?.let { "${it.name} - ${it.rollNo}" }
                                                        ?: "Ticket ${scan.ticketRef ?: scan.ticketId ?: "unknown"}",
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    fontWeight = FontWeight.SemiBold
                                                )
                                                Text(
                                                    "${formatScanTime(scan.scannedAt)} - ${scan.direction} - ${scan.source}",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    horizontalArrangement = Arrangement.SpaceBetween,
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    Text(
                                                        scan.reason.replace('_', ' '),
                                                        style = MaterialTheme.typography.bodySmall
                                                    )
                                                    Text(
                                                        if (scan.accepted) "ACCEPTED" else "NOT ACCEPTED",
                                                        style = MaterialTheme.typography.labelMedium,
                                                        fontWeight = FontWeight.Bold,
                                                        color = if (scan.accepted) Color(0xFF07533F) else MaterialTheme.colorScheme.error
                                                    )
                                                }
                                                if (scan.voided || scan.isConflict || !scan.synced) {
                                                    Text(
                                                        buildList {
                                                            if (scan.voided) add("VOIDED")
                                                            if (scan.isConflict) add("CONFLICT")
                                                            if (!scan.synced) add("PENDING SYNC")
                                                        }.joinToString(" - "),
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                }
                                            }
                                        }
                                    }
                                    if (scanHistory.size > 50) {
                                        Text(
                                            "Showing latest 50 of ${scanHistory.size} scans.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }
                        }
                        if (selectedDestination == HostDestination.More) {
                            HostSection("Alerts", "Review issues that may need organiser attention") {

                        if (alerts.isEmpty()) Text("No alerts.")
                        alerts.forEach { alert ->
                            Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                                Text("${alert.kind}: ${alert.message}")
                                if (!alert.resolved) {
                                    Button(onClick = {
                                        coroutineScope.launch {
                                            withContext(Dispatchers.IO) {
                                                HostSyncDatabase.get(applicationContext).gateDao().resolveAlert(alert.id)
                                            }
                                            alerts = alerts.map { if (it.id == alert.id) it.copy(resolved = true) else it }
                                        }
                                    }) { Text("Resolve") }
                                }
                            }
                        }
                            }

                            HostSection("Pairing", "Connect guard phones to this host") {
                        val pairingJson = JSONObject()
                            .put("type", "pair")
                            .put("proto", 1)
                            .put("host_id", hostId)
                            .put("port", 8080)
                            .put("event_code", settings?.eventCode ?: "")
                            .put("ticket_public_key", settings?.ticketPublicKey ?: "")
                            .toString()
                        val pairingBitmap = remember(pairingJson) {
                            val matrix = QRCodeWriter().encode(
                                pairingJson,
                                BarcodeFormat.QR_CODE,
                                700,
                                700,
                                mapOf(EncodeHintType.MARGIN to 4)
                            )
                            Bitmap.createBitmap(matrix.width, matrix.height, Bitmap.Config.ARGB_8888).apply {
                                for (y in 0 until matrix.height) for (x in 0 until matrix.width) {
                                    setPixel(x, y, if (matrix.get(x, y)) AndroidColor.BLACK else AndroidColor.WHITE)
                                }
                            }
                        }
                        Image(
                            bitmap = pairingBitmap.asImageBitmap(),
                            contentDescription = "Guard pairing QR",
                            modifier = Modifier.fillMaxWidth().height(280.dp)
                        )
                        Text("Host addresses: $addresses")
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                        ) { Text("Open battery optimisation settings") }
                        Text("Hotspot and local phone time must be checked manually before the event.")
                            }

                            HostSection("Data and recovery", "Import a signed roster or export records") {
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { recoveryImportLauncher.launch(arrayOf("application/json", "application/octet-stream", "*/*")) }
                        ) { Text("Import signed recovery roster") }
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                coroutineScope.launch {
                                    val csv = withContext(Dispatchers.IO) {
                                        val all = HostSyncDatabase.get(applicationContext).gateDao().scans()
                                        buildString {
                                            append("scan_id,ticket_ref,direction,accepted,reason,source,staff_id,device_id,scanned_at,voided,is_conflict\n")
                                            all.forEach { scan ->
                                                val fields = listOf(
                                                    scan.scanId, scan.ticketRef ?: "", scan.direction,
                                                    scan.accepted.toString(), scan.reason, scan.source,
                                                    scan.staffId ?: "", scan.deviceId ?: "", scan.scannedAt,
                                                    scan.voided.toString(), scan.isConflict.toString()
                                                )
                                                append(fields.joinToString(",") { value ->
                                                    "\"${value.replace("\"", "\"\"").replace("\n", " ").replace("\r", " ")}\""
                                                })
                                                append('\n')
                                            }
                                        }
                                    }
                                    val share = Intent(Intent.ACTION_SEND).apply {
                                        type = "text/csv"
                                        putExtra(Intent.EXTRA_SUBJECT, "tickin-scans.csv")
                                        putExtra(Intent.EXTRA_TEXT, csv)
                                    }
                                    startActivity(Intent.createChooser(share, "Export scans CSV"))
                                }
                            }
                        ) { Text("Export scans to CSV") }
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                coroutineScope.launch {
                                    val snapshot = withContext(Dispatchers.IO) {
                                        val dao = HostSyncDatabase.get(applicationContext).gateDao()
                                        JSONObject()
                                            .put("format", "TICKIN_HOST_RECOVERY_V1")
                                            .put("exported_at", Instant.now().toString())
                                            .put("settings", JSONObject().apply {
                                                dao.settings()?.let { put("roster_rev", it.rosterRevision).put("roster_hash", it.rosterHash).put("event_code", it.eventCode) }
                                            })
                                            .put("tickets", org.json.JSONArray().apply {
                                                dao.tickets().forEach { ticket ->
                                                    put(JSONObject().put("id", ticket.id).put("ticket_no", ticket.ticketNo)
                                                        .put("status", ticket.status).put("name", ticket.name).put("roll_no", ticket.rollNo))
                                                }
                                            })
                                            .put("scans", org.json.JSONArray().apply {
                                                dao.scans().forEach { scan ->
                                                    put(JSONObject().put("scan_id", scan.scanId).put("ticket_ref", scan.ticketRef)
                                                        .put("accepted", scan.accepted).put("voided", scan.voided)
                                                        .put("scanned_at", scan.scannedAt).put("synced", scan.synced))
                                                }
                                            })
                                            .toString(2)
                                    }
                                    val share = Intent(Intent.ACTION_SEND).apply {
                                        type = "application/json"
                                        putExtra(Intent.EXTRA_SUBJECT, "tickin-recovery.json")
                                        putExtra(Intent.EXTRA_TEXT, snapshot)
                                    }
                                    startActivity(Intent.createChooser(share, "Export recovery snapshot"))
                                }
                            }
                        ) { Text("Export recovery snapshot") }
                        Text(
                            "Sync now pushes pending guard accounts and scans, then applies the verified cloud roster, settings, staff, and scan log. " +
                                "Automatic sync retries every 5 seconds while the host service is running and a saved admin session is available. " +
                                "Use Sync now in the top bar to push and pull immediately."
                        )
                        Text("HTTP is not encrypted. Use a private hotspot with a strong password; the service holds Wi-Fi and CPU locks while running.")
                            }
                        }
                    }
                }
            }
        }
    }
}
}
