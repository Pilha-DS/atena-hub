/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Jotter
 *
 * Jotter is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version.
 *
 * Jotter is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY;
 * without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with Jotter.
 * If not, see <https://www.gnu.org/licenses/>.
 */

package com.openappslabs.hub

import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * SQLite storage.
 *
 * Writes are serialized by one lock (one process, one writer) and every reader
 * gets its own connection with WAL enabled, so a pull never waits for a push to
 * finish committing.
 */
class Database(private val file: Path) {

    private val log = LoggerFactory.getLogger(Database::class.java)
    private val writeLock = ReentrantLock()

    @Volatile
    private var token: String = ""

    /** The account that owns the boot token; resolved once at init. */
    @Volatile
    private var ownerUserId: Long = 0L

    /** Last time the activity ledger was trimmed, so it is not done per sync. */
    @Volatile
    private var lastPurge: Long = 0L

    /**
     * Whether anyone may create an account right now.
     *
     * The environment only *seeds* this on the first boot; after that the
     * operator owns it from `/admin/cadastro`, and the answer survives a
     * restart. A volatile field keeps the check free of a database round trip
     * on every page that renders the header.
     */
    @Volatile
    private var signupOpen: Boolean = false

    /** Creates the schema when needed and resolves the sync token. */
    fun init(tokenOverride: String?, signupDefault: Boolean = false) {
        file.toAbsolutePath().parent?.let { Files.createDirectories(it) }
        open().use { connection ->
            connection.createStatement().use { it.execute("PRAGMA journal_mode=WAL") }
            createSchema(connection)
            dropRetiredLinkTables(connection)
            token = if (tokenOverride != null) {
                setMeta(connection, KEY_TOKEN, tokenOverride)
                log.info("using the token from the environment (ATENA_TOKEN)")
                tokenOverride
            } else {
                val existing = meta(connection, KEY_TOKEN)
                if (existing != null) {
                    existing
                } else {
                    val generated = newToken()
                    setMeta(connection, KEY_TOKEN, generated)
                    log.info("generated a new sync token (it is stored in the database)")
                    generated
                }
            }
            // The first boot is the "birth" of this database; it labels the
            // master token in the admin screen, so a restart does not reset it.
            if (meta(connection, KEY_CREATED) == null) {
                setMeta(connection, KEY_CREATED, System.currentTimeMillis().toString())
            }
            /*
             * The environment seeds the signup gate only once. From then on it
             * is a stored decision: an admin who closes the gate expects it to
             * stay closed after a restart, even with ATENA_SIGNUP=public still
             * in the compose file. An older deployment that had the variable
             * set gets it as the initial value here.
             */
            val storedSignup = meta(connection, KEY_SIGNUP)
            signupOpen = if (storedSignup != null) {
                storedSignup == VALUE_SIGNUP_PUBLIC
            } else {
                setMeta(connection, KEY_SIGNUP, if (signupDefault) VALUE_SIGNUP_PUBLIC else VALUE_SIGNUP_CONTROLLED)
                signupDefault
            }
            // The multiuser tables need an owner before the first request: the
            // token already printed to the clients must keep working on the
            // universal streams, tied to an account the admin can manage.
            ownerUserId = bootstrapOwner(connection)
            val removed = purgeOldTombstones(connection)
            if (removed > 0) log.info("purged {} tombstones older than {} days", removed, TOMBSTONE_DAYS)
        }
        log.info("database ready at {}", file.toAbsolutePath())
    }

    fun authToken(): String = token

    /** Id of the account that owns the boot token. */
    fun ownerUserId(): Long = ownerUserId

    /** Whether `/signup` and `POST /api/v1/auth/register` accept new accounts. */
    fun signupOpen(): Boolean = signupOpen

    /**
     * Opens or closes the public signup. Takes effect on the next request —
     * no restart — and is written to the database so it survives one.
     */
    fun setSignupOpen(open: Boolean) {
        write { connection ->
            setMeta(
                connection,
                KEY_SIGNUP,
                if (open) VALUE_SIGNUP_PUBLIC else VALUE_SIGNUP_CONTROLLED
            )
        }
        signupOpen = open
        log.info("public signup {}", if (open) "opened" else "closed")
    }

    /**
     * Creates the owner account and links the boot token to it, once.
     *
     * The owner starts with an unusable random password: the token printed at
     * boot (or set in `ATENA_TOKEN`) already authenticates, so nothing changes
     * for the clients that are syncing today. The admin sets a real password
     * from `/admin` when a person needs to log in.
     */
    private fun bootstrapOwner(connection: Connection): Long {
        val ownerId = connection.query(
            "SELECT id FROM users WHERE username = ? COLLATE NOCASE", OWNER_USERNAME
        ) { it.getLong(1) } ?: run {
            connection.execute(
                "INSERT INTO users(username, password_hash, role, created_at, disabled) VALUES(?,?,?,?,0)",
                OWNER_USERNAME,
                PasswordHash.hash(newToken() + newToken()),
                ROLE_OWNER,
                System.currentTimeMillis()
            )
            log.info("created the \"{}\" account (set a password in /admin to log in)", OWNER_USERNAME)
            connection.query(
                "SELECT id FROM users WHERE username = ? COLLATE NOCASE", OWNER_USERNAME
            ) { it.getLong(1) } ?: 0L
        }

        val masterHash = sha256Hex(token)
        // A token replaced through ATENA_TOKEN must not leave the previous one
        // valid on the universal routes.
        connection.execute(
            "DELETE FROM user_tokens WHERE user_id = ? AND label = ? AND token_hash <> ?",
            ownerId, MASTER_LABEL, masterHash
        )
        val linked = connection.query(
            "SELECT 1 FROM user_tokens WHERE token_hash = ?", masterHash
        ) { true } != null
        if (!linked) {
            connection.execute(
                "INSERT INTO user_tokens(user_id, label, token_hash, scope, created_at, last_used_at, revoked) " +
                    "VALUES(?,?,?,'',?,0,0)",
                ownerId, MASTER_LABEL, masterHash, System.currentTimeMillis()
            )
        }
        return ownerId
    }

    /** Constant-time check of the boot token, so it cannot be probed byte by byte. */
    private fun matchesMaster(provided: String?): Boolean {
        val expected = token
        if (provided == null || expected.isEmpty() || provided.length != expected.length) return false
        var diff = 0
        for (i in provided.indices) diff = diff or (provided[i].code xor expected[i].code)
        return diff == 0
    }

    /**
     * Resolves the token a client presented to a label (and its namespace
     * scope): [MASTER_LABEL] for the token printed at boot, the label the admin
     * typed for one created in the admin screen, and `null` when it is wrong or
     * was revoked. A revoked token stops working on the very next request — no
     * restart needed.
     */
    fun tokenIdentity(provided: String?): TokenIdentity? {
        val candidate = provided?.trim()
        if (candidate.isNullOrEmpty()) return null
        if (matchesMaster(candidate)) return TokenIdentity(MASTER_LABEL, "", ownerUserId)
        val hash = sha256Hex(candidate)
        return read { connection ->
            connection.query(
                "SELECT t.label, t.scope, t.user_id FROM user_tokens t " +
                    "JOIN users u ON u.id = t.user_id " +
                    "WHERE t.token_hash = ? AND t.revoked = 0 AND u.disabled = 0",
                hash
            ) { TokenIdentity(it.getString(1) ?: "", it.getString(2) ?: "", it.getLong(3)) }
                ?: connection.query(
                    // Tokens created before accounts existed keep working and
                    // belong to the owner: the whole database was theirs.
                    "SELECT label, scope FROM tokens WHERE token = ? AND revoked = 0", candidate
                ) { TokenIdentity(it.getString(1) ?: "", it.getString(2) ?: "", ownerUserId) }
        }
    }

    fun tokenLabel(provided: String?): String? = tokenIdentity(provided)?.label

    fun tokenMatches(provided: String?): Boolean = tokenIdentity(provided) != null

    fun <T> read(block: (Connection) -> T): T = open().use(block)

    /**
     * Runs [block] inside a transaction. Everything that changes the dataset
     * (applying a push and reading the response) happens under the same lock,
     * which keeps the sequence numbers gap-free and monotonic.
     */
    fun <T> write(block: (Connection) -> T): T = writeLock.withLock {
        open().use { connection ->
            connection.autoCommit = false
            try {
                val result = block(connection)
                connection.commit()
                result
            } catch (error: Throwable) {
                runCatching { connection.rollback() }
                throw error
            }
        }
    }

    private fun open(): Connection {
        val connection = DriverManager.getConnection("jdbc:sqlite:${file.toAbsolutePath()}")
        connection.createStatement().use { statement ->
            // A pull and a push can overlap; wait instead of failing with BUSY.
            statement.execute("PRAGMA busy_timeout = 5000")
            // WAL only protects against a process crash; FULL also survives a
            // power loss, which matters because a client clears its "pending"
            // flag as soon as this server confirmed the write.
            statement.execute("PRAGMA synchronous = FULL")
        }
        return connection
    }

    /**
     * The Jotter link inbox was retired. Existing hubs still have the tables
     * from older boots; drop them once so the file does not keep dead data.
     */
    private fun dropRetiredLinkTables(connection: Connection) {
        connection.createStatement().use { statement ->
            statement.execute("DROP TABLE IF EXISTS link_tombstones")
            statement.execute("DROP TABLE IF EXISTS links")
            statement.execute("DELETE FROM meta WHERE key = 'links_sync_seq'")
        }
    }

    private fun createSchema(connection: Connection) {
        val statements = listOf(
            """
            CREATE TABLE IF NOT EXISTS meta (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS notes (
                uuid TEXT PRIMARY KEY,
                title TEXT NOT NULL DEFAULT '',
                content TEXT NOT NULL DEFAULT '',
                category TEXT NOT NULL DEFAULT '',
                created_time INTEGER NOT NULL,
                updated_time INTEGER NOT NULL,
                is_pinned INTEGER NOT NULL DEFAULT 0,
                is_locked INTEGER NOT NULL DEFAULT 0,
                is_trashed INTEGER NOT NULL DEFAULT 0,
                open_in_edit_mode INTEGER DEFAULT NULL,
                is_encrypted INTEGER NOT NULL DEFAULT 0,
                encryption_salt TEXT DEFAULT NULL,
                encrypted_content TEXT DEFAULT NULL,
                format TEXT NOT NULL DEFAULT 'text',
                sync_seq INTEGER NOT NULL
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_notes_sync_seq ON notes (sync_seq)",
            """
            CREATE TABLE IF NOT EXISTS tombstones (
                uuid TEXT PRIMARY KEY,
                deleted_at INTEGER NOT NULL,
                sync_seq INTEGER NOT NULL
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_tombstones_sync_seq ON tombstones (sync_seq)",
            """
            CREATE TABLE IF NOT EXISTS categories (
                name TEXT PRIMARY KEY,
                created_time INTEGER NOT NULL,
                sync_seq INTEGER NOT NULL
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_categories_sync_seq ON categories (sync_seq)",
            """
            CREATE TABLE IF NOT EXISTS agenda_events (
                uuid TEXT PRIMARY KEY,
                title TEXT NOT NULL DEFAULT '',
                description TEXT NOT NULL DEFAULT '',
                location TEXT NOT NULL DEFAULT '',
                start_time INTEGER NOT NULL,
                end_time INTEGER NOT NULL,
                is_all_day INTEGER NOT NULL DEFAULT 0,
                color TEXT NOT NULL DEFAULT '',
                created_time INTEGER NOT NULL,
                updated_time INTEGER NOT NULL,
                sync_seq INTEGER NOT NULL
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_agenda_events_sync_seq ON agenda_events (sync_seq)",
            """
            CREATE TABLE IF NOT EXISTS agenda_tombstones (
                uuid TEXT PRIMARY KEY,
                deleted_at INTEGER NOT NULL,
                sync_seq INTEGER NOT NULL
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_agenda_tombstones_sync_seq ON agenda_tombstones (sync_seq)",
            /**
             * The Agenda's quick timers ("assuntos rápidos"). They have their
             * own sequence, so a timer cursor can never be confused with an
             * event one: the two are synced as separate streams.
             */
            """
            CREATE TABLE IF NOT EXISTS agenda_timers (
                uuid TEXT PRIMARY KEY,
                title TEXT NOT NULL DEFAULT '',
                end_time INTEGER NOT NULL,
                created_time INTEGER NOT NULL,
                updated_time INTEGER NOT NULL,
                sync_seq INTEGER NOT NULL
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_agenda_timers_sync_seq ON agenda_timers (sync_seq)",
            """
            CREATE TABLE IF NOT EXISTS agenda_timer_tombstones (
                uuid TEXT PRIMARY KEY,
                deleted_at INTEGER NOT NULL,
                sync_seq INTEGER NOT NULL
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_agenda_timer_tombstones_sync_seq " +
                "ON agenda_timer_tombstones (sync_seq)",
            """
            CREATE TABLE IF NOT EXISTS devices (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL DEFAULT '',
                last_seen INTEGER NOT NULL,
                last_ip TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS tokens (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                label TEXT NOT NULL DEFAULT '',
                token TEXT NOT NULL UNIQUE,
                created_at INTEGER NOT NULL,
                revoked INTEGER NOT NULL DEFAULT 0,
                scope TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS activity (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                at INTEGER NOT NULL,
                token_label TEXT NOT NULL DEFAULT '',
                device_id TEXT NOT NULL DEFAULT '',
                device_name TEXT NOT NULL DEFAULT '',
                ip TEXT NOT NULL DEFAULT '',
                stream TEXT NOT NULL DEFAULT '',
                pushed INTEGER NOT NULL DEFAULT 0,
                pulled INTEGER NOT NULL DEFAULT 0,
                bytes_in INTEGER NOT NULL DEFAULT 0,
                bytes_out INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_activity_at ON activity (at)",
            "CREATE INDEX IF NOT EXISTS index_activity_device ON activity (device_id)",
            /**
             * The universal store: any app, any collection, opaque payload.
             * The composite key is what keeps one app's data apart from another
             * without the server knowing either of them.
             */
            """
            CREATE TABLE IF NOT EXISTS records (
                namespace TEXT NOT NULL,
                collection TEXT NOT NULL,
                record_key TEXT NOT NULL,
                payload TEXT NOT NULL DEFAULT '',
                created_time INTEGER NOT NULL,
                updated_time INTEGER NOT NULL,
                sync_seq INTEGER NOT NULL,
                PRIMARY KEY (namespace, collection, record_key)
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_records_stream " +
                "ON records (namespace, collection, sync_seq)",
            """
            CREATE TABLE IF NOT EXISTS record_tombstones (
                namespace TEXT NOT NULL,
                collection TEXT NOT NULL,
                record_key TEXT NOT NULL,
                deleted_at INTEGER NOT NULL,
                sync_seq INTEGER NOT NULL,
                PRIMARY KEY (namespace, collection, record_key)
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_record_tombstones_stream " +
                "ON record_tombstones (namespace, collection, sync_seq)",
            /**
             * File metadata. The bytes live on disk, addressed by `hash`, so a
             * download never loads a database row and the same content stored
             * twice occupies one file.
             */
            """
            CREATE TABLE IF NOT EXISTS blobs (
                namespace TEXT NOT NULL,
                name TEXT NOT NULL,
                hash TEXT NOT NULL,
                size INTEGER NOT NULL,
                content_type TEXT NOT NULL DEFAULT 'application/octet-stream',
                created_time INTEGER NOT NULL,
                updated_time INTEGER NOT NULL,
                deleted INTEGER NOT NULL DEFAULT 0,
                deleted_at INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (namespace, name)
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_blobs_hash ON blobs (hash)",
            "CREATE INDEX IF NOT EXISTS index_blobs_updated ON blobs (namespace, updated_time)",
            /**
             * Multiuser accounts. A person logs in and gets one token per
             * appliance; the token is stored as SHA-256, never in the clear.
             */
            """
            CREATE TABLE IF NOT EXISTS users (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                username TEXT NOT NULL UNIQUE COLLATE NOCASE,
                password_hash TEXT NOT NULL,
                role TEXT NOT NULL DEFAULT 'user',
                created_at INTEGER NOT NULL,
                disabled INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS user_tokens (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                user_id INTEGER NOT NULL,
                label TEXT NOT NULL DEFAULT '',
                token_hash TEXT NOT NULL UNIQUE,
                scope TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL,
                last_used_at INTEGER NOT NULL DEFAULT 0,
                revoked INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_user_tokens_user ON user_tokens (user_id)",
            /**
             * Atena Protocol v1 streams: one opaque snapshot per
             * `(user, app, atena_id)`. `revision` is monotonic per stream and
             * `updated_at` is the app clock that decides the merge.
             */
            """
            CREATE TABLE IF NOT EXISTS app_streams (
                user_id INTEGER NOT NULL,
                app_id TEXT NOT NULL,
                atena_id TEXT NOT NULL,
                contract TEXT NOT NULL DEFAULT '',
                revision INTEGER NOT NULL DEFAULT 0,
                content_type TEXT NOT NULL DEFAULT 'application/json',
                data TEXT,
                digest TEXT NOT NULL DEFAULT '',
                size INTEGER NOT NULL DEFAULT 0,
                updated_at INTEGER NOT NULL DEFAULT 0,
                server_time INTEGER NOT NULL DEFAULT 0,
                origin_device_id TEXT NOT NULL DEFAULT '',
                deleted INTEGER NOT NULL DEFAULT 0,
                deleted_at INTEGER NOT NULL DEFAULT 0,
                security_profile TEXT NOT NULL DEFAULT 'LEGACY',
                security_version INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (user_id, app_id, atena_id)
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_app_streams_user ON app_streams (user_id, updated_at)",
            """
            CREATE TABLE IF NOT EXISTS app_blobs (
                user_id INTEGER NOT NULL,
                app_id TEXT NOT NULL,
                atena_id TEXT NOT NULL,
                name TEXT NOT NULL,
                hash TEXT NOT NULL,
                size INTEGER NOT NULL,
                content_type TEXT NOT NULL DEFAULT 'application/octet-stream',
                created_time INTEGER NOT NULL,
                updated_time INTEGER NOT NULL,
                deleted INTEGER NOT NULL DEFAULT 0,
                deleted_at INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (user_id, app_id, atena_id, name)
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_app_blobs_hash ON app_blobs (hash)",
            "CREATE INDEX IF NOT EXISTS index_app_blobs_stream ON app_blobs (user_id, app_id, atena_id)",
            // Presence / rendezvous / relay: the hub's role in remote P2P is
            // to tell devices where each other are and, when NAT wins, to
            // carry opaque frames between them.
            """
            CREATE TABLE IF NOT EXISTS device_presence (
                user_id INTEGER NOT NULL,
                device_id TEXT NOT NULL,
                device_name TEXT NOT NULL DEFAULT '',
                lan_host TEXT NOT NULL DEFAULT '',
                lan_port INTEGER NOT NULL DEFAULT 0,
                endpoint TEXT NOT NULL DEFAULT '',
                ap_role TEXT NOT NULL DEFAULT 'none',
                capabilities TEXT NOT NULL DEFAULT '',
                last_seen_at INTEGER NOT NULL,
                expires_at INTEGER NOT NULL,
                PRIMARY KEY (user_id, device_id)
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_device_presence_expiry ON device_presence (expires_at)",
            """
            CREATE TABLE IF NOT EXISTS rendezvous (
                rendezvous_id TEXT PRIMARY KEY,
                user_id INTEGER NOT NULL,
                from_device_id TEXT NOT NULL,
                to_device_id TEXT NOT NULL,
                lan_host TEXT NOT NULL DEFAULT '',
                lan_port INTEGER NOT NULL DEFAULT 0,
                answer_host TEXT NOT NULL DEFAULT '',
                answer_port INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL,
                expires_at INTEGER NOT NULL
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_rendezvous_expiry ON rendezvous (expires_at)",
            """
            CREATE TABLE IF NOT EXISTS relay_frames (
                seq INTEGER PRIMARY KEY AUTOINCREMENT,
                user_id INTEGER NOT NULL,
                from_device_id TEXT NOT NULL,
                to_device_id TEXT NOT NULL,
                kind TEXT NOT NULL DEFAULT 'frame',
                payload TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                expires_at INTEGER NOT NULL
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_relay_frames_target ON relay_frames (user_id, to_device_id, seq)",
            "CREATE INDEX IF NOT EXISTS index_relay_frames_expiry ON relay_frames (expires_at)",
            // Security Core: pinned authority public key, opaque signed records,
            // TOTP second factor, zero-knowledge recovery vault and audit trail.
            """
            CREATE TABLE IF NOT EXISTS security_authority (
                user_id INTEGER PRIMARY KEY,
                account_id TEXT NOT NULL DEFAULT '',
                authority_id TEXT NOT NULL DEFAULT '',
                authority_epoch INTEGER NOT NULL DEFAULT 1,
                public_key TEXT NOT NULL DEFAULT '',
                updated_at INTEGER NOT NULL
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS security_records (
                user_id INTEGER NOT NULL,
                record_id TEXT NOT NULL,
                kind TEXT NOT NULL DEFAULT '',
                payload TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL,
                PRIMARY KEY (user_id, record_id)
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_security_records_kind ON security_records (user_id, kind)",
            """
            CREATE TABLE IF NOT EXISTS security_totp (
                user_id INTEGER PRIMARY KEY,
                secret TEXT NOT NULL DEFAULT '',
                confirmed INTEGER NOT NULL DEFAULT 0,
                backup_hashes TEXT NOT NULL DEFAULT '',
                updated_at INTEGER NOT NULL
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS recovery_vaults (
                user_id INTEGER PRIMARY KEY,
                vault_json TEXT NOT NULL,
                vault_id TEXT NOT NULL DEFAULT '',
                version INTEGER NOT NULL DEFAULT 0,
                authority_epoch INTEGER NOT NULL DEFAULT 0,
                policy_version INTEGER NOT NULL DEFAULT 0,
                payload_sha256 TEXT NOT NULL DEFAULT '',
                updated_at INTEGER NOT NULL
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS recovery_requests (
                request_id TEXT PRIMARY KEY,
                user_id INTEGER NOT NULL,
                created_at INTEGER NOT NULL,
                expires_at INTEGER NOT NULL,
                consumed_at INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_recovery_requests_user ON recovery_requests (user_id, expires_at)",
            """
            CREATE TABLE IF NOT EXISTS security_audit (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                user_id INTEGER NOT NULL,
                action TEXT NOT NULL,
                detail TEXT NOT NULL DEFAULT '',
                at INTEGER NOT NULL
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS index_security_audit_user ON security_audit (user_id, at)"
        )
        connection.createStatement().use { statement ->
            statements.forEach(statement::execute)
        }
        // Additive migrations for databases created before these columns
        // existed: SQLite has no "ADD COLUMN IF NOT EXISTS", so check first.
        ensureColumn(connection, "tokens", "scope", "TEXT NOT NULL DEFAULT ''")
        ensureColumn(connection, "app_streams", "security_profile", "TEXT NOT NULL DEFAULT 'LEGACY'")
        ensureColumn(connection, "app_streams", "security_version", "INTEGER NOT NULL DEFAULT 0")
    }

    /** Adds [column] to [table] when an older database does not have it yet. */
    private fun ensureColumn(connection: Connection, table: String, column: String, ddl: String) {
        val exists = connection.queryList("PRAGMA table_info($table)") { it.getString("name") }
            .contains(column)
        if (!exists) {
            connection.createStatement().use { it.execute("ALTER TABLE $table ADD COLUMN $column $ddl") }
            log.info("added column {}.{} (schema upgrade)", table, column)
        }
    }

    /**
     * Remembers which device talked to the server, so the start page can list
     * them. The name is whatever the user typed in the app on first connect;
     * an empty name keeps the previous one, so older clients do not blank it.
     */
    fun recordDevice(connection: Connection, id: String, name: String, ip: String) {
        val key = deviceKey(id, ip)
        val cleanName = name.trim().take(64)
        connection.execute(
            "INSERT INTO devices(id, name, last_seen, last_ip) VALUES(?,?,?,?) " +
                "ON CONFLICT(id) DO UPDATE SET " +
                "name = CASE WHEN excluded.name = '' THEN devices.name ELSE excluded.name END, " +
                "last_seen = excluded.last_seen, last_ip = excluded.last_ip",
            key, cleanName, System.currentTimeMillis(), ip.take(64)
        )
    }

    fun devices(connection: Connection): List<DeviceDto> = connection.queryList(
        "SELECT id, name, last_seen, last_ip FROM devices ORDER BY last_seen DESC LIMIT 50"
    ) { DeviceDto(it.getString(1), it.getString(2), it.getLong(3), it.getString(4)) }

    // ---------------------------------------------------------------------
    // Accounts (Atena Protocol v1)
    // ---------------------------------------------------------------------

    /**
     * Creates an account. Returns `null` when the username is invalid or was
     * taken — the caller answers 400/409, never a stack trace.
     */
    fun createUser(username: String, password: String, role: String = ROLE_USER): UserDto? {
        val clean = username.trim()
        if (!USERNAME.matches(clean)) return null
        val exists = read { connection ->
            connection.query("SELECT 1 FROM users WHERE username = ? COLLATE NOCASE", clean) { true }
        }
        if (exists != null) return null
        val now = System.currentTimeMillis()
        return runCatching {
            write { connection ->
                connection.execute(
                    "INSERT INTO users(username, password_hash, role, created_at, disabled) VALUES(?,?,?,?,0)",
                    clean, PasswordHash.hash(password), role, now
                )
            }
            read { connection ->
                connection.query("SELECT id FROM users WHERE username = ? COLLATE NOCASE", clean) { it.getLong(1) }
            }?.let { UserDto(id = it, username = clean, role = role, createdAt = now) }
        }.getOrNull()
    }

    /**
     * Checks a username/password pair. A missing user still runs one hash so
     * the response time does not tell an attacker which usernames exist.
     */
    fun authenticate(username: String, password: String): UserDto? = read { connection ->
        val row = connection.query(
            "SELECT id, username, password_hash, role, created_at, disabled FROM users " +
                "WHERE username = ? COLLATE NOCASE",
            username.trim()
        ) { UserRow(it.getLong(1), it.getString(2), it.getString(3), it.getString(4), it.getLong(5), it.getInt(6)) }
        if (row == null) {
            PasswordHash.verify(password, DUMMY_PASSWORD_HASH)
            null
        } else if (row.disabled != 0) {
            null
        } else if (!PasswordHash.verify(password, row.passwordHash)) {
            null
        } else {
            UserDto(row.id, row.username, row.role, row.createdAt)
        }
    }

    fun userById(id: Long): UserDto? = read { connection ->
        connection.query(
            "SELECT id, username, role, created_at, disabled FROM users WHERE id = ?", id
        ) { UserDto(it.getLong(1), it.getString(2), it.getString(3), it.getLong(4), it.getInt(5) != 0) }
    }

    fun userCount(): Int = read { connection ->
        connection.query("SELECT COUNT(*) FROM users") { it.getInt(1) } ?: 0
    }

    /** Every account with the counts the admin screen shows. */
    fun users(connection: Connection): List<UserDto> = connection.queryList(
        """
        SELECT u.id, u.username, u.role, u.created_at, u.disabled,
               (SELECT COUNT(*) FROM app_streams s WHERE s.user_id = u.id AND s.deleted = 0) AS streams,
               (SELECT COUNT(*) FROM user_tokens t WHERE t.user_id = u.id AND t.revoked = 0) AS tokens
        FROM users u
        ORDER BY u.created_at
        """.trimIndent()
    ) {
        UserDto(
            id = it.getLong(1),
            username = it.getString(2),
            role = it.getString(3),
            createdAt = it.getLong(4),
            disabled = it.getInt(5) != 0,
            streams = it.getInt(6),
            tokens = it.getInt(7)
        )
    }

    fun setUserDisabled(id: Long, disabled: Boolean): Boolean = write { connection ->
        connection.execute("UPDATE users SET disabled = ? WHERE id = ?", if (disabled) 1 else 0, id) > 0
    }

    fun setUserPassword(id: Long, password: String): Boolean = write { connection ->
        connection.execute(
            "UPDATE users SET password_hash = ? WHERE id = ?", PasswordHash.hash(password), id
        ) > 0
    }

    fun streamCount(userId: Long): Int = read { connection ->
        connection.query(
            "SELECT COUNT(*) FROM app_streams WHERE user_id = ? AND deleted = 0", userId
        ) { it.getInt(1) } ?: 0
    }

    fun tokenCount(userId: Long): Int = read { connection ->
        connection.query(
            "SELECT COUNT(*) FROM user_tokens WHERE user_id = ? AND revoked = 0", userId
        ) { it.getInt(1) } ?: 0
    }

    /**
     * The stored hash of one account, used as the key of its session cookie:
     * a password reset then logs every open session out, which is what the
     * person who reset it expects.
     */
    fun passwordHashOf(userId: Long): String? = read { connection ->
        connection.query("SELECT password_hash FROM users WHERE id = ?", userId) { it.getString(1) }
    }

    /** Tokens of a single account, for the account's own screen. */
    fun userTokensFor(connection: Connection, userId: Long): List<UserTokenDto> = connection.queryList(
        """
        SELECT t.id, t.user_id, u.username, t.label, t.token_hash, t.created_at,
               t.last_used_at, t.revoked
        FROM user_tokens t
        JOIN users u ON u.id = t.user_id
        WHERE t.user_id = ?
        ORDER BY t.created_at DESC
        LIMIT 100
        """.trimIndent(),
        userId
    ) { row ->
        UserTokenDto(
            id = row.getLong(1),
            userId = row.getLong(2),
            username = row.getString(3),
            label = row.getString(4),
            prefix = maskHash(row.getString(5)),
            createdAt = row.getLong(6),
            lastUsedAt = row.getLong(7),
            revoked = row.getInt(8) != 0
        )
    }

    /** Whose token this is; the account screen revokes only its own. */
    fun userTokenOwner(id: Long): Long? = read { connection ->
        connection.query("SELECT user_id FROM user_tokens WHERE id = ?", id) { it.getLong(1) }
    }

    /** Creates a token for one appliance; the secret is only in the result. */
    fun createUserToken(userId: Long, label: String, scope: String = ""): UserTokenDto? {
        val username = read { connection ->
            connection.query("SELECT username FROM users WHERE id = ?", userId) { it.getString(1) }
        } ?: return null
        // Two 128-bit ids: one per appliance, plenty of entropy, hex on the wire.
        val secret = newToken() + newToken()
        val cleanLabel = label.trim().take(64).ifEmpty { "sem nome" }
        val cleanScope = scope.trim().take(256)
        val createdAt = System.currentTimeMillis()
        val id = write { connection ->
            connection.execute(
                "INSERT INTO user_tokens(user_id, label, token_hash, scope, created_at, last_used_at, revoked) " +
                    "VALUES(?,?,?,?,?,0,0)",
                userId, cleanLabel, sha256Hex(secret), cleanScope, createdAt
            )
            connection.query("SELECT last_insert_rowid()") { it.getLong(1) } ?: 0L
        }
        log.info("token created for {} (\"{}\")", username, cleanLabel)
        return UserTokenDto(
            id = id,
            userId = userId,
            username = username,
            label = cleanLabel,
            prefix = mask(secret),
            createdAt = createdAt,
            secret = secret
        )
    }

    fun revokeUserToken(id: Long): Boolean = write { connection ->
        connection.execute("UPDATE user_tokens SET revoked = 1 WHERE id = ?", id) > 0
    }

    /** Used by logout: the client presents the secret, we only have its hash. */
    fun revokeUserTokenByHash(hash: String): Boolean = write { connection ->
        connection.execute(
            "UPDATE user_tokens SET revoked = 1 WHERE token_hash = ? AND revoked = 0", hash
        ) > 0
    }

    /** Tokens of every account, for the admin screen (never the secret). */
    fun userTokens(connection: Connection): List<UserTokenDto> = connection.queryList(
        """
        SELECT t.id, t.user_id, u.username, t.label, t.token_hash, t.created_at,
               t.last_used_at, t.revoked
        FROM user_tokens t
        JOIN users u ON u.id = t.user_id
        ORDER BY t.created_at DESC
        LIMIT 200
        """.trimIndent()
    ) {
        UserTokenDto(
            id = it.getLong(1),
            userId = it.getLong(2),
            username = it.getString(3) ?: "",
            label = it.getString(4) ?: "",
            prefix = maskHash(it.getString(5) ?: ""),
            createdAt = it.getLong(6),
            lastUsedAt = it.getLong(7),
            revoked = it.getInt(8) != 0
        )
    }


    // ---------------------------------------------------------------------
    // Tokens created by the admin
    // ---------------------------------------------------------------------

    /** Creates a token for one more client and returns the secret to show once. */
    fun createToken(label: String, scope: String = ""): TokenDto {
        val cleanLabel = label.trim().take(64).ifEmpty { "sem nome" }
        // Empty scope = every namespace; otherwise a comma-separated allowlist.
        val cleanScope = scope.trim().take(256)
        val secret = newToken()
        val createdAt = System.currentTimeMillis()
        write { connection ->
            connection.execute(
                "INSERT INTO tokens(label, token, created_at, revoked, scope) VALUES(?,?,?,0,?)",
                cleanLabel, secret, createdAt, cleanScope
            )
        }
        log.info("token created for \"{}\" (scope: {})", cleanLabel, cleanScope.ifEmpty { "all" })
        return TokenDto(
            id = 0,
            label = cleanLabel,
            prefix = mask(secret),
            createdAt = createdAt,
            revoked = false,
            scope = cleanScope,
            secret = secret
        )
    }

    fun revokeToken(id: Long): Boolean = write { connection ->
        connection.execute("UPDATE tokens SET revoked = 1 WHERE id = ?", id) > 0
    }

    fun tokens(connection: Connection): List<TokenDto> = connection.queryList(
        "SELECT id, label, token, created_at, revoked, scope FROM tokens ORDER BY created_at DESC"
    ) {
        TokenDto(
            id = it.getLong(1),
            label = it.getString(2),
            prefix = mask(it.getString(3)),
            createdAt = it.getLong(4),
            revoked = it.getInt(5) != 0,
            scope = it.getString(6) ?: ""
        )
    }

    /**
     * The boot token, shown in the admin screen like any other: the admin needs
     * it to configure a client, and the page is already behind the login.
     */
    fun masterTokenDto(connection: Connection): TokenDto = TokenDto(
        id = 0,
        label = MASTER_LABEL,
        prefix = mask(token),
        createdAt = connection.query(
            "SELECT value FROM meta WHERE key = ?", KEY_CREATED
        ) { it.getString(1)?.toLongOrNull() } ?: 0L,
        revoked = false,
        secret = token
    )

    // ---------------------------------------------------------------------
    // Activity: who talked to the hub, what they sent and what they got
    // ---------------------------------------------------------------------

    /**
     * One line per sync round. Written inside the sync transaction, so the
     * dashboard never shows a transfer the server did not commit.
     */
    fun recordActivity(connection: Connection, entry: SyncActivity) {
        connection.execute(
            "INSERT INTO activity(at, token_label, device_id, device_name, ip, stream, " +
                "pushed, pulled, bytes_in, bytes_out) VALUES(?,?,?,?,?,?,?,?,?,?)",
            System.currentTimeMillis(), entry.tokenLabel.take(64),
            entry.deviceId.take(128), entry.deviceName.take(64), entry.ip.take(64),
            entry.stream, entry.pushed, entry.pulled, entry.bytesIn, entry.bytesOut
        )
        purgeOldActivity(connection)
    }

    fun recentActivity(connection: Connection, limit: Int = 60): List<ActivityDto> =
        connection.queryList(
            "SELECT at, token_label, device_id, device_name, ip, stream, pushed, pulled, " +
                "bytes_in, bytes_out FROM activity ORDER BY at DESC, id DESC LIMIT ?",
            limit
        ) {
            ActivityDto(
                at = it.getLong(1),
                tokenLabel = it.getString(2),
                deviceId = it.getString(3),
                deviceName = it.getString(4),
                ip = it.getString(5),
                stream = it.getString(6),
                pushed = it.getInt(7),
                pulled = it.getInt(8),
                bytesIn = it.getLong(9),
                bytesOut = it.getLong(10)
            )
        }

    /**
     * One row per device: when it last synced, on which stream, how much it
     * sent and received in total, and which token it used last.
     */
    fun deviceSummaries(connection: Connection): List<DeviceSummaryDto> =
        connection.queryList(
            """
            SELECT d.id, d.name, d.last_ip, a.stream, a.at, a.token_label,
                   s.pushed, s.pulled, s.bytes_in, s.bytes_out, s.rounds
            FROM devices d
            LEFT JOIN activity a ON a.id = (
                SELECT id FROM activity WHERE device_id = d.id ORDER BY id DESC LIMIT 1
            )
            LEFT JOIN (
                SELECT device_id, SUM(pushed) AS pushed, SUM(pulled) AS pulled,
                       SUM(bytes_in) AS bytes_in, SUM(bytes_out) AS bytes_out, COUNT(*) AS rounds
                FROM activity GROUP BY device_id
            ) s ON s.device_id = d.id
            ORDER BY COALESCE(a.at, d.last_seen) DESC
            LIMIT 100
            """.trimIndent()
        ) {
            DeviceSummaryDto(
                id = it.getString(1),
                name = it.getString(2),
                ip = it.getString(3),
                lastStream = it.getString(4) ?: "",
                lastSync = it.getLong(5),
                tokenLabel = it.getString(6) ?: "",
                pushed = it.getInt(7),
                pulled = it.getInt(8),
                bytesIn = it.getLong(9),
                bytesOut = it.getLong(10),
                rounds = it.getInt(11)
            )
        }

    /** Keeps the ledger bounded: it is a dashboard, not an audit trail. */
    private fun purgeOldActivity(connection: Connection) {
        val now = System.currentTimeMillis()
        if (now - lastPurge < PURGE_INTERVAL_MS) return
        lastPurge = now
        val cutoff = now - ACTIVITY_DAYS * 24L * 60L * 60L * 1000L
        val removed = connection.execute("DELETE FROM activity WHERE at < ?", cutoff)
        if (removed > 0) log.info("purged {} activity rows older than {} days", removed, ACTIVITY_DAYS)
    }

    private fun purgeOldTombstones(connection: Connection): Int {
        val cutoff = System.currentTimeMillis() - TOMBSTONE_DAYS * 24L * 60L * 60L * 1000L
        var removed = 0
        for (table in listOf(
            "tombstones",
            "agenda_tombstones",
            "agenda_timer_tombstones",
            "record_tombstones"
        )) {
            removed += connection.prepareStatement("DELETE FROM $table WHERE deleted_at < ?").use { statement ->
                statement.setLong(1, cutoff)
                statement.executeUpdate()
            }
        }
        return removed
    }

    // ---------------------------------------------------------------------
    // Remote P2P: presence, rendezvous, relay
    // ---------------------------------------------------------------------

    /** Inserts or refreshes one device's presence; expired rows are dropped. */
    fun upsertPresence(row: PresenceRow) = write { connection ->
        purgeExpiredPresence(connection, System.currentTimeMillis())
        connection.execute(
            "INSERT INTO device_presence(user_id, device_id, device_name, lan_host, lan_port, " +
                "endpoint, ap_role, capabilities, last_seen_at, expires_at) " +
                "VALUES(?,?,?,?,?,?,?,?,?,?) ON CONFLICT(user_id, device_id) DO UPDATE SET " +
                "device_name = excluded.device_name, lan_host = excluded.lan_host, " +
                "lan_port = excluded.lan_port, endpoint = excluded.endpoint, " +
                "ap_role = excluded.ap_role, capabilities = excluded.capabilities, " +
                "last_seen_at = excluded.last_seen_at, expires_at = excluded.expires_at",
            row.userId, row.deviceId, row.deviceName, row.lanHost, row.lanPort,
            row.endpoint, row.apRole, row.capabilities, row.lastSeenAt, row.expiresAt
        )
    }

    fun presence(userId: Long, nowMs: Long): List<PresenceRow> = read { connection ->
        connection.queryList(
            "SELECT user_id, device_id, device_name, lan_host, lan_port, endpoint, ap_role, " +
                "capabilities, last_seen_at, expires_at FROM device_presence " +
                "WHERE user_id = ? AND expires_at > ? ORDER BY last_seen_at DESC",
            userId, nowMs
        ) {
            PresenceRow(
                userId = it.getLong(1),
                deviceId = it.getString(2),
                deviceName = it.getString(3),
                lanHost = it.getString(4),
                lanPort = it.getInt(5),
                endpoint = it.getString(6),
                apRole = it.getString(7),
                capabilities = it.getString(8),
                lastSeenAt = it.getLong(9),
                expiresAt = it.getLong(10)
            )
        }
    }

    /** Keeps the table small without a background job. */
    fun purgeExpired(nowMs: Long = System.currentTimeMillis()) = write { connection ->
        purgeExpiredPresence(connection, nowMs)
        connection.execute("DELETE FROM rendezvous WHERE expires_at <= ?", nowMs)
        connection.execute("DELETE FROM relay_frames WHERE expires_at <= ?", nowMs)
    }

    private fun purgeExpiredPresence(connection: Connection, nowMs: Long) {
        connection.execute("DELETE FROM device_presence WHERE expires_at <= ?", nowMs)
    }

    fun insertRendezvous(row: RendezvousRow) = write { connection ->
        connection.execute("DELETE FROM rendezvous WHERE expires_at <= ?", System.currentTimeMillis())
        connection.execute(
            "INSERT INTO rendezvous(rendezvous_id, user_id, from_device_id, to_device_id, " +
                "lan_host, lan_port, answer_host, answer_port, created_at, expires_at) " +
                "VALUES(?,?,?,?,?,?,?,?,?,?)",
            row.rendezvousId, row.userId, row.fromDeviceId, row.toDeviceId,
            row.lanHost, row.lanPort, row.answerHost, row.answerPort,
            row.createdAt, row.expiresAt
        )
    }

    fun rendezvous(userId: Long, id: String, nowMs: Long): RendezvousRow? = read { connection ->
        connection.query(
            "SELECT rendezvous_id, user_id, from_device_id, to_device_id, lan_host, lan_port, " +
                "answer_host, answer_port, created_at, expires_at FROM rendezvous " +
                "WHERE rendezvous_id = ? AND user_id = ? AND expires_at > ?",
            id, userId, nowMs
        ) {
            RendezvousRow(
                rendezvousId = it.getString(1),
                userId = it.getLong(2),
                fromDeviceId = it.getString(3),
                toDeviceId = it.getString(4),
                lanHost = it.getString(5),
                lanPort = it.getInt(6),
                answerHost = it.getString(7),
                answerPort = it.getInt(8),
                createdAt = it.getLong(9),
                expiresAt = it.getLong(10)
            )
        }
    }

    fun answerRendezvous(userId: Long, id: String, host: String, port: Int): Boolean = write { connection ->
        connection.execute(
            "UPDATE rendezvous SET answer_host = ?, answer_port = ? " +
                "WHERE rendezvous_id = ? AND user_id = ? AND expires_at > ?",
            host, port, id, userId, System.currentTimeMillis()
        ) > 0
    }

    fun insertRelayFrame(
        userId: Long,
        fromDeviceId: String,
        toDeviceId: String,
        kind: String,
        payload: String,
        expiresAt: Long
    ): Long? = write { connection ->
        connection.execute(
            "INSERT INTO relay_frames(user_id, from_device_id, to_device_id, kind, payload, " +
                "created_at, expires_at) VALUES(?,?,?,?,?,?,?)",
            userId, fromDeviceId, toDeviceId, kind, payload, System.currentTimeMillis(), expiresAt
        )
        connection.query("SELECT last_insert_rowid()") { it.getLong(1) }
    }

    fun relayFrames(
        userId: Long,
        toDeviceId: String,
        afterSeq: Long,
        nowMs: Long,
        limit: Int = 100
    ): List<RelayFrameRow> = read { connection ->
        connection.queryList(
            "SELECT seq, user_id, from_device_id, to_device_id, kind, payload, created_at " +
                "FROM relay_frames WHERE user_id = ? AND to_device_id = ? AND seq > ? " +
                "AND expires_at > ? ORDER BY seq LIMIT ?",
            userId, toDeviceId, afterSeq, nowMs, limit
        ) {
            RelayFrameRow(
                seq = it.getLong(1),
                userId = it.getLong(2),
                fromDeviceId = it.getString(3),
                toDeviceId = it.getString(4),
                kind = it.getString(5),
                payload = it.getString(6),
                createdAt = it.getLong(7)
            )
        }
    }

    fun dropRelayFrames(userId: Long, toDeviceId: String, throughSeq: Long) = write { connection ->
        connection.execute(
            "DELETE FROM relay_frames WHERE user_id = ? AND to_device_id = ? AND seq <= ?",
            userId, toDeviceId, throughSeq
        )
    }

    fun relayQueueDepth(userId: Long, toDeviceId: String, nowMs: Long): Int = read { connection ->
        connection.query(
            "SELECT COUNT(*) FROM relay_frames WHERE user_id = ? AND to_device_id = ? AND expires_at > ?",
            userId, toDeviceId, nowMs
        ) { it.getInt(1) }
    } ?: 0

    private fun meta(connection: Connection, key: String): String? =
        connection.prepareStatement("SELECT value FROM meta WHERE key = ?").use { statement ->
            statement.setString(1, key)
            statement.executeQuery().use { result -> if (result.next()) result.getString(1) else null }
        }

    private fun setMeta(connection: Connection, key: String, value: String): String {
        connection.prepareStatement(
            "INSERT INTO meta(key, value) VALUES(?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value"
        ).use { statement ->
            statement.setString(1, key)
            statement.setString(2, value)
            statement.executeUpdate()
        }
        return value
    }

    companion object {
        const val KEY_TOKEN = "auth_token"
        const val KEY_SEQ = "sync_seq"

        /** The agenda has its own stream, so its clients' cursors are independent. */
        const val KEY_AGENDA_SEQ = "agenda_sync_seq"

        /** Quick timers are a third stream, separate from the events one. */
        const val KEY_AGENDA_TIMERS_SEQ = "agenda_timers_sync_seq"

        /** Label that identifies the token printed at boot in the admin screen. */
        const val MASTER_LABEL = "master"

        /** The account created on the first boot; owns the boot token. */
        const val OWNER_USERNAME = "owner"
        const val ROLE_OWNER = "owner"
        const val ROLE_USER = "user"

        /**
         * Verified against when the username does not exist, so a wrong user
         * and a wrong password take the same time.
         */
        private val DUMMY_PASSWORD_HASH = PasswordHash.hash("atena-hub-timing-pad")

        private const val KEY_CREATED = "created_at"

        /** Stored runtime answer for "may anyone sign up?"; the env only seeds it. */
        private const val KEY_SIGNUP = "signup_mode"
        private const val VALUE_SIGNUP_PUBLIC = "public"
        private const val VALUE_SIGNUP_CONTROLLED = "controlled"
        private const val TOMBSTONE_DAYS = 180L
        private const val ACTIVITY_DAYS = 30L
        private const val PURGE_INTERVAL_MS = 60L * 60L * 1000L
    }
}

/** Usernames are people, not paths: letters, digits, dot, dash, underscore. */
private val USERNAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]{1,31}")

/** One account as stored; the password hash never leaves this file. */
private data class UserRow(
    val id: Long,
    val username: String,
    val passwordHash: String,
    val role: String,
    val createdAt: Long,
    val disabled: Int
)

/** A stored token is a hash; the prefix is still useful to tell them apart. */
private fun maskHash(hash: String): String =
    if (hash.length <= 12) "••••" else hash.take(8) + "…" + hash.takeLast(4)

/** A secret is never printed whole: the admin screen shows these. */
internal fun mask(secret: String): String = when {
    secret.length <= 8 -> "••••"
    else -> secret.take(4) + "…" + secret.takeLast(4)
}

/**
 * Who a request is: the label shown in the admin, the namespace scope of the
 * token itself, and the account that owns it. The scope is carried from
 * authentication, never looked up by label — two tokens may share a label.
 */
data class TokenIdentity(val label: String, val scope: String = "", val userId: Long = 0L)

/**
 * The key a device is known by. A client that sends no id still shows up, keyed
 * by its address, so the dashboard can list it instead of hiding the traffic.
 */
internal fun deviceKey(id: String, ip: String): String = id.trim().ifEmpty { "ip:$ip" }.take(128)

// ---------------------------------------------------------------------------
// Universal store: the namespace/collection cursors and its metadata.
// ---------------------------------------------------------------------------

/** The store cursor of one collection; `0` when nothing was ever written. */
internal fun storeSeqKey(namespace: String, collection: String): String =
    "store_seq:$namespace/$collection"

/**
 * Whether a token's scope covers [namespace]. An empty scope means "everything"
 * (the boot token, and the tokens created before scopes existed); otherwise the
 * scope is a comma-separated list of namespaces, each optionally ending in `*`.
 */
internal fun scopeAllows(scope: String, namespace: String): Boolean {
    val trimmed = scope.trim()
    if (trimmed.isEmpty() || trimmed == "*") return true
    return trimmed.split(',')
        .map(String::trim)
        .filter(String::isNotEmpty)
        .any { entry ->
            when {
                entry == "*" -> true
                entry.endsWith("*") -> namespace.startsWith(entry.dropLast(1))
                else -> namespace == entry
            }
        }
}

/** Small JDBC helpers, kept local to the server. */
internal fun Connection.execute(sql: String, vararg args: Any?): Int =
    prepareStatement(sql).use { statement ->
        args.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
        statement.executeUpdate()
    }

internal fun <T> Connection.query(sql: String, vararg args: Any?, map: (ResultSet) -> T): T? =
    prepareStatement(sql).use { statement ->
        args.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
        statement.executeQuery().use { result -> if (result.next()) map(result) else null }
    }

internal fun <T> Connection.queryList(sql: String, vararg args: Any?, map: (ResultSet) -> T): List<T> =
    prepareStatement(sql).use { statement ->
        args.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
        statement.executeQuery().use { result ->
            buildList {
                while (result.next()) add(map(result))
            }
        }
    }
