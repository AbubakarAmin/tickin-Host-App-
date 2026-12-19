package com.tickin.host

import android.content.Context
import android.util.Log
import com.tickin.core.GateLogic
import com.tickin.core.QrVerification
import com.tickin.core.Ticket
import com.tickin.core.TicketQr
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.mindrot.jbcrypt.BCrypt
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.UUID

class HostHttpServer(
    private val context: Context,
    private val report: (state: String, addresses: String, error: String?) -> Unit
) : NanoHTTPD("0.0.0.0", PORT) {
    private val database = HostSyncDatabase.get(context)
    private val dao = database.gateDao()
    private val lifecycleLock = Any()
    @Volatile private var running = false
    private val hostId = context.getSharedPreferences(HostService.PREFERENCES, Context.MODE_PRIVATE)
        .getString("host_id", null) ?: UUID.randomUUID().toString().also { id ->
        context.getSharedPreferences(HostService.PREFERENCES, Context.MODE_PRIVATE).edit()
            .putString("host_id", id).apply()
    }

    fun startServer() {
        synchronized(lifecycleLock) {
            if (running) return
            running = true
        }
        Thread({
            try {
                synchronized(lifecycleLock) {
                    if (!running) return@Thread
                    start(SOCKET_READ_TIMEOUT_MS, false)
                }
                synchronized(lifecycleLock) {
                    if (running) report("Running", localAddresses(), null)
                }
            } catch (error: Exception) {
                val shouldReport = synchronized(lifecycleLock) {
                    val wasRunning = running
                    running = false
                    stop()
                    wasRunning
                }
                if (shouldReport) {
                    report("Failed", "Address unavailable", error.message ?: error.javaClass.simpleName)
                }
            }
        }, "tickin-gate-server").apply { isDaemon = true; start() }
    }

    fun stopServer() {
        synchronized(lifecycleLock) {
            running = false
            stop()
        }
    }

    override fun serve(session: IHTTPSession): Response {
        if (!running) return response(Response.Status.SERVICE_UNAVAILABLE, error("UNAVAILABLE"))
        return try {
            when {
                session.method == Method.GET && session.uri == "/health" -> health()
                session.method == Method.GET && session.uri == "/roster-status" -> rosterStatus()
                session.method == Method.GET && session.uri == "/roster" -> roster(session)
                session.method == Method.GET && session.uri == "/me" -> me(session)
                session.method == Method.POST && session.uri == "/login" -> login(readJson(session))
                session.method == Method.POST && session.uri == "/scan" -> scan(
                    readJson(session),
                    session.headers["authorization"]
                )
                session.method == Method.POST && session.uri == "/scans/offline" -> syncOffline(
                    readJson(session),
                    session.headers["authorization"]
                )
                else -> response(Response.Status.NOT_FOUND, error("NOT_FOUND"))
            }
        } catch (error: IllegalArgumentException) {
            response(Response.Status.BAD_REQUEST, error(error.message ?: "BAD_REQUEST"))
        } catch (error: JSONException) {
            response(Response.Status.BAD_REQUEST, error("BAD_REQUEST"))
        } catch (error: IOException) {
            response(Response.Status.BAD_REQUEST, error("BAD_REQUEST"))
        } catch (error: Exception) {
            Log.e(TAG, "Gate API request failed", error)
            response(Response.Status.INTERNAL_ERROR, error("INTERNAL_ERROR"))
        }
    }

    private fun health(): Response = response(
        Response.Status.OK,
        JSONObject()
            .put("ok", true)
            .put("proto", PROTOCOL_VERSION)
            .put("host_id", hostId)
            .put("server_time", Instant.now().toString())
    )

    private fun login(body: JSONObject): Response {
        val username = body.optString("username").trim().lowercase()
        val password = body.optString("password")
        val deviceId = body.optString("device_id").trim()
        if (username.isBlank() || password.isBlank() || deviceId.isBlank()) {
            return response(Response.Status.BAD_REQUEST, error("BAD_REQUEST"))
        }

        var result = error("INVALID_LOGIN")
        database.runInTransaction {
            val staff = dao.staffByUsername(username)
            if (staff != null && staff.active) {
                val now = Instant.now()
                val lockedUntil = staff.lockedUntil?.let(Instant::parse)
                if (lockedUntil != null && lockedUntil.isAfter(now)) {
                    result = error("LOCKED")
                } else {
                    val matches = staff.passwordHash.startsWith("\$2a\$") &&
                        runCatching { BCrypt.checkpw(password, staff.passwordHash) }.getOrDefault(false)
                    if (matches) {
                        dao.resetLoginFailures(staff.id)
                        val token = newToken()
                        dao.saveSession(
                            GateSessionEntity(
                                tokenHash = sha256(token),
                                staffId = staff.id,
                                deviceId = deviceId,
                                expiresAt = now.plusSeconds(48 * 60 * 60L).toString()
                            )
                        )
                        val settings = dao.settings()
                        result = JSONObject()
                            .put("ok", true)
                            .put("token", token)
                            .put("staff_id", staff.id)
                            .put("display_name", staff.displayName)
                            .put("gate_name", staff.gateName)
                            .put("host_id", hostId)
                            .put("settings", settingsJson(settings))
                            .put("server_time", now.toString())
                    } else {
                        val attempts = staff.failedAttempts + 1
                        val lock = if (attempts >= MAX_FAILED_LOGINS) {
                            Instant.now().plusSeconds(LOCK_SECONDS.toLong()).toString()
                        } else {
                            null
                        }
                        dao.setLoginFailure(staff.id, if (lock == null) attempts else 0, lock)
                        if (lock != null) result = error("LOCKED")
                    }
                }
            }
        }
        val status = if (result.optBoolean("ok")) Response.Status.OK else Response.Status.UNAUTHORIZED
        return response(status, result)
    }

    private fun me(session: IHTTPSession): Response {
        val auth = authenticatedStaff(session.headers["authorization"])
            ?: return response(Response.Status.UNAUTHORIZED, error("AUTH"))
        val settings = dao.settings() ?: return response(Response.Status.SERVICE_UNAVAILABLE, error("NOT_READY"))
        val pending = dao.pendingScanCount()
        return response(
            Response.Status.OK,
            JSONObject()
                .put("ok", true)
                .put("staff_id", auth.id)
                .put("host_id", hostId)
                .put("settings", settingsJson(settings))
                .put("pending", pending)
                .put("server_time", Instant.now().toString())
        )
    }

    private fun scan(body: JSONObject, authorization: String?): Response {
        val auth = authenticatedStaff(authorization)
            ?: return response(Response.Status.UNAUTHORIZED, error("AUTH"))
        val scanId = body.optString("scan_id")
        val direction = body.optString("direction")
        val deviceId = body.optString("device_id")
        val qr = body.optString("qr")
        if (!isUuid(scanId) || direction !in setOf("IN", "OUT") || deviceId.isBlank() || qr.isBlank()) {
            return response(Response.Status.BAD_REQUEST, error("BAD_REQUEST"))
        }
        var result = JSONObject()
        database.runInTransaction {
            val settings = dao.settings()
            if (settings?.ticketPublicKey.isNullOrBlank()) {
                result = error("NOT_READY")
                return@runInTransaction
            }
            val verified = TicketQr.verify(qr, settings!!.eventCode, settings.ticketPublicKey!!)
            if (verified !is QrVerification.Valid) {
                result = error("BAD_REQUEST")
                return@runInTransaction
            }
            val payload = verified.ticket
            val existing = dao.scan(scanId)
            if (existing != null) {
                if (existing.ticketRef != payload.ticketId || existing.direction != direction) {
                    result = error("BAD_REQUEST")
                } else {
                    result = scanReply(existing, dao.ticket(existing.ticketId ?: payload.ticketId), true)
                }
                return@runInTransaction
            }

            val ticket = dao.ticket(payload.ticketId)
            if (ticket == null || payload.codeVersion > ticket.codeVersion) {
                recordNotSynced(scanId, payload.ticketId)
                result = JSONObject()
                    .put("ok", true)
                    .put("scan_id", scanId)
                    .put("accepted", false)
                    .put("reason", "NOT_SYNCED")
                return@runInTransaction
            }

            val now = Instant.now()
            val decision = GateLogic.decide(
                ticket = ticket.toCoreTicket(),
                codeVersion = payload.codeVersion,
                direction = direction,
                maxEntries = settings.maxEntries,
                exitScanning = settings.exitScanning
            )
            val scan = GateScanEntity(
                scanId = scanId,
                ticketId = ticket.id,
                ticketRef = ticket.id,
                codeVersion = payload.codeVersion,
                direction = direction,
                accepted = decision.accepted,
                reason = decision.reason,
                source = "HOST",
                staffId = auth.id,
                deviceId = deviceId,
                scannedAt = now.toString(),
                receivedAt = now.toString(),
                updatedAt = now.toString(),
                isConflict = false,
                voided = false,
                synced = false
            )
            dao.saveScan(scan)
            recompute(ticket, settings)
            result = scanReply(scan, dao.ticket(ticket.id), false)
        }
        if (result.optBoolean("ok") && result.optString("reason") != "NOT_SYNCED") {
            schedulePostScanSync()
        }
        return response(Response.Status.OK, result)
    }

    private fun syncOffline(body: JSONObject, authorization: String?): Response {
        val auth = authenticatedStaff(authorization)
            ?: return response(Response.Status.UNAUTHORIZED, error("AUTH"))
        val scans = body.optJSONArray("scans") ?: return response(Response.Status.BAD_REQUEST, error("BAD_REQUEST"))
        if (scans.length() > MAX_OFFLINE_BATCH) {
            return response(Response.Status.BAD_REQUEST, error("TOO_MANY"))
        }
        val rejected = JSONArray()
        val now = Instant.now()
        var merged = 0
        database.runInTransaction {
            val settings = dao.settings()
            if (settings?.ticketPublicKey.isNullOrBlank()) {
                return@runInTransaction
            }
            val touchedTickets = mutableSetOf<String>()
            for (index in 0 until scans.length()) {
                val item = scans.optJSONObject(index)
                if (item == null) {
                    rejected.put("row:$index")
                    continue
                }
                val scanId = item.optString("scan_id")
                val direction = item.optString("direction")
                val qr = item.optString("qr")
                val deviceId = item.optString("device_id")
                val scannedAt = item.optString("scanned_at")
                val payload = (TicketQr.verify(qr, settings!!.eventCode, settings.ticketPublicKey!!)
                    as? QrVerification.Valid)?.ticket
                if (!isUuid(scanId) || direction !in setOf("IN", "OUT") || deviceId.isBlank() ||
                    payload == null || payload.ticketId != item.optString("ticket_ref") ||
                    payload.codeVersion != item.optInt("code_version") ||
                    runCatching { Instant.parse(scannedAt) }.isFailure
                ) {
                    rejected.put(scanId.ifBlank { "row:$index" })
                    continue
                }
                val existing = dao.scan(scanId)
                if (existing != null &&
                    (existing.ticketRef != payload.ticketId || existing.direction != direction)
                ) {
                    rejected.put(scanId)
                    continue
                }
                val incomingAccepted = item.optBoolean("accepted")
                val incomingVoided = item.optBoolean("voided")
                val current = existing
                val accepted = current?.accepted == true || incomingAccepted
                val useIncoming = current == null || (!current.accepted && incomingAccepted)
                val scan = GateScanEntity(
                    scanId = scanId,
                    ticketId = dao.ticket(payload.ticketId)?.id,
                    ticketRef = payload.ticketId,
                    codeVersion = payload.codeVersion,
                    direction = direction,
                    accepted = accepted,
                    reason = if (useIncoming) item.optString("reason") else current!!.reason,
                    source = if (useIncoming) "GUARD_OFFLINE" else current!!.source,
                    staffId = auth.id,
                    deviceId = deviceId,
                    scannedAt = current?.scannedAt ?: scannedAt,
                    receivedAt = current?.receivedAt ?: now.toString(),
                    updatedAt = now.toString(),
                    isConflict = current?.isConflict == true,
                    voided = current?.voided == true || incomingVoided,
                    synced = false
                )
                dao.saveScan(scan)
                dao.ticket(payload.ticketId)?.let { touchedTickets += it.id }
                merged += 1
            }
            touchedTickets.forEach { id ->
                dao.ticket(id)?.let { ticket -> dao.settings()?.let { settingsValue -> recompute(ticket, settingsValue) } }
            }
        }
        return response(
            Response.Status.OK,
            JSONObject()
                .put("ok", true)
                .put("merged", merged)
                .put("rejected", rejected)
        )
    }

    private fun authenticatedStaff(authorization: String?): GateStaffEntity? {
        val token = authorization?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
            ?.substringAfter(' ')
            ?.takeIf { it.length in 32..256 }
            ?: return null
        val session = dao.session(sha256(token)) ?: return null
        if (!runCatching { Instant.parse(session.expiresAt).isAfter(Instant.now()) }.getOrDefault(false)) {
            return null
        }
        return dao.staff(session.staffId)?.takeIf { it.active }
    }

    private fun rosterStatus(): Response {
        val settings = dao.settings() ?: return response(Response.Status.SERVICE_UNAVAILABLE, error("NOT_READY"))
        val tickets = dao.tickets().map { it.toCoreTicket() }
        return response(
            Response.Status.OK,
            JSONObject()
                .put("roster_rev", settings.rosterRevision)
                .put("roster_hash", GateLogic.rosterHash(tickets))
                .put("count", tickets.size)
        )
    }

    private fun roster(session: IHTTPSession): Response {
        if (authenticatedStaff(session.headers["authorization"]) == null) {
            return response(Response.Status.UNAUTHORIZED, error("AUTH"))
        }
        val settings = dao.settings() ?: return response(Response.Status.SERVICE_UNAVAILABLE, error("NOT_READY"))
        val tickets = dao.tickets()
        val ticketArray = JSONArray()
        tickets.forEach { ticket ->
            ticketArray.put(
                JSONObject()
                    .put("id", ticket.id)
                    .put("ticket_no", ticket.ticketNo)
                    .put("code_version", ticket.codeVersion)
                    .put("status", ticket.status)
                    .put("status_changed_at", ticket.statusChangedAt)
                    .put("class_code", ticket.classCode)
                    .put("class_name", ticket.className)
                    .put("roll_no", ticket.rollNo)
                    .put("name", ticket.name)
                    .put("entry_count", ticket.entryCount)
                    .put("is_inside", ticket.inside)
                    .put("first_entry_at", ticket.firstEntryAt)
            )
        }
        return response(
            Response.Status.OK,
            JSONObject()
                .put("ok", true)
                .put("settings", settingsJson(settings))
                .put("roster_rev", settings.rosterRevision)
                .put("roster_hash", GateLogic.rosterHash(tickets.map { it.toCoreTicket() }))
                .put("server_time", Instant.now().toString())
                .put("tickets", ticketArray)
        )
    }

    private fun recompute(ticket: GateTicketEntity, settings: GateSettingsEntity) {
        val coreTicket = ticket.toCoreTicket()
        val scans = dao.scansForTicket(ticket.id).map { it.toCoreScan() }
        val liveFrom = settings.liveFrom?.let { runCatching { Instant.parse(it) }.getOrNull() }
        val counters = GateLogic.recompute(coreTicket, scans, liveFrom, settings.exitScanning, settings.maxEntries)
        val conflictIds = counters.conflictScanIds
        scans.forEach { scan ->
            val conflict = scan.scanId in conflictIds
            val stored = dao.scan(scan.scanId) ?: return@forEach
            if (stored.isConflict != conflict) dao.saveScan(stored.copy(isConflict = conflict, updatedAt = Instant.now().toString()))
        }
        dao.saveTicket(
            ticket.copy(
                entryCount = counters.entryCount,
                inside = counters.inside,
                firstEntryAt = counters.firstEntryAt?.toString()
            )
        )
    }

    private fun recordNotSynced(scanId: String, ticketId: String) {
        val message = "Valid QR references a ticket or code version missing from this host ($ticketId; $scanId)"
        if (dao.alerts().none { it.kind == "NOT_SYNCED" && it.message == message }) {
            dao.addAlert(GateAlertEntity(kind = "NOT_SYNCED", message = message, createdAt = Instant.now().toString()))
        }
    }

    private fun scanReply(scan: GateScanEntity, ticket: GateTicketEntity?, replay: Boolean): JSONObject =
        JSONObject()
            .put("ok", true)
            .put("replay", replay)
            .put("scan_id", scan.scanId)
            .put("accepted", scan.accepted)
            .put("reason", scan.reason)
            .put("direction", scan.direction)
            .put("is_conflict", scan.isConflict)
            .put("ticket_no", ticket?.ticketNo ?: JSONObject.NULL)
            .put("name", ticket?.name ?: JSONObject.NULL)
            .put("roll_no", ticket?.rollNo ?: JSONObject.NULL)
            .put("class_name", ticket?.className ?: JSONObject.NULL)
            .put("entry_count", ticket?.entryCount ?: 0)
            .put("is_inside", ticket?.inside ?: false)
            .put("first_entry_at", ticket?.firstEntryAt ?: JSONObject.NULL)
            .put(
                "first_entry_gate",
                ticket?.let { firstEntryGate(it.id) } ?: JSONObject.NULL
            )

    private fun firstEntryGate(ticketId: String): String? =
        dao.settings()?.liveFrom?.let { runCatching { Instant.parse(it) }.getOrNull() }.let { liveFrom ->
        dao.scansForTicket(ticketId)
            .firstOrNull {
                it.accepted && !it.voided && it.direction == "IN" &&
                    (liveFrom == null || !Instant.parse(it.scannedAt).isBefore(liveFrom))
            }
            ?.staffId
            ?.let(dao::staff)
            ?.gateName
        }

    private fun settingsJson(settings: GateSettingsEntity?): JSONObject {
        if (settings == null) return JSONObject()
        return JSONObject()
            .put("event_code", settings.eventCode)
            .put("ticket_public_key", settings.ticketPublicKey)
            .put("max_entries", settings.maxEntries)
            .put("exit_scanning", settings.exitScanning)
            .put("allow_offline_admit", settings.allowOfflineAdmit)
            .put("override_hash", settings.overrideHash)
            .put("live_from", settings.liveFrom)
            .put("roster_rev", settings.rosterRevision)
            .put("roster_hash", settings.rosterHash)
    }

    private fun readJson(session: IHTTPSession): JSONObject {
        val contentLength = session.headers["content-length"]?.toLongOrNull() ?: 0L
        if (contentLength !in 1..MAX_REQUEST_BYTES.toLong()) throw IllegalArgumentException("BAD_REQUEST")
        val files = HashMap<String, String>()
        session.parseBody(files)
        val body = files["postData"] ?: throw IllegalArgumentException("BAD_REQUEST")
        return JSONObject(body)
    }

    private fun error(code: String): JSONObject = JSONObject().put("ok", false).put("error", code)

    private fun response(status: Response.Status, value: JSONObject): Response =
        newFixedLengthResponse(status, JSON_MIME_TYPE, value.toString()).apply {
            addHeader("Cache-Control", "no-store")
        }

    private fun localAddresses(): String =
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .flatMap { network -> network.inetAddresses.toList().map { network.name to it } }
            .filter { (_, address) ->
                address is Inet4Address && !address.isLoopbackAddress && !address.isLinkLocalAddress
            }
            .sortedBy { (name, _) -> if (name.startsWith("wlan") || name.contains("ap")) 0 else 1 }
            .joinToString("\n") { (name, address) -> "$name: ${address.hostAddress}" }
            .ifEmpty { "No local IPv4 address found; enable the hotspot." }

    private fun GateTicketEntity.toCoreTicket() = Ticket(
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
        firstEntryAt = firstEntryAt?.let { runCatching { Instant.parse(it) }.getOrNull() }
    )

    private fun GateScanEntity.toCoreScan() = com.tickin.core.Scan(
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

    private fun isUuid(value: String): Boolean = runCatching { UUID.fromString(value) }.isSuccess

    private fun newToken(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun schedulePostScanSync() {
        if (!SupabaseSync.hasSavedSession(context)) return
        Thread({
            try {
                Thread.sleep(1_000)
                SupabaseSync.sync(context, "", "")
            } catch (_: Exception) {
                // The 5-second host loop and manual Sync now retain retry responsibility.
            }
        }, "tickin-post-scan-sync").apply {
            isDaemon = true
            start()
        }
    }

    private companion object {
        const val PORT = 8080
        const val PROTOCOL_VERSION = 1
        const val MAX_FAILED_LOGINS = 5
        const val LOCK_SECONDS = 5 * 60
        const val MAX_OFFLINE_BATCH = 500
        const val MAX_REQUEST_BYTES = 1_000_000
        const val SOCKET_READ_TIMEOUT_MS = 2_000
        const val JSON_MIME_TYPE = "application/json; charset=utf-8"
        const val TAG = "TickinHost"
    }
}
