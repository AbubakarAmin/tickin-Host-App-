# Tickin Host App

Android host-side application for the Tickin dinner/event ticketing and gate-entry system.

The host phone is the gate authority. It runs a foreground LAN server that guard phones contact over the event Wi-Fi hotspot, stores the roster and scan history locally in Room, and syncs with Supabase when the phone has internet access.

> **Project status:** Not ready for production admission or distribution. Debug APKs are for development and testing only. Signed release APKs are for controlled rehearsals only until the on-device acceptance tests and a full event rehearsal pass. Do not use the app to admit guests until then.

## Contents

- [How it works](#how-it-works)
- [Features](#features)
- [Project structure](#project-structure)
- [Requirements](#requirements)
- [Supabase setup](#supabase-setup)
- [Build the app](#build-the-app)
- [Release signing](#release-signing)
- [First run and host workflow](#first-run-and-host-workflow)
- [Host LAN API](#host-lan-api)
- [Security notes](#security-notes)
- [Troubleshooting](#troubleshooting)
- [Related repositories](#related-repositories)

## How it works

```text
Laptop ticket tool ──────► Supabase ◄──────────────► Host app (this repo)
 (service role key,        ▲                          └─ foreground LAN server
  Ed25519 private key)     │                          └─ Room database
                           │                          └─ guard accounts
Guard phones ── private event hotspot (LAN HTTP) ──► Host phone
     └─────────────── fallback over HTTPS ──────────► Supabase
```

- The laptop tool imports classes and signs each ticket QR code with an Ed25519 private key. Only the public key is stored in Supabase and delivered to the phones.
- The host app authenticates to Supabase as an admin user listed in `public.admins`.
- Guards log in to the host phone over the event hotspot. The host is the authority for entry decisions.
- Accepted and rejected scans are append-only records. Entry counters are always recomputed from scans rather than synced.
- **Sync now** pushes queued staff, settings, ticket-status changes, and scans, then pulls roster/scans/staff updates from Supabase and verifies the roster hash.

Host-LAN traffic is intentionally plain HTTP on port 8080 for a private event hotspot. Never expose it to an untrusted network. Supabase traffic uses HTTPS.

## Features

### Screens and workflows

- **Overview / dashboard:** entered, inside, and not-arrived counters, per-class summary, guard last-seen and pending counts, unsynced count, last cloud sync, and roster revision/count/hash match status.
- **Ready check:** green/red checklist for admin sign-in, roster/cloud match, guard-login sync, battery exemption, hotspot, running server, automatic time, and battery/power.
- **Guards:** create guard accounts (display name, gate, unique username, password of 8+ characters), reset passwords, disable accounts. Password hashes use bcrypt `$2a$` only. Accounts show as pending until Supabase confirms the sync.
- **Tickets:** search by name, roll number, or ticket number; view history; revoke or restore; undo an entry by voiding it; manually admit a damaged ticket (`source=ADMIN`, same decision rules as normal scans).
- **Alerts:** conflicts, rejected scans/staff rows, `NOT_SYNCED` events, and sync errors.
- **Settings:** `max_entries` (default 1), exit scanning (default off), allow offline admit (default off), supervisor override code (6+ digits, stored as a bcrypt hash), and **Go live** with typed confirmation.
- **Pairing:** generates the guard pairing QR/data containing host ID, port, event code, and the ticket public key.
- **Data and recovery:** **Sync now**, import a signed ADB1 recovery roster bundle, export scans to CSV, and export a recovery snapshot JSON.

### Background service

- Foreground service with type `connectedDevice` and a persistent notification.
- Partial wake lock and high-performance Wi-Fi lock.
- Requests battery-optimization exemption and displays manufacturer autostart guidance.
- `START_STICKY`; reloads local state from Room after a restart.
- The user must turn on the phone hotspot manually; the app warns when it is missing.

### Cloud sync

- Supabase Auth email/password admin login. The refresh session is stored encrypted on the device.
- **Sync now** runs push before pull:
  1. `admin_push` for pending guard accounts, unsynced/changed scans (batched), settings, and ticket-status changes.
  2. `admin_pull` for roster, scans, and staff updates.
  3. Records the last sync time and whether local/cloud roster hashes match.
- Automatic retry while the host service is running (with backoff) and an immediate push after a local scan.
- Roster changes use the shared `roster_hash` fingerprint; mismatched/older signed recovery bundles are rejected.

## Project structure

```text
android/
  build.gradle.kts          Root Gradle plugin versions
  settings.gradle.kts       Includes :core and :host
  gradle.properties
  gradlew, gradlew.bat
  gradle/wrapper/           Gradle wrapper 8.7
  core/                     Shared Kotlin library
    src/main/java/com/tickin/core/
      GateLogic.kt          Roster hash, decision rules, scan merge, counters
      TicketQr.kt           AD1 QR parsing and Ed25519 verification
    src/test/java/com/tickin/core/GateLogicTest.kt
  host/                     Host Android application (com.tickin.host)
    build.gradle.kts
    src/main/AndroidManifest.xml
    src/main/java/com/tickin/host/
      MainActivity.kt       Compose UI and host workflows
      HostService.kt        Foreground service, locks, discovery, sync loop
      HostHttpServer.kt     LAN API server
      HostSyncDatabase.kt   Room entities/DAO for roster, scans, staff, alerts
      SupabaseSync.kt       Admin auth and RPC client
      HostTheme.kt
    src/main/res/           Theme, icons, extraction rules
supabase/
  schema.sql                Shared Supabase schema and RPC functions
```

## Requirements

- Android phone with API 26 (Android 8.0) or newer.
- JDK 17.
- Android SDK platform 35 and build tools (Android Studio or command-line SDK).
- Internet access for Gradle dependency download and initial Supabase sign-in.
- A Supabase project with the schema from `supabase/schema.sql` applied.
- A private Wi-Fi hotspot for host/guard LAN traffic.
- The laptop ticket tool for roster import, signing-key setup, and event settings.

## Supabase setup

1. Create a Supabase project.
2. In **SQL Editor**, run [`supabase/schema.sql`](./supabase/schema.sql). The script is safe to re-run and upgrades a version-1 schema.
3. Under **Authentication**, create the host admin user and disable public sign-ups.
4. Add that user's UUID to `public.admins`:

   ```sql
   insert into public.admins (user_id)
   values ('<AUTH_USER_UUID>')
   on conflict (user_id) do nothing;
   ```

5. From the laptop ticket tool repository, run `python ticket.py init` to create/register the Ed25519 signing public key, and configure the event settings (event name, event code, etc.).
6. Optional: run `python ticket.py portal-key` if the read-only view panel is deployed.

All tables have RLS enabled and are accessed through security-definer RPC functions. Never put the Supabase service-role key or the Ed25519 private key in the APK or this repository.

## Build the app

From the repository root:

```powershell
cd android

$env:JAVA_HOME = "C:\Program Files\Eclipse Adoptium\jdk-17\"
$env:PATH = "$env:JAVA_HOME\bin;$env:PATH"

# Public Supabase build configuration. Use the publishable/anon key only.
$env:TICKIN_SUPABASE_URL = "https://<your-project-ref>.supabase.co"
$env:TICKIN_SUPABASE_PUBLISHABLE_KEY = "<your-publishable-or-anon-key>"

.\gradlew.bat :core:test :host:assembleDebug
```

Debug APK output:

```text
android/host/build/outputs/apk/debug/host-debug.apk
```

The Supabase URL and publishable key can also be supplied as Gradle properties `tickinSupabaseUrl` and `tickinSupabasePublishableKey` (for example, `-PtickinSupabaseUrl=...`). Release builds fail if either value is missing.

Debug builds may be useful for local development, but the app cannot sign in or sync without valid Supabase configuration.

## Release signing

The build reads signing values from `android/release-keystore.properties` when present. Both the keystore and the properties file are git-ignored. Do not commit them.

Example `android/release-keystore.properties`:

```properties
storeFile=tickin-release.jks
storePassword=<strong-store-password>
hostKeyAlias=host
hostKeyPassword=<strong-key-password>
```

Create a keystore and key if needed:

```powershell
keytool -genkeypair -keystore tickin-release.jks -alias host `
  -keyalg RSA -keysize 2048 -validity 10000 -storetype PKCS12
```

Build a signed release APK with the same Supabase environment variables set:

```powershell
cd android
.\gradlew.bat :core:test :host:assembleRelease
```

Output:

```text
android/host/build/outputs/apk/release/host-release.apk
```

Keep the keystore and passwords in a safe place outside git. Losing the keystore prevents distributing updates signed with the same identity.

## First run and host workflow

1. **Prepare the phone**
   - Install the APK.
   - Allow notifications (needed for the foreground service notification on Android 13+).
   - Grant battery-optimization exemption and enable any manufacturer autostart setting shown by the app.
   - Turn on the phone hotspot manually; use a strong, private password.
2. **Sign in as admin**
   - Launch the app and sign in with the Supabase Auth admin account whose UUID is in `public.admins`.
   - The refresh session is kept encrypted on-device for offline operation.
3. **Start the host service**
   - Start the host server from the top bar. Confirm the Ready check is green where expected.
4. **Create guards**
   - In **Guards**, create each guard's account (unique username, display name, gate, password of 8+ characters).
   - Tap **Sync now** when the phone has internet so Supabase receives the accounts. Check that they are marked synced.
5. **Pair guard phones**
   - Open **Pairing** and present or share the pairing QR/data with the guard app.
   - Guard devices can also discover the host automatically on the hotspot or receive the host IPv4 address manually.
6. **Configure the event**
   - Under **Settings**, set `max_entries`, exit scanning, offline-admit behavior, and the supervisor override code.
   - Use **Go live** with the typed confirmation when the rehearsal is finished. Going live hides earlier rehearsal entries; the second use requires `RESET LIVE`.
   - Tap **Sync now** to publish settings.
7. **Run the gate**
   - Guards scan tickets and send decisions to this host.
   - Monitor entries, alerts, guard status, and cloud-sync state.
8. **Close the event**
   - Ensure every guard has `0` pending scans and the host has synced to Supabase.
   - Run the laptop ticket tool's `export` command for backup/archival before and after the event.

### Recovery and standby host

- **Import signed recovery roster:** in **Data and recovery**, select an ADB1 bundle produced by the ticket tool. The host accepts it only if the signature, event code, revision, and roster hash all validate; otherwise the transaction is rejected unchanged.
- **Export recovery snapshot:** creates JSON that can be imported by a standby host or kept as a backup.
- **Standby host:** a second phone can sign in as admin with the same hotspot name/password. It is never promoted automatically. Only after the old host is off should the organiser switch it to host and pull the latest data first.

## Host LAN API

The host serves plain HTTP on port 8080 on the event hotspot:

| Endpoint | Auth | Purpose |
|---|---|---|
| `GET /health` | None | Health check, protocol version, host ID, server time |
| `POST /login` | Guard username/password | Validate guard credentials and create a session |
| `GET /me?pending=n` | Guard token | Return settings/server time and update pending count |
| `POST /scan` | Guard token | Decide a scan and record it |
| `POST /scans/offline` | Guard token | Merge up to 500 pending scans |
| `GET /roster-status` | None | Return roster revision, hash, and count |

Response errors include `AUTH`, `BAD_REQUEST`, `LOCKED`, `INVALID_LOGIN`, and `UPDATE_APP`. Wrong guard passwords lock the login for 5 minutes after 5 failed attempts. Disabling a guard ends existing sessions.

A final server decision is not overridden. The only exception is the host's `NOT_SYNCED` reply: the guard keeps the same `scan_id` and falls back to Supabase.

## Security notes

- **Never commit secrets.** `.gitignore` excludes `.env`, keystores, `*.jks`, `release-keystore.properties`, build outputs, and APKs. Check `git status` before every commit.
- **Keys split:**
  - Host APK: Supabase URL + publishable/anon key only. These are public build configuration.
  - Laptop ticket tool only: Supabase service-role key and Ed25519 signing private key.
- **No secrets in README or source.** Do not add real admin passwords, service-role keys, signing keys, keystore passwords, or private event data.
- **Hotspot:** host-LAN HTTP has no TLS and no certificate pinning. Use only a private, strongly password-protected event hotspot. Anyone on that network can observe or tamper with LAN traffic.
- **Supabase:** keep RLS enabled with no table policies; use only the provided RPC functions. Confirm the admin account is the only user in `public.admins`.
- **Backups:** Supabase Free has no daily backups and can pause after inactivity. Run the ticket tool's `export` before and after the event and keep exports private (they contain roster data and credential hashes).

## Troubleshooting

| Problem | Check |
|---|---|
| Release build fails with missing Supabase config | Set `TICKIN_SUPABASE_URL` (must start with `https://`) and `TICKIN_SUPABASE_PUBLISHABLE_KEY` before running `:host:assembleRelease`. |
| Release build cannot find keystore | Create `android/release-keystore.properties` with valid paths/passwords and keep `tickin-release.jks` in `android/` or at the configured path. |
| Admin sign-in fails | Confirm the Supabase Auth user exists, email/password are correct, public signups are not required, and the user UUID is inserted in `public.admins`. |
| Guards cannot reach the host | Confirm the host service is running, the hotspot is on, the host IP is the gateway address, and the guard is on the same hotspot. |
| Guard accounts stay "not yet synced" | Connect the phone to the internet and tap **Sync now**. Check Alerts for `staff_errors` or network errors. |
| Roster hash does not match cloud | Tap **Sync now** on the host; if needed, import the signed recovery bundle from the ticket tool. |
| Roster is stale or missing | Run the laptop tool `import` or `render --all`, then tap **Sync now** on the host and compare revision/hash with `ticket.py sync-check`. |
| Service stops in background | Grant battery-optimization exemption and follow the phone maker's autostart instructions shown in the app. |
| Emulator/install issues | Use JDK 17 and Android SDK 35; run `.\gradlew.bat --stop` and retry with `--stacktrace` if needed. |

## Related repositories

- **Guard app:** https://github.com/AbubakarAmin/tickin-Guard-App-
- **Ticket generation and rendering tools:** https://github.com/AbubakarAmin/tickin-Ticket-Genration-Rendering-Tools-

The guard app and ticket tool share the same ticket format, Supabase schema, and roster-hash algorithm defined in this project.
