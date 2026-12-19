package com.tickin.host

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.ColumnInfo
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Entity(tableName = "cloud_sync_snapshot")
data class CloudSyncSnapshot(
    @PrimaryKey val id: Int = 1,
    val syncedAt: String,
    val serverTime: String,
    val rosterRevision: Long,
    val rosterHash: String,
    val ticketCount: Int,
    val scanCount: Int,
    val staffCount: Int,
    val responseJson: String
)

@Entity(tableName = "gate_settings")
data class GateSettingsEntity(
    @PrimaryKey val id: Int = 1,
    val eventCode: String,
    val ticketPublicKey: String?,
    val maxEntries: Int,
    val exitScanning: Boolean,
    val allowOfflineAdmit: Boolean,
    val overrideHash: String?,
    val liveFrom: String?,
    val rosterRevision: Long,
    val rosterHash: String,
    val updatedAt: String
)

@Entity(tableName = "gate_tickets", indices = [Index(value = ["ticketNo"], unique = true)])
data class GateTicketEntity(
    @PrimaryKey val id: String,
    val ticketNo: Int,
    val codeVersion: Int,
    val status: String,
    val statusChangedAt: String,
    val classCode: String,
    val className: String,
    val rollNo: String,
    val name: String,
    val entryCount: Int = 0,
    val inside: Boolean = false,
    val firstEntryAt: String? = null
)

@Entity(tableName = "gate_staff", indices = [Index(value = ["username"], unique = true)])
data class GateStaffEntity(
    @PrimaryKey val id: String,
    val username: String,
    val displayName: String,
    val gateName: String?,
    val passwordHash: String,
    val active: Boolean,
    val failedAttempts: Int,
    val lockedUntil: String?,
    val updatedAt: String,
    @ColumnInfo(defaultValue = "1") val cloudSynced: Boolean = true
)

@Entity(tableName = "gate_sessions", indices = [Index(value = ["staffId"])])
data class GateSessionEntity(
    @PrimaryKey val tokenHash: String,
    val staffId: String,
    val deviceId: String,
    val expiresAt: String
)

@Entity(
    tableName = "gate_scans",
    indices = [Index(value = ["ticketId", "scannedAt"]), Index(value = ["synced"])]
)
data class GateScanEntity(
    @PrimaryKey val scanId: String,
    val ticketId: String?,
    val ticketRef: String?,
    val codeVersion: Int?,
    val direction: String,
    val accepted: Boolean,
    val reason: String,
    val source: String,
    val staffId: String?,
    val deviceId: String?,
    val scannedAt: String,
    val receivedAt: String,
    val updatedAt: String,
    val isConflict: Boolean,
    val voided: Boolean,
    val synced: Boolean
)

@Entity(tableName = "gate_alerts")
data class GateAlertEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val kind: String,
    val message: String,
    val createdAt: String,
    val resolved: Boolean = false
)

@Dao
interface CloudSyncSnapshotDao {
    @Query("SELECT * FROM cloud_sync_snapshot WHERE id = 1")
    fun get(): CloudSyncSnapshot?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun save(snapshot: CloudSyncSnapshot)
}

@Dao
interface HostGateDao {
    @Query("SELECT * FROM gate_settings WHERE id = 1")
    fun settings(): GateSettingsEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun saveSettings(settings: GateSettingsEntity)

    @Query("SELECT * FROM gate_tickets WHERE id = :id")
    fun ticket(id: String): GateTicketEntity?

    @Query("SELECT * FROM gate_tickets ORDER BY ticketNo")
    fun tickets(): List<GateTicketEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun saveTicket(ticket: GateTicketEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun saveTickets(tickets: List<GateTicketEntity>)

    @Query("DELETE FROM gate_tickets")
    fun clearTickets()

    @Query("SELECT * FROM gate_staff WHERE username = :username COLLATE NOCASE LIMIT 1")
    fun staffByUsername(username: String): GateStaffEntity?

    @Query("SELECT * FROM gate_staff WHERE id = :id")
    fun staff(id: String): GateStaffEntity?

    @Query("SELECT * FROM gate_staff ORDER BY username")
    fun staffMembers(): List<GateStaffEntity>

    @Query("SELECT * FROM gate_staff WHERE cloudSynced = 0 ORDER BY updatedAt LIMIT :limit")
    fun pendingStaff(limit: Int): List<GateStaffEntity>

    @Query("UPDATE gate_staff SET cloudSynced = 1 WHERE id IN (:staffIds)")
    fun markStaffSynced(staffIds: List<String>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun saveStaff(staff: GateStaffEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun saveStaff(staff: List<GateStaffEntity>)

    @Query("UPDATE gate_staff SET failedAttempts = :attempts, lockedUntil = :lockedUntil WHERE id = :id")
    fun setLoginFailure(id: String, attempts: Int, lockedUntil: String?)

    @Query("UPDATE gate_staff SET failedAttempts = 0, lockedUntil = NULL WHERE id = :id")
    fun resetLoginFailures(id: String)

    @Query("UPDATE gate_staff SET active = 0 WHERE id = :id")
    fun disableStaff(id: String)

    @Query("DELETE FROM gate_sessions WHERE staffId = :staffId")
    fun deleteSessionsForStaff(staffId: String)

    @Query("SELECT * FROM gate_sessions WHERE tokenHash = :tokenHash")
    fun session(tokenHash: String): GateSessionEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun saveSession(session: GateSessionEntity)

    @Query("SELECT * FROM gate_scans WHERE scanId = :scanId")
    fun scan(scanId: String): GateScanEntity?

    @Query("SELECT * FROM gate_scans WHERE ticketId = :ticketId ORDER BY scannedAt, scanId")
    fun scansForTicket(ticketId: String): List<GateScanEntity>

    @Query("SELECT * FROM gate_scans ORDER BY scannedAt, scanId")
    fun scans(): List<GateScanEntity>

    @Query("SELECT * FROM gate_scans WHERE synced = 0 ORDER BY scannedAt, scanId LIMIT :limit")
    fun pendingScans(limit: Int): List<GateScanEntity>

    @Query("SELECT * FROM gate_scans ORDER BY scannedAt DESC LIMIT :limit")
    fun recentScans(limit: Int): List<GateScanEntity>

    @Query("SELECT * FROM gate_scans WHERE ticketRef = :ticketRef OR ticketId = :ticketId ORDER BY scannedAt DESC")
    fun scansByTicket(ticketRef: String, ticketId: String): List<GateScanEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertScan(scan: GateScanEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun saveScan(scan: GateScanEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun saveScans(scans: List<GateScanEntity>)

    @Query("UPDATE gate_scans SET synced = 1 WHERE scanId IN (:scanIds)")
    fun markScansSynced(scanIds: List<String>)

    @Query("SELECT COUNT(*) FROM gate_scans WHERE synced = 0")
    fun pendingScanCount(): Int

    @Insert
    fun addAlert(alert: GateAlertEntity)

    @Query("SELECT * FROM gate_alerts WHERE resolved = 0 ORDER BY createdAt DESC")
    fun alerts(): List<GateAlertEntity>

    @Query("SELECT * FROM gate_alerts ORDER BY createdAt DESC LIMIT :limit")
    fun alertHistory(limit: Int): List<GateAlertEntity>

    @Query("UPDATE gate_alerts SET resolved = 1 WHERE id = :id")
    fun resolveAlert(id: Long)
}

@Database(
    entities = [
        CloudSyncSnapshot::class,
        GateSettingsEntity::class,
        GateTicketEntity::class,
        GateStaffEntity::class,
        GateSessionEntity::class,
        GateScanEntity::class,
        GateAlertEntity::class
    ],
    version = 3,
    exportSchema = false
)
abstract class HostSyncDatabase : RoomDatabase() {
    abstract fun snapshotDao(): CloudSyncSnapshotDao
    abstract fun gateDao(): HostGateDao

    companion object {
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS gate_settings (" +
                        "id INTEGER NOT NULL PRIMARY KEY, eventCode TEXT NOT NULL, ticketPublicKey TEXT, " +
                        "maxEntries INTEGER NOT NULL, exitScanning INTEGER NOT NULL, " +
                        "allowOfflineAdmit INTEGER NOT NULL, overrideHash TEXT, liveFrom TEXT, " +
                        "rosterRevision INTEGER NOT NULL, rosterHash TEXT NOT NULL, updatedAt TEXT NOT NULL)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS gate_tickets (" +
                        "id TEXT NOT NULL PRIMARY KEY, ticketNo INTEGER NOT NULL, codeVersion INTEGER NOT NULL, " +
                        "status TEXT NOT NULL, statusChangedAt TEXT NOT NULL, classCode TEXT NOT NULL, " +
                        "className TEXT NOT NULL, rollNo TEXT NOT NULL, name TEXT NOT NULL, " +
                        "entryCount INTEGER NOT NULL, inside INTEGER NOT NULL, firstEntryAt TEXT)"
                )
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_gate_tickets_ticketNo ON gate_tickets(ticketNo)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS gate_staff (" +
                        "id TEXT NOT NULL PRIMARY KEY, username TEXT NOT NULL, displayName TEXT NOT NULL, " +
                        "gateName TEXT, passwordHash TEXT NOT NULL, active INTEGER NOT NULL, " +
                        "failedAttempts INTEGER NOT NULL, lockedUntil TEXT, updatedAt TEXT NOT NULL)"
                )
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_gate_staff_username ON gate_staff(username)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS gate_sessions (" +
                        "tokenHash TEXT NOT NULL PRIMARY KEY, staffId TEXT NOT NULL, deviceId TEXT NOT NULL, " +
                        "expiresAt TEXT NOT NULL)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_gate_sessions_staffId ON gate_sessions(staffId)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS gate_scans (" +
                        "scanId TEXT NOT NULL PRIMARY KEY, ticketId TEXT, ticketRef TEXT, codeVersion INTEGER, " +
                        "direction TEXT NOT NULL, accepted INTEGER NOT NULL, reason TEXT NOT NULL, " +
                        "source TEXT NOT NULL, staffId TEXT, deviceId TEXT, scannedAt TEXT NOT NULL, " +
                        "receivedAt TEXT NOT NULL, updatedAt TEXT NOT NULL, isConflict INTEGER NOT NULL, " +
                        "voided INTEGER NOT NULL, synced INTEGER NOT NULL)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_gate_scans_ticketId_scannedAt ON gate_scans(ticketId, scannedAt)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_gate_scans_synced ON gate_scans(synced)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS gate_alerts (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, kind TEXT NOT NULL, message TEXT NOT NULL, " +
                        "createdAt TEXT NOT NULL, resolved INTEGER NOT NULL)"
                )
            }
        }
        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE gate_staff ADD COLUMN cloudSynced INTEGER NOT NULL DEFAULT 1")
            }
        }

        @Volatile
        private var instance: HostSyncDatabase? = null

        fun get(context: Context): HostSyncDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    HostSyncDatabase::class.java,
                    "tickin-host-sync.db"
                )
                    .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                    .addMigrations(MIGRATION_1_2)
                    .addMigrations(MIGRATION_2_3)
                    .build()
                    .also { instance = it }
            }
    }
}
