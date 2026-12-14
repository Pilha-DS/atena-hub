/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Hub
 *
 * Atena Hub is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version.
 *
 * Atena Hub is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY;
 * without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with Atena Hub.
 * If not, see <https://www.gnu.org/licenses/>.
 */

package com.openappslabs.hub

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.plugins.origin
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.serialization.encodeToString
import org.slf4j.LoggerFactory
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.sql.Connection
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

private val log = LoggerFactory.getLogger("AtenaHubSecurity")

/** Short fixed-window throttle for manual recovery requests. */
private val recoveryLimiter = RateLimiter(maxAttempts = 5)

private const val RECOVERY_REQUEST_TTL_MS = 5L * 60L * 1000L
private const val MAX_SECURITY_RECORD_BYTES = 1024 * 1024
private const val MAX_RECOVERY_VAULT_BYTES = 2 * 1024 * 1024
private const val RECOVERY_REQUEST_HEADER = "X-Atena-Recovery-Request"
private const val RECOVERY_VAULT_FORMAT = "atena-recovery-vault-v1"

/**
 * Security Core server surface:
 *  - `/security/authority` pins the account's public identity authority;
 *  - `/security/records` stores opaque signed device/revocation records;
 *  - `/security/recovery/...` implements the manual second-factor flow and stores
 *    a zero-knowledge encrypted recovery vault;
 *  - `/security/audit` exposes security events without secrets.
 */
fun Route.securityApi(database: Database) {
    route("/security") {

        get("/authority") {
            if (!call.requireSecurityToken(database)) return@get
            val userId = call.callerUserId()
            val authority = database.read { connection -> loadAuthority(connection, userId) }
            if (authority == null) {
                call.respond(HttpStatusCode.NotFound, ErrorResponse("authority not configured"))
                return@get
            }
            call.respond(authority)
        }

        put("/authority") {
            if (!call.requireSecurityToken(database)) return@put
            val userId = call.callerUserId()
            val body = call.receive<SecurityAuthorityDto>()
            val problem = when {
                body.accountId.isBlank() -> "accountId is required"
                body.authorityId.isBlank() -> "authorityId is required"
                body.authorityEpoch < 1L -> "authorityEpoch must be positive"
                body.publicKey.isBlank() || body.publicKey.length > 8192 -> "invalid authority publicKey"
                else -> null
            }
            if (problem != null) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse(problem))
                return@put
            }
            val outcome = database.write { connection ->
                val existing = loadAuthority(connection, userId)
                if (existing != null) {
                    if (body.authorityEpoch < existing.authorityEpoch) {
                        return@write AuthorityPutOutcome.Conflict("authority rollback rejected")
                    }
                    if (body.authorityEpoch == existing.authorityEpoch &&
                        (body.authorityId != existing.authorityId || body.publicKey != existing.publicKey)
                    ) {
                        return@write AuthorityPutOutcome.Conflict("authority conflict")
                    }
                    if (body.authorityEpoch == existing.authorityEpoch &&
                        body.authorityId == existing.authorityId &&
                        body.publicKey == existing.publicKey
                    ) {
                        return@write AuthorityPutOutcome.Saved(existing)
                    }
                }
                val now = System.currentTimeMillis()
                val stored = body.copy(updatedAt = now)
                connection.execute(
                    """
                    INSERT INTO security_authority(user_id, account_id, authority_id, authority_epoch,
                                                   public_key, updated_at)
                    VALUES(?,?,?,?,?,?)
                    ON CONFLICT(user_id) DO UPDATE SET
                        account_id = excluded.account_id,
                        authority_id = excluded.authority_id,
                        authority_epoch = excluded.authority_epoch,
                        public_key = excluded.public_key,
                        updated_at = excluded.updated_at
                    """.trimIndent(),
                    userId, stored.accountId.take(128), stored.authorityId.take(128),
                    stored.authorityEpoch, stored.publicKey, now
                )
                audit(connection, userId, "authority_updated", "${stored.authorityId} e${stored.authorityEpoch}")
                AuthorityPutOutcome.Saved(stored)
            }
            when (outcome) {
                is AuthorityPutOutcome.Saved -> call.respond(outcome.authority)
                is AuthorityPutOutcome.Conflict ->
                    call.respond(HttpStatusCode.Conflict, ErrorResponse(outcome.reason))
            }
        }

        get("/records") {
            if (!call.requireSecurityToken(database)) return@get
            val userId = call.callerUserId()
            val kind = call.request.queryParameters["kind"]?.trim()
            val records = database.read { connection ->
                if (kind.isNullOrEmpty()) {
                    connection.queryList(
                        "SELECT record_id, kind, payload, created_at FROM security_records " +
                            "WHERE user_id = ? ORDER BY created_at LIMIT 500",
                        userId
                    ) { it.readSecurityRecord() }
                } else {
                    connection.queryList(
                        "SELECT record_id, kind, payload, created_at FROM security_records " +
                            "WHERE user_id = ? AND kind = ? ORDER BY created_at LIMIT 500",
                        userId, kind
                    ) { it.readSecurityRecord() }
                }
            }
            call.respond(SecurityRecordsResponse(records = records))
        }

        post("/records") {
            if (!call.requireSecurityToken(database)) return@post
            val userId = call.callerUserId()
            val body = call.receive<SecurityRecordsRequest>()
            if (body.records.isEmpty()) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse("records required"))
                return@post
            }
            if (body.records.size > 200) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse("too many records"))
                return@post
            }
            val invalid = body.records.firstOrNull { record ->
                record.recordId.isBlank() || record.recordId.length > 128 ||
                    record.kind.isBlank() || record.kind.length > 64 ||
                    record.payload.isBlank() ||
                    record.payload.toByteArray(Charsets.UTF_8).size > MAX_SECURITY_RECORD_BYTES
            }
            if (invalid != null) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse("invalid security record"))
                return@post
            }
            val outcome = database.write { connection ->
                // Pre-check every record so a conflicting batch is rejected
                // atomically without partial writes.
                val resolved = ArrayList<SecurityRecordDto>(body.records.size)
                for (record in body.records) {
                    val existing = connection.query(
                        "SELECT record_id, kind, payload, created_at FROM security_records " +
                            "WHERE user_id = ? AND record_id = ?",
                        userId, record.recordId
                    ) { it.readSecurityRecord() }
                    if (existing != null) {
                        if (existing.kind != record.kind || existing.payload != record.payload) {
                            return@write RecordsPutOutcome.Conflict(record.recordId)
                        }
                        resolved.add(existing)
                    } else {
                        resolved.add(record.copy(createdAt = if (record.createdAt > 0) record.createdAt else System.currentTimeMillis()))
                    }
                }
                val now = System.currentTimeMillis()
                for (record in resolved) {
                    if (connection.query(
                            "SELECT 1 FROM security_records WHERE user_id = ? AND record_id = ?",
                            userId, record.recordId
                        ) { true } != null
                    ) continue
                    connection.execute(
                        "INSERT INTO security_records(user_id, record_id, kind, payload, created_at) " +
                            "VALUES(?,?,?,?,?)",
                        userId, record.recordId, record.kind, record.payload,
                        record.createdAt.coerceAtLeast(0L)
                    )
                    audit(connection, userId, "record_stored", record.kind)
                }
                RecordsPutOutcome.Saved(resolved)
            }
            when (outcome) {
                is RecordsPutOutcome.Saved ->
                    call.respond(SecurityRecordsResponse(records = outcome.records))
                is RecordsPutOutcome.Conflict ->
                    call.respond(
                        HttpStatusCode.Conflict,
                        ErrorResponse("security record conflict: ${outcome.recordId}")
                    )
            }
        }

        post("/recovery/totp/setup") {
            if (!call.requireSecurityToken(database)) return@post
            val userId = call.callerUserId()
            val prepared = database.write { connection ->
                val current = loadTotp(connection, userId)
                if (current != null && current.confirmed) {
                    return@write TotpSetupOutcome.AlreadyEnabled
                }
                val secret = SecurityTotp.newSecret()
                val now = System.currentTimeMillis()
                connection.execute(
                    """
                    INSERT INTO security_totp(user_id, secret, confirmed, backup_hashes, updated_at)
                    VALUES(?,?,0,'',?)
                    ON CONFLICT(user_id) DO UPDATE SET
                        secret = excluded.secret,
                        confirmed = 0,
                        backup_hashes = '',
                        updated_at = excluded.updated_at
                    """.trimIndent(),
                    userId, secret, now
                )
                audit(connection, userId, "totp_setup", "pending")
                val username = connection.query(
                    "SELECT username FROM users WHERE id = ?", userId
                ) { it.getString(1) } ?: "account"
                val issuer = URLEncoder.encode("Atena Hub", "UTF-8")
                val label = URLEncoder.encode("Atena Hub:$username", "UTF-8")
                val uri = "otpauth://totp/$label?secret=$secret&issuer=$issuer" +
                    "&algorithm=SHA1&digits=6&period=30"
                TotpSetupOutcome.Prepared(secret, uri)
            }
            when (prepared) {
                is TotpSetupOutcome.AlreadyEnabled ->
                    call.respond(HttpStatusCode.Conflict, ErrorResponse("totp already enabled"))
                is TotpSetupOutcome.Prepared ->
                    call.respond(
                        SecurityTotpSetupResponse(
                            secret = prepared.secret,
                            otpauthUri = prepared.uri,
                            confirmed = false
                        )
                    )
            }
        }

        post("/recovery/totp/confirm") {
            if (!call.requireSecurityToken(database)) return@post
            val userId = call.callerUserId()
            val body = call.receive<SecurityTotpConfirmRequest>()
            val outcome = database.write { connection ->
                val current = loadTotp(connection, userId)
                    ?: return@write TotpConfirmOutcome.SetupRequired
                if (current.confirmed) return@write TotpConfirmOutcome.AlreadyConfirmed
                if (!SecurityTotp.verify(current.secret, body.code, System.currentTimeMillis())) {
                    return@write TotpConfirmOutcome.InvalidCode
                }
                val codes = SecurityTotp.newBackupCodes()
                val hashes = codes.joinToString(",") { sha256Hex(it) }
                connection.execute(
                    "UPDATE security_totp SET confirmed = 1, backup_hashes = ?, updated_at = ? WHERE user_id = ?",
                    hashes, System.currentTimeMillis(), userId
                )
                audit(connection, userId, "totp_confirmed", "enabled")
                TotpConfirmOutcome.Confirmed(codes)
            }
            when (outcome) {
                TotpConfirmOutcome.SetupRequired ->
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("totp setup required"))
                TotpConfirmOutcome.AlreadyConfirmed ->
                    call.respond(HttpStatusCode.Conflict, ErrorResponse("totp already enabled"))
                TotpConfirmOutcome.InvalidCode ->
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("invalid code"))
                is TotpConfirmOutcome.Confirmed ->
                    call.respond(SecurityTotpConfirmResponse(enabled = true, backupCodes = outcome.codes))
            }
        }

        get("/recovery/totp/status") {
            if (!call.requireSecurityToken(database)) return@get
            val userId = call.callerUserId()
            val totp = database.read { connection -> loadTotp(connection, userId) }
            val enabled = totp?.confirmed == true
            val remaining = totp?.backupHashes?.split(',')?.count { it.isNotBlank() } ?: 0
            call.respond(SecurityTotpStatusResponse(enabled = enabled, backupCodesRemaining = remaining))
        }

        post("/recovery/request") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            if (!call.requireSecurityToken(database)) return@post
            val userId = call.callerUserId()
            val key = "recovery:$userId:${call.remoteHost()}"
            if (recoveryLimiter.hit(key)) {
                call.respond(HttpStatusCode.TooManyRequests, ErrorResponse("too many attempts, wait a minute"))
                return@post
            }
            val body = call.receive<SecurityRecoveryRequest>()
            val now = System.currentTimeMillis()
            val outcome = database.write { connection ->
                val current = loadTotp(connection, userId)
                if (current == null || !current.confirmed) {
                    return@write RecoveryRequestOutcome.FactorRequired
                }
                val verified = verifySecondFactor(current, body.code.trim(), now)
                if (verified == null) return@write RecoveryRequestOutcome.InvalidCode
                if (verified.updatedBackupHashes != null) {
                    connection.execute(
                        "UPDATE security_totp SET backup_hashes = ?, updated_at = ? WHERE user_id = ?",
                        verified.updatedBackupHashes, now, userId
                    )
                }
                val requestId = newToken() + newToken()
                val expiresAt = now + RECOVERY_REQUEST_TTL_MS
                connection.execute(
                    "INSERT INTO recovery_requests(request_id, user_id, created_at, expires_at, consumed_at) " +
                        "VALUES(?,?,?,?,0)",
                    requestId, userId, now, expiresAt
                )
                audit(connection, userId, "recovery_request_created", verified.method)
                RecoveryRequestOutcome.Created(requestId, expiresAt)
            }
            when (outcome) {
                RecoveryRequestOutcome.FactorRequired ->
                    call.respond(HttpStatusCode.Forbidden, ErrorResponse("second factor not configured"))
                RecoveryRequestOutcome.InvalidCode ->
                    call.respond(HttpStatusCode.Unauthorized, ErrorResponse("invalid recovery code"))
                is RecoveryRequestOutcome.Created -> {
                    recoveryLimiter.reset(key)
                    call.respond(
                        SecurityRecoveryRequestResponse(
                            requestId = outcome.requestId,
                            expiresAt = outcome.expiresAt
                        )
                    )
                }
            }
        }

        route("/recovery/vault") {

            put {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                if (!call.requireSecurityToken(database)) return@put
                val userId = call.callerUserId()
                val body = call.receive<RecoveryVaultDto>()
                val serialized = WIRE_JSON.encodeToString(body)
                val problem = when {
                    body.format != RECOVERY_VAULT_FORMAT -> "unsupported recovery vault format"
                    body.vaultId.isBlank() || body.vaultId.length > 128 -> "invalid vaultId"
                    body.version < 1L -> "vault version must be positive"
                    body.authorityEpoch < 0L -> "invalid authorityEpoch"
                    body.policyVersion < 0 -> "invalid policyVersion"
                    body.kdf == null -> "kdf is required"
                    body.nonce.isBlank() || body.ciphertext.isBlank() || body.payloadSha256.isBlank() ->
                        "encrypted vault is incomplete"
                    serialized.toByteArray(Charsets.UTF_8).size > MAX_RECOVERY_VAULT_BYTES ->
                        "recovery vault too large"
                    else -> null
                }
                if (problem != null) {
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse(problem))
                    return@put
                }
                val outcome = database.write { connection ->
                    val existing = loadVault(connection, userId)
                    if (existing != null) {
                        if (body.version < existing.version) {
                            return@write VaultPutOutcome.Conflict("recovery vault version conflict")
                        }
                        if (body.version == existing.version) {
                            val same = existing.vaultId == body.vaultId &&
                                existing.payloadSha256 == body.payloadSha256 &&
                                existing.authorityEpoch == body.authorityEpoch &&
                                existing.policyVersion == body.policyVersion &&
                                existing.vaultJson == serialized
                            return@write if (same) {
                                VaultPutOutcome.Saved(body, existing.updatedAt)
                            } else {
                                VaultPutOutcome.Conflict("recovery vault version conflict")
                            }
                        }
                        if (body.authorityEpoch < existing.authorityEpoch) {
                            return@write VaultPutOutcome.Conflict("authority epoch rollback rejected")
                        }
                    }
                    val now = System.currentTimeMillis()
                    connection.execute(
                        """
                        INSERT INTO recovery_vaults(user_id, vault_json, vault_id, version,
                                                    authority_epoch, policy_version, payload_sha256, updated_at)
                        VALUES(?,?,?,?,?,?,?,?)
                        ON CONFLICT(user_id) DO UPDATE SET
                            vault_json = excluded.vault_json,
                            vault_id = excluded.vault_id,
                            version = excluded.version,
                            authority_epoch = excluded.authority_epoch,
                            policy_version = excluded.policy_version,
                            payload_sha256 = excluded.payload_sha256,
                            updated_at = excluded.updated_at
                        """.trimIndent(),
                        userId, serialized, body.vaultId.take(128), body.version,
                        body.authorityEpoch, body.policyVersion, body.payloadSha256, now
                    )
                    audit(connection, userId, "recovery_vault_updated", "v${body.version}")
                    VaultPutOutcome.Saved(body, now)
                }
                when (outcome) {
                    is VaultPutOutcome.Conflict ->
                        call.respond(HttpStatusCode.Conflict, ErrorResponse(outcome.reason))
                    is VaultPutOutcome.Saved -> {
                        val vault = outcome.vault
                        call.respond(
                            RecoveryVaultResponse(
                                vault = vault,
                                checkpoint = RecoveryVaultCheckpointDto(
                                    accountId = vault.accountId,
                                    vaultId = vault.vaultId,
                                    version = vault.version,
                                    authorityEpoch = vault.authorityEpoch,
                                    payloadSha256 = vault.payloadSha256,
                                    updatedAt = outcome.updatedAt
                                )
                            )
                        )
                    }
                }
            }

            get {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                if (!call.requireSecurityToken(database)) return@get
                val userId = call.callerUserId()
                val requestId = call.request.headers[RECOVERY_REQUEST_HEADER]?.trim().orEmpty()
                if (requestId.isEmpty()) {
                    call.respond(HttpStatusCode.Forbidden, ErrorResponse("recovery authorization required"))
                    return@get
                }
                val now = System.currentTimeMillis()
                val outcome = database.write { connection ->
                    val request = connection.query(
                        "SELECT request_id, user_id, expires_at, consumed_at FROM recovery_requests " +
                            "WHERE request_id = ? AND user_id = ?",
                        requestId, userId
                    ) {
                        RecoveryAuthRow(
                            requestId = it.getString(1) ?: "",
                            userId = it.getLong(2),
                            expiresAt = it.getLong(3),
                            consumed = it.getLong(4) != 0L
                        )
                    } ?: return@write VaultReadOutcome.Denied
                    if (request.consumed || request.expiresAt <= now) {
                        return@write VaultReadOutcome.Denied
                    }
                    val consumed = connection.execute(
                        "UPDATE recovery_requests SET consumed_at = ? WHERE request_id = ? AND consumed_at = 0",
                        now, requestId
                    )
                    if (consumed == 0) return@write VaultReadOutcome.Denied
                    val existing = loadVault(connection, userId)
                        ?: return@write VaultReadOutcome.NotFound
                    val vault = runCatching {
                        WIRE_JSON.decodeFromString<RecoveryVaultDto>(existing.vaultJson)
                    }.getOrNull() ?: return@write VaultReadOutcome.NotFound
                    audit(connection, userId, "recovery_vault_read", "v${existing.version}")
                    VaultReadOutcome.Found(vault, existing.updatedAt)
                }
                when (outcome) {
                    VaultReadOutcome.Denied ->
                        call.respond(HttpStatusCode.Forbidden, ErrorResponse("recovery authorization invalid"))
                    VaultReadOutcome.NotFound ->
                        call.respond(HttpStatusCode.NotFound, ErrorResponse("recovery vault not found"))
                    is VaultReadOutcome.Found -> call.respond(
                        RecoveryVaultResponse(
                            vault = outcome.vault,
                            checkpoint = RecoveryVaultCheckpointDto(
                                accountId = outcome.vault.accountId,
                                vaultId = outcome.vault.vaultId,
                                version = outcome.vault.version,
                                authorityEpoch = outcome.vault.authorityEpoch,
                                payloadSha256 = outcome.vault.payloadSha256,
                                updatedAt = outcome.updatedAt
                            )
                        )
                    )
                }
            }
        }

        get("/audit") {
            if (!call.requireSecurityToken(database)) return@get
            val userId = call.callerUserId()
            val entries = database.read { connection ->
                connection.queryList(
                    "SELECT action, detail, at FROM security_audit WHERE user_id = ? " +
                        "ORDER BY at DESC, id DESC LIMIT 200",
                    userId
                ) {
                    SecurityAuditEntryDto(
                        action = it.getString(1) ?: "",
                        detail = it.getString(2) ?: "",
                        at = it.getLong(3)
                    )
                }
            }
            call.respond(SecurityAuditResponse(entries = entries))
        }
    }
}

// ---------------------------------------------------------------------------
// Storage helpers
// ---------------------------------------------------------------------------

private sealed interface AuthorityPutOutcome {
    data class Saved(val authority: SecurityAuthorityDto) : AuthorityPutOutcome
    data class Conflict(val reason: String) : AuthorityPutOutcome
}

private sealed interface RecordsPutOutcome {
    data class Saved(val records: List<SecurityRecordDto>) : RecordsPutOutcome
    data class Conflict(val recordId: String) : RecordsPutOutcome
}

private sealed interface TotpSetupOutcome {
    data object AlreadyEnabled : TotpSetupOutcome
    data class Prepared(val secret: String, val uri: String) : TotpSetupOutcome
}

private sealed interface TotpConfirmOutcome {
    data object SetupRequired : TotpConfirmOutcome
    data object AlreadyConfirmed : TotpConfirmOutcome
    data object InvalidCode : TotpConfirmOutcome
    data class Confirmed(val codes: List<String>) : TotpConfirmOutcome
}

private sealed interface RecoveryRequestOutcome {
    data object FactorRequired : RecoveryRequestOutcome
    data object InvalidCode : RecoveryRequestOutcome
    data class Created(val requestId: String, val expiresAt: Long) : RecoveryRequestOutcome
}

private sealed interface VaultPutOutcome {
    data class Saved(val vault: RecoveryVaultDto, val updatedAt: Long) : VaultPutOutcome
    data class Conflict(val reason: String) : VaultPutOutcome
}

private sealed interface VaultReadOutcome {
    data object Denied : VaultReadOutcome
    data object NotFound : VaultReadOutcome
    data class Found(val vault: RecoveryVaultDto, val updatedAt: Long) : VaultReadOutcome
}

private data class TotpRow(
    val secret: String,
    val confirmed: Boolean,
    val backupHashes: String
)

private data class StoredVault(
    val vaultJson: String,
    val vaultId: String,
    val version: Long,
    val authorityEpoch: Long,
    val policyVersion: Int,
    val payloadSha256: String,
    val updatedAt: Long
)

private data class RecoveryAuthRow(
    val requestId: String,
    val userId: Long,
    val expiresAt: Long,
    val consumed: Boolean
)

private data class VerifiedFactor(
    val method: String,
    val updatedBackupHashes: String?
)

private fun loadAuthority(connection: Connection, userId: Long): SecurityAuthorityDto? =
    connection.query(
        "SELECT account_id, authority_id, authority_epoch, public_key, updated_at " +
            "FROM security_authority WHERE user_id = ?",
        userId
    ) {
        SecurityAuthorityDto(
            accountId = it.getString(1) ?: "",
            authorityId = it.getString(2) ?: "",
            authorityEpoch = it.getLong(3),
            publicKey = it.getString(4) ?: "",
            updatedAt = it.getLong(5)
        )
    }

private fun loadTotp(connection: Connection, userId: Long): TotpRow? =
    connection.query(
        "SELECT secret, confirmed, backup_hashes FROM security_totp WHERE user_id = ?",
        userId
    ) {
        TotpRow(
            secret = it.getString(1) ?: "",
            confirmed = it.getInt(2) != 0,
            backupHashes = it.getString(3) ?: ""
        )
    }

private fun loadVault(connection: Connection, userId: Long): StoredVault? =
    connection.query(
        "SELECT vault_json, vault_id, version, authority_epoch, policy_version, payload_sha256, updated_at " +
            "FROM recovery_vaults WHERE user_id = ?",
        userId
    ) {
        StoredVault(
            vaultJson = it.getString(1) ?: "",
            vaultId = it.getString(2) ?: "",
            version = it.getLong(3),
            authorityEpoch = it.getLong(4),
            policyVersion = it.getInt(5),
            payloadSha256 = it.getString(6) ?: "",
            updatedAt = it.getLong(7)
        )
    }

private fun java.sql.ResultSet.readSecurityRecord(): SecurityRecordDto = SecurityRecordDto(
    recordId = getString(1) ?: "",
    kind = getString(2) ?: "",
    payload = getString(3) ?: "",
    createdAt = getLong(4)
)

private fun audit(connection: Connection, userId: Long, action: String, detail: String) {
    connection.execute(
        "INSERT INTO security_audit(user_id, action, detail, at) VALUES(?,?,?,?)",
        userId, action.take(64), detail.take(256), System.currentTimeMillis()
    )
    // Bound the per-account audit trail.
    connection.execute(
        "DELETE FROM security_audit WHERE user_id = ? AND id NOT IN (" +
            "SELECT id FROM security_audit WHERE user_id = ? ORDER BY id DESC LIMIT 200)",
        userId, userId
    )
}

/** Accepts either a TOTP code or a one-time backup code, consuming the latter. */
private fun verifySecondFactor(row: TotpRow, code: String, nowMs: Long): VerifiedFactor? {
    if (code.isEmpty()) return null
    val hashes = row.backupHashes.split(',').filter { it.isNotBlank() }
    val codeHash = sha256Hex(code.uppercase())
    if (hashes.any { constantTimeEquals(it, codeHash) }) {
        val remaining = hashes.filterNot { constantTimeEquals(it, codeHash) }
        return VerifiedFactor("backup_code", remaining.joinToString(","))
    }
    if (SecurityTotp.verify(row.secret, code, nowMs)) {
        return VerifiedFactor("totp", null)
    }
    return null
}

private fun constantTimeEquals(a: String, b: String): Boolean =
    MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

/** Minimal RFC 6238 TOTP (SHA-1, 6 digits, 30 s, ±1 step) for Hub 2FA. */
internal object SecurityTotp {
    private const val PERIOD_SECONDS = 30L
    private const val DIGITS = 6
    private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    private val random = SecureRandom()

    fun newSecret(): String {
        val bytes = ByteArray(20)
        random.nextBytes(bytes)
        return base32Encode(bytes)
    }

    fun newBackupCodes(): List<String> =
        List(8) { buildString(10) { repeat(10) { append(ALPHABET[random.nextInt(ALPHABET.length)]) } } }

    fun verify(secretBase32: String, code: String, nowMs: Long): Boolean {
        val clean = code.trim().replace(" ", "")
        if (!Regex("\\d{6}").matches(clean)) return false
        val secret = runCatching { base32Decode(secretBase32) }.getOrNull() ?: return false
        val step = nowMs / (PERIOD_SECONDS * 1000L)
        for (offset in -1L..1L) {
            val candidate = code(secret, step + offset)
            if (constantTimeEquals(candidate, clean)) return true
        }
        return false
    }

    /** Exposed for tests with a controlled clock. */
    fun codeFor(secretBase32: String, nowMs: Long): String {
        val secret = base32Decode(secretBase32)
        return code(secret, nowMs / (PERIOD_SECONDS * 1000L))
    }

    private fun code(secret: ByteArray, step: Long): String {
        val message = ByteArray(8)
        var value = step
        for (i in 7 downTo 0) {
            message[i] = (value and 0xff).toByte()
            value = value ushr 8
        }
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(secret, "HmacSHA1"))
        val digest = mac.doFinal(message)
        val offset = digest[digest.size - 1].toInt() and 0x0f
        val binary = ((digest[offset].toInt() and 0x7f) shl 24) or
            ((digest[offset + 1].toInt() and 0xff) shl 16) or
            ((digest[offset + 2].toInt() and 0xff) shl 8) or
            (digest[offset + 3].toInt() and 0xff)
        return (binary % 1_000_000).toString().padStart(DIGITS, '0')
    }

    private fun base32Encode(bytes: ByteArray): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        val output = StringBuilder()
        var buffer = 0
        var bitsLeft = 0
        for (byte in bytes) {
            buffer = (buffer shl 8) or (byte.toInt() and 0xff)
            bitsLeft += 8
            while (bitsLeft >= 5) {
                bitsLeft -= 5
                output.append(alphabet[(buffer ushr bitsLeft) and 0x1f])
            }
        }
        if (bitsLeft > 0) {
            output.append(alphabet[(buffer shl (5 - bitsLeft)) and 0x1f])
        }
        return output.toString()
    }

    private fun base32Decode(value: String): ByteArray {
        val clean = value.trim().trimEnd('=').uppercase()
        val output = java.io.ByteArrayOutputStream()
        var buffer = 0
        var bitsLeft = 0
        for (char in clean) {
            val index = when (char) {
                in 'A'..'Z' -> char - 'A'
                in '2'..'7' -> char - '2' + 26
                else -> throw IllegalArgumentException("invalid base32")
            }
            buffer = (buffer shl 5) or index
            bitsLeft += 5
            if (bitsLeft >= 8) {
                bitsLeft -= 8
                output.write((buffer ushr bitsLeft) and 0xff)
            }
        }
        return output.toByteArray()
    }
}

private suspend fun ApplicationCall.requireSecurityToken(database: Database): Boolean =
    requireToken(database)

private fun ApplicationCall.remoteHost(): String = runCatching {
    request.origin.remoteHost
}.getOrDefault("")
