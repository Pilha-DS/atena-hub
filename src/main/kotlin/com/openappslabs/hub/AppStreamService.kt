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

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.ResultSet

/**
 * The universal app streams of Atena Protocol v1.
 *
 * One row per `(user, app_id, atena_id)` holding the whole snapshot the app
 * sent. The hub does not parse it: it stores the JSON text, hashes it for the
 * ETag and returns it byte for byte. That is what lets a new app use the hub
 * without a new endpoint or a new server release.
 *
 * Two clocks matter and they are different things:
 *
 *  - [AppStreamDto.updatedAt] is the **app** clock and decides the merge;
 *  - [AppStreamDto.revision] is a **server** counter, monotonic per stream,
 *    used by the app as an optimistic-lock token (`baseRevision`).
 */
class AppStreamService(
    private val database: Database,
    private val maxSnapshotBytes: Long
) {
    private val log = LoggerFactory.getLogger(AppStreamService::class.java)

    /** Streams visible to one account, newest activity first. */
    fun list(userId: Long): List<AppStreamSummaryDto> = database.read { connection ->
        connection.queryList(
            """
            SELECT app_id, atena_id, contract, revision, updated_at, size, deleted, server_time,
                   origin_device_id, security_profile, security_version
            FROM app_streams
            WHERE user_id = ?
            ORDER BY updated_at DESC
            LIMIT 500
            """.trimIndent(),
            userId
        ) {
            AppStreamSummaryDto(
                appId = it.getString(1) ?: "",
                atenaId = it.getString(2) ?: "",
                contract = it.getString(3) ?: "",
                revision = it.getLong(4),
                updatedAt = it.getLong(5),
                sizeBytes = it.getLong(6),
                originDeviceId = it.getString(9) ?: "",
                deleted = it.getInt(7) != 0,
                serverTime = it.getLong(8),
                securityProfile = it.getString(10) ?: StreamSecurityRules.LEGACY,
                securityVersion = it.getInt(11)
            )
        }
    }

    /** The current snapshot, or `null` when the stream never existed. */
    fun read(userId: Long, appId: String, atenaId: String): AppStreamDto? = database.read { connection ->
        load(connection, userId, appId, atenaId)?.dto
    }

    /** Every stream of every account, for the admin screen. */
    fun all(): List<AppStreamSummaryDto> = database.read { connection ->
        connection.queryList(
            """
            SELECT app_id, atena_id, contract, revision, updated_at, size, deleted, server_time,
                   origin_device_id, security_profile, security_version
            FROM app_streams
            ORDER BY updated_at DESC
            LIMIT 200
            """.trimIndent()
        ) {
            AppStreamSummaryDto(
                appId = it.getString(1) ?: "",
                atenaId = it.getString(2) ?: "",
                contract = it.getString(3) ?: "",
                revision = it.getLong(4),
                updatedAt = it.getLong(5),
                sizeBytes = it.getLong(6),
                originDeviceId = it.getString(9) ?: "",
                deleted = it.getInt(7) != 0,
                serverTime = it.getLong(8),
                securityProfile = it.getString(10) ?: StreamSecurityRules.LEGACY,
                securityVersion = it.getInt(11)
            )
        }
    }

    /**
     * The `ETag` the `GET` returns: revision plus content digest. A change in
     * either means the client must download again.
     */
    fun etag(userId: Long, appId: String, atenaId: String): String? = database.read { connection ->
        load(connection, userId, appId, atenaId)?.let { "\"${it.dto.revision}-${it.digest}\"" }
    }

    /** Whether the stream exists, so a blob cannot hang off a typo. */
    fun exists(userId: Long, appId: String, atenaId: String): Boolean = database.read { connection ->
        connection.query(
            "SELECT 1 FROM app_streams WHERE user_id = ? AND app_id = ? AND atena_id = ?",
            userId, appId, atenaId
        ) { true } != null
    }

    /** One push, resolved and committed in a single transaction. */
    fun push(
        userId: Long,
        appId: String,
        atenaId: String,
        request: AppStreamPushRequest,
        remoteIp: String = "",
        caller: String = "",
        bytesIn: Long = 0L
    ): PushResult {
        if (!Identifiers.contract(request.contract)) return PushResult.Invalid
        val data = request.data
        val encoded = data?.toString()
        if (encoded != null && encoded.toByteArray(Charsets.UTF_8).size > maxSnapshotBytes) {
            return PushResult.TooLarge
        }

        val incomingProfile = StreamSecurityRules.normalizeProfile(request.securityProfile)
            ?: return PushResult.InvalidSecureEnvelope

        return database.write { connection ->
            val current = load(connection, userId, appId, atenaId)
            val now = System.currentTimeMillis()

            // 0. Security profile: once SECURE, reject downgrades and malformed
            //    secure envelopes before contract/revision rules can be bypassed.
            val security = StreamSecurityRules.check(
                existingProfileRaw = current?.dto?.securityProfile,
                existingVersion = current?.dto?.securityVersion ?: 0,
                incomingProfileRaw = incomingProfile,
                incomingVersion = request.securityVersion,
                data = data
            )
            when (security) {
                StreamSecurityRuleResult.DOWNGRADE_REJECTED -> {
                    val winner = current?.dto
                    if (winner == null) return@write PushResult.InvalidSecureEnvelope
                    return@write PushResult.Conflict(
                        reason = "security downgrade rejected",
                        stream = winner
                    )
                }
                StreamSecurityRuleResult.INVALID_SECURE_ENVELOPE ->
                    return@write PushResult.InvalidSecureEnvelope
                StreamSecurityRuleResult.OK -> Unit
            }

            // 1. Contract: the hub cannot migrate an opaque payload, so a
            //    different format is a conflict the app must resolve.
            if (!request.force && current != null && current.dto.contract.isNotEmpty() &&
                current.dto.contract != request.contract
            ) {
                return@write PushResult.Conflict(
                    reason = "contract mismatch: stored ${current.dto.contract}, sent ${request.contract}",
                    stream = current.dto
                )
            }
            // 2. Optimistic lock: the app says which revision it based on.
            if (!request.force && request.baseRevision != null && current != null &&
                current.dto.revision != request.baseRevision
            ) {
                return@write PushResult.Conflict(
                    reason = "revision mismatch: stored ${current.dto.revision}, based on ${request.baseRevision}",
                    stream = current.dto
                )
            }
            // 3. Merge: last write wins on the app clock, ties broken by device.
            val incomingUpdated = request.updatedAt.coerceAtLeast(0L)
            val incomingOrigin = request.originDeviceId.trim().take(128)
            if (current != null && !request.force &&
                !wins(incomingUpdated, incomingOrigin, current.dto.updatedAt, current.dto.originDeviceId)
            ) {
                log.debug("app stream {}/{} ignored: {} <= {}", appId, atenaId, incomingUpdated, current.dto.updatedAt)
                recordActivity(connection, appId, atenaId, caller, remoteIp, request, bytesIn, pulled = true)
                return@write PushResult.Ignored(current.dto)
            }

            val bytes = encoded?.toByteArray(Charsets.UTF_8)
            val revision = (current?.dto?.revision ?: 0L) + 1
            connection.execute(
                """
                INSERT INTO app_streams(user_id, app_id, atena_id, contract, revision, content_type,
                                        data, digest, size, updated_at, server_time, origin_device_id,
                                        deleted, deleted_at, security_profile, security_version)
                VALUES(?,?,?,?,?,'application/json',?,?,?,?,?,?,0,0,?,?)
                ON CONFLICT(user_id, app_id, atena_id) DO UPDATE SET
                    contract = excluded.contract,
                    revision = excluded.revision,
                    data = excluded.data,
                    digest = excluded.digest,
                    size = excluded.size,
                    updated_at = excluded.updated_at,
                    server_time = excluded.server_time,
                    origin_device_id = excluded.origin_device_id,
                    deleted = 0,
                    deleted_at = 0,
                    security_profile = excluded.security_profile,
                    security_version = excluded.security_version
                """.trimIndent(),
                userId, appId, atenaId, request.contract, revision,
                encoded, sha256Hex(bytes ?: ByteArray(0)), bytes?.size ?: 0,
                incomingUpdated, now, incomingOrigin,
                incomingProfile, request.securityVersion.coerceAtLeast(0)
            )
            recordActivity(connection, appId, atenaId, caller, remoteIp, request, bytesIn, pulled = false)
            log.info(
                "app stream {}/{} r{} in ({} B from {})",
                appId, atenaId, revision, bytes?.size ?: 0, incomingOrigin.ifEmpty { "app" }
            )
            PushResult.Applied(
                AppStreamDto(
                    appId = appId,
                    atenaId = atenaId,
                    contract = request.contract,
                    revision = revision,
                    updatedAt = incomingUpdated,
                    serverTime = now,
                    originDeviceId = incomingOrigin,
                    deleted = false,
                    data = data ?: Json.parseToJsonElement("null"),
                    securityProfile = incomingProfile,
                    securityVersion = request.securityVersion.coerceAtLeast(0)
                )
            )
        }
    }

    /** Marks the stream as removed; the next newer push resurrects it. */
    fun delete(
        userId: Long,
        appId: String,
        atenaId: String,
        version: Long? = null,
        caller: String = "",
        remoteIp: String = ""
    ): AppStreamDto? = database.write { connection ->
        val current = load(connection, userId, appId, atenaId) ?: return@write null
        if (current.dto.deleted) return@write current.dto
        val now = System.currentTimeMillis()
        val updatedAt = maxOf(version ?: 0L, now)
        val revision = current.dto.revision + 1
        connection.execute(
            "UPDATE app_streams SET revision = ?, data = NULL, digest = '', size = 0, " +
                "updated_at = ?, server_time = ?, deleted = 1, deleted_at = ? " +
                "WHERE user_id = ? AND app_id = ? AND atena_id = ?",
            revision, updatedAt, now, now, userId, appId, atenaId
        )
        database.recordActivity(
            connection,
            SyncActivity(
                stream = "app:$appId/$atenaId",
                tokenLabel = caller,
                deviceId = deviceKey("", remoteIp),
                deviceName = "",
                ip = remoteIp,
                pushed = 1
            )
        )
        log.info("app stream {}/{} deleted (r{})", appId, atenaId, revision)
        current.dto.copy(
            revision = revision,
            updatedAt = updatedAt,
            serverTime = now,
            deleted = true,
            data = null
        )
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    private fun recordActivity(
        connection: Connection,
        appId: String,
        atenaId: String,
        caller: String,
        remoteIp: String,
        request: AppStreamPushRequest,
        bytesIn: Long,
        pulled: Boolean
    ) {
        database.recordActivity(
            connection,
            SyncActivity(
                stream = "app:$appId/$atenaId",
                tokenLabel = caller,
                deviceId = deviceKey(request.originDeviceId, remoteIp),
                deviceName = "",
                ip = remoteIp,
                pushed = if (pulled) 0 else 1,
                pulled = if (pulled) 1 else 0,
                bytesIn = bytesIn,
                bytesOut = 0
            )
        )
    }

    private fun load(connection: Connection, userId: Long, appId: String, atenaId: String): Loaded? =
        connection.query(
            "SELECT app_id, atena_id, contract, revision, data, digest, updated_at, server_time, " +
                "origin_device_id, deleted, security_profile, security_version FROM app_streams " +
                "WHERE user_id = ? AND app_id = ? AND atena_id = ?",
            userId, appId, atenaId
        ) { it.readStream() }

    private fun ResultSet.readStream(): Loaded {
        val deleted = getInt("deleted") != 0
        val raw = getString("data")
        return Loaded(
            dto = AppStreamDto(
                appId = getString("app_id") ?: "",
                atenaId = getString("atena_id") ?: "",
                contract = getString("contract") ?: "",
                revision = getLong("revision"),
                updatedAt = getLong("updated_at"),
                serverTime = getLong("server_time"),
                originDeviceId = getString("origin_device_id") ?: "",
                deleted = deleted,
                data = if (deleted || raw == null) null else parse(raw),
                securityProfile = getString("security_profile") ?: StreamSecurityRules.LEGACY,
                securityVersion = getInt("security_version")
            ),
            digest = getString("digest") ?: ""
        )
    }

    private fun parse(raw: String): JsonElement? =
        runCatching { Json.parseToJsonElement(raw) }.getOrNull()

    /** LWW with a deterministic tie-break, so two replicas always agree. */
    private fun wins(
        incomingUpdated: Long,
        incomingOrigin: String,
        storedUpdated: Long,
        storedOrigin: String
    ): Boolean = when {
        incomingUpdated > storedUpdated -> true
        incomingUpdated < storedUpdated -> false
        // Equal clock: the higher device id wins, and an empty incoming origin
        // never overrides a stored snapshot.
        else -> incomingOrigin.isNotEmpty() && incomingOrigin > storedOrigin
    }

    private class Loaded(val dto: AppStreamDto, val digest: String)
}

/** What a push did. `Applied`/`Ignored` are both 200; `Conflict` is 409. */
sealed interface PushResult {
    data class Applied(val stream: AppStreamDto) : PushResult

    /** The stored snapshot is newer; it comes back so the app converges. */
    data class Ignored(val stream: AppStreamDto) : PushResult

    data class Conflict(val reason: String, val stream: AppStreamDto) : PushResult

    data object TooLarge : PushResult

    data object Invalid : PushResult

    data object InvalidSecureEnvelope : PushResult
}
