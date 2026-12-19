package com.tickin.host

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.tickin.core.GateLogic
import com.tickin.core.Ticket
import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.time.Instant
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.HttpsURLConnection

data class HostSyncResult(
    val syncedAt: String,
    val serverTime: String,
    val rosterRevision: Long,
    val rosterHash: String,
    val ticketCount: Int,
    val scanCount: Int,
    val staffCount: Int
)

private class SupabaseRequestException(val status: Int, detail: String) :
    IllegalStateException("Supabase request failed ($status): ${detail.take(300)}")

object SupabaseSync {
    private const val TOKEN_PREFERENCES = "supabase_auth"
    private const val TOKEN_KEY = "refresh_token"
    private const val KEY_ALIAS = "tickin-host-supabase-refresh-v1"
    private const val GCM_IV_BYTES = 12
    private const val PUSH_BATCH_SIZE = 500

    fun hasSavedSession(context: Context): Boolean =
        context.getSharedPreferences(TOKEN_PREFERENCES, Context.MODE_PRIVATE).contains(TOKEN_KEY)

    fun signOut(context: Context) {
        context.getSharedPreferences(TOKEN_PREFERENCES, Context.MODE_PRIVATE)
            .edit()
            .remove(TOKEN_KEY)
            .apply()
    }

    @Synchronized
    fun sync(context: Context, email: String, password: String): HostSyncResult {
        if (!BuildConfig.SUPABASE_URL.startsWith("https://") ||
            BuildConfig.SUPABASE_PUBLISHABLE_KEY.isBlank()
        ) {
            throw IllegalStateException(
                "Supabase is not configured in this build. Set TICKIN_SUPABASE_URL and " +
                    "TICKIN_SUPABASE_PUBLISHABLE_KEY, then rebuild."
            )
        }

        val accessToken = authenticate(context, email.trim(), password).getString("access_token")
        val database = HostSyncDatabase.get(context)
        val dao = database.gateDao()
        val localSettings = dao.settings()
        val settingsJson = localSettings?.let {
            JSONObject()
                .put("max_entries", it.maxEntries)
                .put("exit_scanning", it.exitScanning)
                .put("allow_offline_admit", it.allowOfflineAdmit)
                .put("override_hash", it.overrideHash ?: JSONObject.NULL)
                .put("live_from", it.liveFrom ?: JSONObject.NULL)
                .put("updated_at", it.updatedAt)
        } ?: JSONObject.NULL
        val localStatuses = JSONArray().apply {
            dao.tickets().forEach { ticket ->
                put(JSONObject()
                    .put("id", ticket.id)
                    .put("status", ticket.status)
                    .put("changed_at", ticket.statusChangedAt))
            }
        }
        val initialPush = postRpc(
            "admin_push",
            JSONObject()
                .put("p_staff", JSONArray())
                .put("p_scans", JSONArray())
                .put("p_settings", settingsJson)
                .put("p_status", localStatuses),
            accessToken
        )
        if (!initialPush.optBoolean("ok")) {
            throw IllegalStateException("Supabase did not accept the host's settings/status changes.")
        }
        val initialRejected = initialPush.optJSONArray("rejected") ?: JSONArray()
        for (index in 0 until initialRejected.length()) {
            dao.addAlert(
                GateAlertEntity(
                    kind = "CLOUD_REJECTED",
                    message = "Supabase rejected scan ${initialRejected.optString(index)}",
                    createdAt = Instant.now().toString()
                )
            )
        }
        var pendingStaff = dao.pendingStaff(PUSH_BATCH_SIZE)
        while (pendingStaff.isNotEmpty()) {
            val pushed = postRpc(
                "admin_push",
                JSONObject()
                    .put("p_staff", JSONArray().apply { pendingStaff.forEach { put(it.toCloudJson()) } })
                    .put("p_scans", JSONArray())
                    .put("p_settings", settingsJson)
                    .put("p_status", localStatuses),
                accessToken
            )
            if (!pushed.optBoolean("ok")) {
                throw IllegalStateException("Supabase did not accept the host's pending staff changes.")
            }
            val errors = pushed.optJSONArray("staff_errors") ?: JSONArray()
            val failedUsernames = (0 until errors.length()).map { errors.optString(it) }.toSet()
            for (username in failedUsernames) {
                dao.addAlert(
                    GateAlertEntity(
                        kind = "STAFF_SYNC_ERROR",
                        message = "Supabase rejected staff $username",
                        createdAt = Instant.now().toString()
                    )
                )
            }
            dao.markStaffSynced(pendingStaff.filter { it.username !in failedUsernames }.map { it.id })
            if (failedUsernames.isNotEmpty()) break
            pendingStaff = dao.pendingStaff(PUSH_BATCH_SIZE)
        }

        var pending = dao.pendingScans(PUSH_BATCH_SIZE)
        while (pending.isNotEmpty()) {
            val pushed = postRpc(
                "admin_push",
                JSONObject()
                    .put("p_staff", JSONArray())
                    .put("p_scans", JSONArray().apply { pending.forEach { put(it.toCloudJson()) } })
                    .put("p_settings", settingsJson)
                    .put("p_status", localStatuses),
                accessToken
            )
            if (!pushed.optBoolean("ok")) {
                throw IllegalStateException("Supabase did not accept the host's pending scans.")
            }
            val rejected = pushed.optJSONArray("rejected") ?: JSONArray()
            for (index in 0 until rejected.length()) {
                dao.addAlert(
                    GateAlertEntity(
                        kind = "CLOUD_REJECTED",
                        message = "Supabase rejected scan ${rejected.optString(index)}",
                        createdAt = Instant.now().toString()
                    )
                )
            }
            val staffErrors = pushed.optJSONArray("staff_errors") ?: JSONArray()
            for (index in 0 until staffErrors.length()) {
                dao.addAlert(
                    GateAlertEntity(
                        kind = "STAFF_SYNC_ERROR",
                        message = "Supabase rejected staff ${staffErrors.optString(index)}",
                        createdAt = Instant.now().toString()
                    )
                )
            }
            dao.markScansSynced(pending.map { it.scanId })
            pending = dao.pendingScans(PUSH_BATCH_SIZE)
        }

        val currentHash = GateLogic.rosterHash(dao.tickets().map { it.toCoreTicket() })

        val pulled = postRpc(
            "admin_pull",
            JSONObject()
                .put("p_since", JSONObject.NULL)
                .put("p_roster_hash", currentHash),
            accessToken
        )
        val settings = pulled.optJSONObject("settings")
            ?: throw IllegalStateException("Supabase response is missing settings.")
        val roster = pulled.optJSONObject("roster")
        val rosterHash = pulled.optString("roster_hash")
        val rosterRevision = pulled.optLong("roster_rev", -1)
        if (rosterHash.isBlank() || rosterRevision < 0) {
            throw IllegalStateException("Supabase roster metadata is incomplete.")
        }

        val cloudTickets = if (roster != null) {
            val tickets = roster.optJSONArray("tickets")
                ?: throw IllegalStateException("Supabase roster is missing its tickets.")
            val parsed = tickets.toTicketList()
            val computedHash = GateLogic.rosterHash(parsed)
            if (!rosterHash.equals(computedHash, ignoreCase = true)) {
                throw IllegalStateException("Roster hash verification failed; local data was not updated.")
            }
            parsed
        } else {
            dao.tickets().map { it.toCoreTicket() }
        }

        val scans = pulled.optJSONArray("scans")
            ?: throw IllegalStateException("Supabase response is missing scans.")
        val staff = pulled.optJSONArray("staff")
            ?: throw IllegalStateException("Supabase response is missing staff.")
        val syncedAt = Instant.now().toString()
        val serverTime = pulled.optString("server_time")
        if (serverTime.isBlank()) {
            throw IllegalStateException("Supabase response is missing its server time.")
        }
        val result = HostSyncResult(
            syncedAt = syncedAt,
            serverTime = serverTime,
            rosterRevision = rosterRevision,
            rosterHash = rosterHash,
            ticketCount = cloudTickets.size,
            scanCount = scans.length(),
            staffCount = staff.length()
        )
        val cloudStatusTimes = roster?.optJSONArray("tickets")?.let { rosterTickets ->
            (0 until rosterTickets.length()).associate { index ->
                val ticket = rosterTickets.getJSONObject(index)
                ticket.getString("id") to ticket.optString("status_changed_at", Instant.EPOCH.toString())
            }
        }.orEmpty()

        database.runInTransaction {
            val changedTickets = cloudTickets.map { cloudTicket ->
                val old = dao.ticket(cloudTicket.id)
                val cloudAtText = cloudStatusTimes[cloudTicket.id] ?: Instant.EPOCH.toString()
                val cloudAt = runCatching { Instant.parse(cloudAtText) }.getOrElse { Instant.EPOCH }
                if (old == null) {
                    cloudTicket.toEntity(statusChangedAt = cloudAtText)
                } else {
                    val oldAt = runCatching { Instant.parse(old.statusChangedAt) }.getOrElse { Instant.EPOCH }
                    if (oldAt.isAfter(cloudAt)) {
                        cloudTicket.copy(status = old.status).toEntity(statusChangedAt = old.statusChangedAt)
                    } else {
                        cloudTicket.toEntity(statusChangedAt = cloudAtText)
                    }
                }
            }
            if (roster != null) dao.clearTickets()
            dao.saveTickets(changedTickets)

            val gateSettings = settings.toGateSettings(rosterRevision, rosterHash)
            dao.saveSettings(gateSettings)
            val unsyncedUsernames = dao.pendingStaff(10_000).associate { it.username to it.id }
            val cloudStaff = (0 until staff.length())
                .map { staff.getJSONObject(it).toGateStaff() }
                .filter { remote ->
                    val localId = unsyncedUsernames[remote.username]
                    localId == null || localId == remote.id
                }
            dao.saveStaff(cloudStaff)
            for (index in 0 until scans.length()) {
                val cloudScan = scans.getJSONObject(index).toGateScan()
                val old = dao.scan(cloudScan.scanId)
                val merged = if (old == null) {
                    cloudScan
                } else {
                    val acceptedFromCloud = !old.accepted && cloudScan.accepted
                    (if (acceptedFromCloud) cloudScan else old).copy(
                        accepted = old.accepted || cloudScan.accepted,
                        voided = old.voided || cloudScan.voided,
                        isConflict = old.isConflict || cloudScan.isConflict,
                        synced = true,
                        updatedAt = cloudScan.updatedAt
                    )
                }
                dao.saveScan(merged.copy(synced = true))
            }
            dao.tickets().forEach { ticket ->
                val coreTicket = ticket.toCoreTicket()
                val coreScans = dao.scansForTicket(ticket.id).map { it.toCoreScan() }
                val counters = GateLogic.recompute(
                    coreTicket,
                    coreScans,
                    gateSettings.liveFrom?.let { Instant.parse(it) },
                    gateSettings.exitScanning,
                    gateSettings.maxEntries
                )
                dao.saveTicket(
                    ticket.copy(
                        entryCount = counters.entryCount,
                        inside = counters.inside,
                        firstEntryAt = counters.firstEntryAt?.toString()
                    )
                )
                coreScans.forEach { scan ->
                    val stored = dao.scan(scan.scanId) ?: return@forEach
                    val conflict = scan.scanId in counters.conflictScanIds
                    if (stored.isConflict != conflict) dao.saveScan(stored.copy(isConflict = conflict))
                }
            }
            database.snapshotDao().save(
                CloudSyncSnapshot(
                    syncedAt = result.syncedAt,
                    serverTime = result.serverTime,
                    rosterRevision = result.rosterRevision,
                    rosterHash = result.rosterHash,
                    ticketCount = result.ticketCount,
                    scanCount = result.scanCount,
                    staffCount = result.staffCount,
                    responseJson = pulled.toString()
                )
            )
        }
        return result
    }

    fun toResult(snapshot: CloudSyncSnapshot): HostSyncResult =
        HostSyncResult(
            syncedAt = snapshot.syncedAt,
            serverTime = snapshot.serverTime,
            rosterRevision = snapshot.rosterRevision,
            rosterHash = snapshot.rosterHash,
            ticketCount = snapshot.ticketCount,
            scanCount = snapshot.scanCount,
            staffCount = snapshot.staffCount
        )

    private fun JSONArray.toTicketList(): List<Ticket> =
        (0 until length()).map { index ->
            val item = getJSONObject(index)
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
                firstEntryAt = item.optString("first_entry_at").takeIf { it.isNotBlank() && it != "null" }
                    ?.let(Instant::parse)
            )
        }

    private fun Ticket.toEntity(statusChangedAt: String = Instant.EPOCH.toString()) =
        GateTicketEntity(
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
        firstEntryAt = firstEntryAt?.let(Instant::parse)
    )

    private fun JSONObject.toGateSettings(rosterRevision: Long, rosterHash: String) =
        GateSettingsEntity(
            eventCode = getString("event_code"),
            ticketPublicKey = nullableString("ticket_public_key"),
            maxEntries = optInt("max_entries", 1),
            exitScanning = optBoolean("exit_scanning", false),
            allowOfflineAdmit = optBoolean("allow_offline_admit", false),
            overrideHash = nullableString("override_hash"),
            liveFrom = nullableString("live_from"),
            rosterRevision = rosterRevision,
            rosterHash = rosterHash,
            updatedAt = optString("updated_at", Instant.now().toString())
        )

    private fun JSONObject.nullableString(name: String): String? =
        opt(name)?.takeUnless { it == JSONObject.NULL }?.toString()?.takeIf { it.isNotBlank() }

    private fun JSONObject.toGateStaff() = GateStaffEntity(
        id = getString("id"),
        username = getString("username"),
        displayName = getString("display_name"),
        gateName = nullableString("gate_name"),
        passwordHash = getString("password_hash"),
        active = optBoolean("active", true),
        failedAttempts = optInt("failed_attempts", 0),
        lockedUntil = nullableString("locked_until"),
        updatedAt = optString("updated_at", Instant.EPOCH.toString()),
        cloudSynced = true
    )

    private fun JSONObject.toGateScan() = GateScanEntity(
        scanId = getString("scan_id"),
        ticketId = nullableString("ticket_id"),
        ticketRef = nullableString("ticket_ref"),
        codeVersion = if (isNull("code_version")) null else optInt("code_version"),
        direction = getString("direction"),
        accepted = optBoolean("accepted"),
        reason = getString("reason"),
        source = getString("source"),
        staffId = nullableString("staff_id"),
        deviceId = nullableString("device_id"),
        scannedAt = getString("scanned_at"),
        receivedAt = optString("received_at", Instant.now().toString()),
        updatedAt = optString("updated_at", Instant.now().toString()),
        isConflict = optBoolean("is_conflict"),
        voided = optBoolean("voided"),
        synced = true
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

    private fun GateScanEntity.toCloudJson(): JSONObject = JSONObject()
        .put("scan_id", scanId)
        .put("ticket_ref", ticketRef)
        .put("code_version", codeVersion)
        .put("direction", direction)
        .put("accepted", accepted)
        .put("reason", reason)
        .put("source", source)
        .put("staff_id", staffId ?: JSONObject.NULL)
        .put("device_id", deviceId ?: JSONObject.NULL)
        .put("scanned_at", scannedAt)
        .put("voided", voided)

    private fun GateStaffEntity.toCloudJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("username", username)
        .put("display_name", displayName)
        .put("gate_name", gateName ?: JSONObject.NULL)
        .put("password_hash", passwordHash)
        .put("active", active)
        .put("updated_at", updatedAt)

    private fun authenticate(context: Context, email: String, password: String): JSONObject {
        val savedRefreshToken = loadRefreshToken(context)
        if (savedRefreshToken != null) {
            try {
                return refreshSession(context, savedRefreshToken)
            } catch (error: SupabaseRequestException) {
                if (error.status !in 400..499) throw error
                signOut(context)
            }
        }

        if (email.isBlank() || password.isBlank()) {
            throw IllegalStateException("Enter the Supabase admin email and password to sign in.")
        }
        val session = postAuth(
            "/auth/v1/token?grant_type=password",
            JSONObject().put("email", email).put("password", password)
        )
        saveRefreshToken(context, session.getString("refresh_token"))
        return session
    }

    private fun refreshSession(context: Context, refreshToken: String): JSONObject {
        val session = postAuth(
            "/auth/v1/token?grant_type=refresh_token",
            JSONObject().put("refresh_token", refreshToken)
        )
        saveRefreshToken(context, session.getString("refresh_token"))
        return session
    }

    private fun postAuth(path: String, body: JSONObject): JSONObject =
        request(path, body, bearerToken = null)

    private fun postRpc(path: String, body: JSONObject, bearerToken: String): JSONObject =
        request("/rest/v1/rpc/$path", body, bearerToken)

    private fun request(path: String, body: JSONObject, bearerToken: String?): JSONObject {
        val connection = URL(BuildConfig.SUPABASE_URL.trimEnd('/') + path)
            .openConnection() as HttpsURLConnection
        connection.requestMethod = "POST"
        connection.connectTimeout = 10_000
        connection.readTimeout = 20_000
        connection.doOutput = true
        connection.setRequestProperty("apikey", BuildConfig.SUPABASE_PUBLISHABLE_KEY)
        if (bearerToken != null) connection.setRequestProperty("Authorization", "Bearer $bearerToken")
        connection.setRequestProperty("Content-Type", "application/json")
        try {
            connection.outputStream.use {
                it.write(body.toString().toByteArray(StandardCharsets.UTF_8))
            }
            val status = connection.responseCode
            val responseStream = if (status in 200..299) connection.inputStream else connection.errorStream
            val responseBody = responseStream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (status !in 200..299) throw SupabaseRequestException(status, responseBody)
            return if (responseBody.isBlank()) JSONObject() else JSONObject(responseBody)
        } finally {
            connection.disconnect()
        }
    }

    private fun loadRefreshToken(context: Context): String? {
        val encoded = context.getSharedPreferences(TOKEN_PREFERENCES, Context.MODE_PRIVATE)
            .getString(TOKEN_KEY, null) ?: return null
        val encrypted = Base64.decode(encoded, Base64.NO_WRAP)
        if (encrypted.size <= GCM_IV_BYTES) {
            throw IllegalStateException("The saved Supabase session is corrupt. Forget it and sign in again.")
        }
        val iv = encrypted.copyOfRange(0, GCM_IV_BYTES)
        val ciphertext = encrypted.copyOfRange(GCM_IV_BYTES, encrypted.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, encryptionKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8)
    }

    private fun saveRefreshToken(context: Context, refreshToken: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, encryptionKey())
        val ciphertext = cipher.doFinal(refreshToken.toByteArray(StandardCharsets.UTF_8))
        val encrypted = cipher.iv + ciphertext
        val encoded = Base64.encodeToString(encrypted, Base64.NO_WRAP)
        context.getSharedPreferences(TOKEN_PREFERENCES, Context.MODE_PRIVATE)
            .edit()
            .putString(TOKEN_KEY, encoded)
            .apply()
    }

    private fun encryptionKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null)
        if (existing != null) {
            return existing as? SecretKey ?: throw IllegalStateException("Stored host encryption key is invalid.")
        }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }
}
