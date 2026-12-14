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

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/**
 * Wire format shared with the clients.
 *
 * The same JSON is produced by the Android and the Linux app, so every field is
 * optional on the way in: a client that is one version behind still syncs, and
 * unknown fields are ignored by the server.
 */

/** A note as it travels. `updatedTime` is the client clock used for LWW. */
@Serializable
data class NoteDto(
    val uuid: String = "",
    val title: String = "",
    val content: String = "",
    val category: String = "",
    val createdTime: Long = 0L,
    val updatedTime: Long = 0L,
    val isPinned: Boolean = false,
    val isLocked: Boolean = false,
    val isTrashed: Boolean = false,
    val openInEditMode: Boolean? = null,
    val isEncrypted: Boolean = false,
    val encryptionSalt: String? = null,
    /** Ciphertext only: the server never sees the password or the plain text. */
    val encryptedContent: String? = null,
    val format: String = "text"
)

/** A hard deletion. Soft deletes travel as a normal note with `isTrashed`. */
@Serializable
data class DeletionDto(
    val uuid: String = "",
    val deletedAt: Long = 0L
)

@Serializable
data class SyncRequest(
    /** Server sequence the client already has; `0` means "send me everything". */
    val cursor: Long = 0L,
    /** Stable per-install id, so the server recognizes a returning device. */
    val deviceId: String = "",
    /** Human name the app asks for on first connect ("Pixel 8", "notebook"). */
    val deviceName: String = "",
    val notes: List<NoteDto> = emptyList(),
    val deletions: List<DeletionDto> = emptyList(),
    val categories: List<String> = emptyList()
)

/** A device that has synced at least once. Server-side only, never synced. */
@Serializable
data class DeviceDto(
    val id: String = "",
    val name: String = "",
    val lastSeen: Long = 0L,
    val lastIp: String = ""
)

@Serializable
data class SyncResponse(
    /** Store this and send it as [SyncRequest.cursor] next time. */
    val cursor: Long = 0L,
    /** Server clock, so the client can warn about clock skew hurting LWW. */
    val serverTime: Long = 0L,
    val notes: List<NoteDto> = emptyList(),
    val deletions: List<DeletionDto> = emptyList(),
    val categories: List<String> = emptyList()
)

@Serializable
data class PingResponse(
    val status: String = "ok",
    val serverTime: Long = 0L,
    val version: String = BuildInfo.VERSION,
    /** Capability flag: this hub hosts the universal store (records + files). */
    val universalStore: Boolean = true
)

@Serializable
data class StatsResponse(
    val notes: Int = 0,
    val trashed: Int = 0,
    val tombstones: Int = 0,
    val categories: Int = 0,
    val cursor: Long = 0L,
    val serverTime: Long = 0L,
    /** Which devices have connected, newest first. */
    val devices: List<DeviceDto> = emptyList()
)

@Serializable
data class ErrorResponse(
    val error: String
)

/** A generic success for routes that have nothing else to say. */
@Serializable
data class OkResponse(
    val ok: Boolean = true
)


// ---------------------------------------------------------------------------
// Admin: the people allowed in, and what each device has been doing.
// ---------------------------------------------------------------------------

/**
 * A token handed to one client. The secret is only present in the response
 * that creates it; everywhere else only the prefix is shown, so a stolen
 * database dump does not hand out working tokens by itself.
 */
@Serializable
data class TokenDto(
    val id: Long = 0L,
    val label: String = "",
    val prefix: String = "",
    val createdAt: Long = 0L,
    val revoked: Boolean = false,
    /** Empty = every namespace; otherwise a comma-separated allowlist. */
    val scope: String = "",
    val secret: String? = null
)

/** A sync round, as the admin screen lists it (newest first). */
@Serializable
data class ActivityDto(
    val at: Long = 0L,
    val tokenLabel: String = "",
    val deviceId: String = "",
    val deviceName: String = "",
    val ip: String = "",
    val stream: String = "",
    val pushed: Int = 0,
    val pulled: Int = 0,
    val bytesIn: Long = 0L,
    val bytesOut: Long = 0L
)

/** Totals per device, joined with its last sync. */
@Serializable
data class DeviceSummaryDto(
    val id: String = "",
    val name: String = "",
    val ip: String = "",
    val lastStream: String = "",
    val lastSync: Long = 0L,
    val tokenLabel: String = "",
    val pushed: Int = 0,
    val pulled: Int = 0,
    val bytesIn: Long = 0L,
    val bytesOut: Long = 0L,
    val rounds: Int = 0
)

/** What one sync round did; written by the sync services, shown in the admin. */
data class SyncActivity(
    val stream: String,
    val tokenLabel: String,
    val deviceId: String,
    val deviceName: String,
    val ip: String,
    val pushed: Int = 0,
    val pulled: Int = 0,
    val bytesIn: Long = 0L,
    val bytesOut: Long = 0L
)

// ---------------------------------------------------------------------------
// Universal store: any app, any shape of data, no server release required.
// ---------------------------------------------------------------------------

/**
 * One record of the universal store.
 *
 * The hub never looks inside [payload]: it is the app's own JSON (or plain
 * text), stored and returned byte for byte. That is what lets a new app use
 * the hub without a new endpoint here — the server only understands the
 * envelope (key, clocks, cursor), not the content.
 *
 * [updatedTime] is the client clock and decides last-write-wins, exactly like
 * on a note.
 */
@Serializable
data class StoreRecordDto(
    val key: String = "",
    val payload: String = "",
    val createdTime: Long = 0L,
    val updatedTime: Long = 0L
)

@Serializable
data class StoreDeletionDto(
    val key: String = "",
    val deletedAt: Long = 0L
)

@Serializable
data class StoreSyncRequest(
    /** Cursor of this collection only; `0` means "send me everything". */
    val cursor: Long = 0L,
    val deviceId: String = "",
    val deviceName: String = "",
    val records: List<StoreRecordDto> = emptyList(),
    val deletions: List<StoreDeletionDto> = emptyList()
)

@Serializable
data class StoreSyncResponse(
    val cursor: Long = 0L,
    val serverTime: Long = 0L,
    val records: List<StoreRecordDto> = emptyList(),
    val deletions: List<StoreDeletionDto> = emptyList()
)

/** A namespace/collection pair that already holds data. */
@Serializable
data class StoreStreamDto(
    val namespace: String = "",
    val collection: String = "",
    val records: Int = 0,
    val deleted: Int = 0,
    val bytes: Long = 0L,
    val cursor: Long = 0L,
    val lastWrite: Long = 0L
)

@Serializable
data class StoreStreamsResponse(
    val streams: List<StoreStreamDto> = emptyList()
)

/**
 * Metadata of an uploaded file. The bytes never travel in JSON: they are
 * content-addressed on disk and fetched by the same [name].
 *
 * [hash] is the SHA-256 of the content, used both as the ETag and as the
 * deduplication key: the same file uploaded by two apps is stored once.
 */
@Serializable
data class BlobDto(
    val namespace: String = "",
    val name: String = "",
    val hash: String = "",
    val size: Long = 0L,
    val contentType: String = "application/octet-stream",
    val createdTime: Long = 0L,
    val updatedTime: Long = 0L,
    val deleted: Boolean = false
)

@Serializable
data class BlobListResponse(
    val namespace: String = "",
    val blobs: List<BlobDto> = emptyList()
)

// ---------------------------------------------------------------------------
// Agenda: events, independent of the notes contract.
// ---------------------------------------------------------------------------

/**
 * An event as it travels between the Agenda clients.
 *
 * `updatedTime` is the client clock and decides last-write-wins, exactly like
 * on a note. A recurring series is not expanded: the client stores the events
 * it created, one row each.
 */
@Serializable
data class AgendaEventDto(
    val uuid: String = "",
    val title: String = "",
    val description: String = "",
    val location: String = "",
    /** Epoch millis. An all-day event spans local midnight to local midnight. */
    val startTime: Long = 0L,
    val endTime: Long = 0L,
    val allDay: Boolean = false,
    /** Optional accent color, as `#RRGGBB`. */
    val color: String = "",
    val createdTime: Long = 0L,
    val updatedTime: Long = 0L
)

@Serializable
data class AgendaDeletionDto(
    val uuid: String = "",
    val deletedAt: Long = 0L
)

@Serializable
data class AgendaSyncRequest(
    /** Cursor of the agenda stream, not the notes one. `0` means everything. */
    val cursor: Long = 0L,
    val deviceId: String = "",
    val deviceName: String = "",
    val events: List<AgendaEventDto> = emptyList(),
    val deletions: List<AgendaDeletionDto> = emptyList()
)

@Serializable
data class AgendaSyncResponse(
    val cursor: Long = 0L,
    val serverTime: Long = 0L,
    val events: List<AgendaEventDto> = emptyList(),
    val deletions: List<AgendaDeletionDto> = emptyList()
)

/**
 * A quick timer ("assunto rápido") as it travels.
 *
 * Only the end matters: the app shows a countdown to [endTime], so a timer
 * created on the phone already knows when it rings on the desktop. The
 * duration is input, not state — it never needs to cross the wire.
 */
@Serializable
data class AgendaTimerDto(
    val uuid: String = "",
    val title: String = "",
    /** Epoch millis when the countdown reaches zero. */
    val endTime: Long = 0L,
    val createdTime: Long = 0L,
    val updatedTime: Long = 0L
)

@Serializable
data class AgendaTimerDeletionDto(
    val uuid: String = "",
    val deletedAt: Long = 0L
)

@Serializable
data class AgendaTimerSyncRequest(
    /** Cursor of the timer stream, separate from the events one. */
    val cursor: Long = 0L,
    val deviceId: String = "",
    val deviceName: String = "",
    val timers: List<AgendaTimerDto> = emptyList(),
    val deletions: List<AgendaTimerDeletionDto> = emptyList()
)

@Serializable
data class AgendaTimerSyncResponse(
    val cursor: Long = 0L,
    val serverTime: Long = 0L,
    val timers: List<AgendaTimerDto> = emptyList(),
    val deletions: List<AgendaTimerDeletionDto> = emptyList()
)

// ---------------------------------------------------------------------------
// Hub: the server is a host for several tools, not only the notes sync.
// ---------------------------------------------------------------------------

/** What a tool is, as listed by `GET /api/v1/tools`. */
@Serializable
data class ToolDto(
    val id: String = "",
    val name: String = "",
    val description: String = "",
    val version: String = BuildInfo.VERSION
)

@Serializable
data class ToolsResponse(
    val hub: String = BuildInfo.VERSION,
    val tools: List<ToolDto> = emptyList()
)

/**
 * How a tool's data is exposed to another app. The body of an encrypted note is
 * never sent: only the metadata, so a client can say "this note is locked"
 * without being able to read it.
 */
@Serializable
data class ToolNoteDto(
    val uuid: String = "",
    val title: String = "",
    val content: String = "",
    val category: String = "",
    val createdTime: Long = 0L,
    val updatedTime: Long = 0L,
    val format: String = "text",
    val isPinned: Boolean = false,
    val isTrashed: Boolean = false,
    val isEncrypted: Boolean = false
)

@Serializable
data class ToolNotesResponse(
    val tool: String = "jotter",
    val total: Int = 0,
    /** When the client asked only for what changed. */
    val cursor: Long = 0L,
    val notes: List<ToolNoteDto> = emptyList()
)

@Serializable
data class HealthResponse(
    val status: String = "ok",
    val version: String = BuildInfo.VERSION,
    val notes: Int = 0,
    val tools: Int = 0
)

/**
 * The JSON the wire uses. The admin ledger measures a response with it, so both
 * sides of the server size a payload the same way the client will decode it.
 */
internal val WIRE_JSON = kotlinx.serialization.json.Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = true
}

// ---------------------------------------------------------------------------
// Atena Protocol v1: universal app streams (see PROTOCOL.md at the repo root).
// ---------------------------------------------------------------------------

/**
 * A stream is one snapshot of app-owned state, keyed by
 * `(user, app_id, atena_id)`. The hub never reads [data]: it is the app's own
 * JSON, stored and returned byte for byte.
 *
 * [revision] is monotonic per stream and is what the app uses as a version
 * token (`baseRevision`); [updatedAt] is the app clock and decides the merge
 * (last write wins, with [originDeviceId] breaking ties).
 */
@Serializable
data class AppStreamDto(
    val appId: String = "",
    val atenaId: String = "",
    val contract: String = "",
    val revision: Long = 0L,
    val updatedAt: Long = 0L,
    val serverTime: Long = 0L,
    val originDeviceId: String = "",
    val deleted: Boolean = false,
    /** The snapshot itself; `null` on a tombstone. */
    val data: JsonElement? = null,
    /** LEGACY, MIGRATING or SECURE; additive defaults keep old clients working. */
    val securityProfile: String = "LEGACY",
    val securityVersion: Int = 0
)

/** The same stream without the payload, for discovery and the admin screen. */
@Serializable
data class AppStreamSummaryDto(
    val appId: String = "",
    val atenaId: String = "",
    val contract: String = "",
    val revision: Long = 0L,
    val updatedAt: Long = 0L,
    val sizeBytes: Long = 0L,
    val originDeviceId: String = "",
    val deleted: Boolean = false,
    val serverTime: Long = 0L,
    val securityProfile: String = "LEGACY",
    val securityVersion: Int = 0
)

@Serializable
data class AppStreamListResponse(
    val streams: List<AppStreamSummaryDto> = emptyList()
)

/**
 * A push. [baseRevision] is optional: when it is present and differs from the
 * stored revision, the hub answers 409 with the winning snapshot so the app
 * can merge under its own contract instead of blindly losing.
 */
@Serializable
data class AppStreamPushRequest(
    val contract: String = "",
    val updatedAt: Long = 0L,
    val baseRevision: Long? = null,
    val originDeviceId: String = "",
    val force: Boolean = false,
    val data: JsonElement? = null,
    val securityProfile: String = "LEGACY",
    val securityVersion: Int = 0,
    val operationId: String = ""
)

/** A 409 carries the winner, so the app merges without a second request. */
@Serializable
data class AppStreamConflictResponse(
    val error: String,
    val snapshot: AppStreamDto
)

@Serializable
data class AppBlobDto(
    val appId: String = "",
    val atenaId: String = "",
    val name: String = "",
    val hash: String = "",
    val size: Long = 0L,
    val contentType: String = "application/octet-stream",
    val createdTime: Long = 0L,
    val updatedTime: Long = 0L,
    val deleted: Boolean = false
)

@Serializable
data class AppBlobListResponse(
    val appId: String = "",
    val atenaId: String = "",
    val blobs: List<AppBlobDto> = emptyList()
)

// ---------------------------------------------------------------------------
// Security Core: authority, signed records, zero-knowledge recovery vault
// ---------------------------------------------------------------------------

@Serializable
data class SecurityAuthorityDto(
    val accountId: String = "",
    val authorityId: String = "",
    val authorityEpoch: Long = 1L,
    val publicKey: String = "",
    val updatedAt: Long = 0L
)

@Serializable
data class SecurityRecordDto(
    val recordId: String = "",
    val kind: String = "",
    val payload: String = "",
    val createdAt: Long = 0L
)

@Serializable
data class SecurityRecordsRequest(
    val records: List<SecurityRecordDto> = emptyList()
)

@Serializable
data class SecurityRecordsResponse(
    val records: List<SecurityRecordDto> = emptyList()
)

@Serializable
data class SecurityTotpSetupResponse(
    val secret: String = "",
    val otpauthUri: String = "",
    val confirmed: Boolean = false
)

@Serializable
data class SecurityTotpConfirmRequest(
    val code: String = ""
)

@Serializable
data class SecurityTotpConfirmResponse(
    val enabled: Boolean = false,
    val backupCodes: List<String> = emptyList()
)

@Serializable
data class SecurityTotpStatusResponse(
    val enabled: Boolean = false,
    val backupCodesRemaining: Int = 0
)

@Serializable
data class SecurityRecoveryRequest(
    val code: String = ""
)

@Serializable
data class SecurityRecoveryRequestResponse(
    val requestId: String = "",
    val expiresAt: Long = 0L
)

/** Encrypted vault as stored by the Hub; the server never sees plaintext or the secret. */
@Serializable
data class RecoveryVaultDto(
    val format: String = "",
    val accountId: String = "",
    val vaultId: String = "",
    val version: Long = 0L,
    val authorityEpoch: Long = 0L,
    val policyVersion: Int = 0,
    val kdf: JsonElement? = null,
    val nonce: String = "",
    val ciphertext: String = "",
    val payloadSha256: String = "",
    val createdAt: Long = 0L
)

@Serializable
data class RecoveryVaultCheckpointDto(
    val accountId: String = "",
    val vaultId: String = "",
    val version: Long = 0L,
    val authorityEpoch: Long = 0L,
    val payloadSha256: String = "",
    val updatedAt: Long = 0L
)

@Serializable
data class RecoveryVaultResponse(
    val vault: RecoveryVaultDto? = null,
    val checkpoint: RecoveryVaultCheckpointDto? = null
)

@Serializable
data class SecurityAuditEntryDto(
    val action: String = "",
    val detail: String = "",
    val at: Long = 0L
)

@Serializable
data class SecurityAuditResponse(
    val entries: List<SecurityAuditEntryDto> = emptyList()
)

// ---------------------------------------------------------------------------
// Multiuser authentication
// ---------------------------------------------------------------------------

@Serializable
data class AuthRequest(
    val username: String = "",
    val password: String = "",
    /** Free label for the token ("celular", "notebook"); shown in the admin. */
    val label: String = ""
)

@Serializable
data class AuthResponse(
    /** Shown exactly once; only its SHA-256 is stored. */
    val token: String = "",
    val userId: Long = 0L,
    val username: String = "",
    val label: String = "",
    val serverTime: Long = 0L
)

@Serializable
data class MeResponse(
    val userId: Long = 0L,
    val username: String = "",
    val role: String = "",
    val streams: Int = 0,
    val tokens: Int = 0,
    val signup: String = "controlled",
    val serverTime: Long = 0L
)

/** What a client can discover before it has a token. */
@Serializable
data class SignupModeResponse(
    val signup: String = "controlled",
    val passwordMin: Int = 10,
    val serverTime: Long = 0L
)

@Serializable
data class UserDto(
    val id: Long = 0L,
    val username: String = "",
    val role: String = "user",
    val createdAt: Long = 0L,
    val disabled: Boolean = false,
    val streams: Int = 0,
    val tokens: Int = 0
)

@Serializable
data class UserListResponse(
    val users: List<UserDto> = emptyList(),
    val signup: String = "controlled"
)

/** A token created for one user/appliance; the secret exists only in this DTO. */
@Serializable
data class UserTokenDto(
    val id: Long = 0L,
    val userId: Long = 0L,
    val username: String = "",
    val label: String = "",
    val prefix: String = "",
    val createdAt: Long = 0L,
    val lastUsedAt: Long = 0L,
    val revoked: Boolean = false,
    val secret: String? = null
)


// --- remote P2P: presence, rendezvous and relay -----------------------------

/** A device announcing where it can be reached; TTL-based, never permanent. */
@Serializable
data class PresenceRequest(
    val deviceId: String = "",
    val deviceName: String = "",
    val lanHost: String = "",
    val lanPort: Int = 0,
    /** Public endpoint the hub observed, when the client wants to publish it. */
    val endpoint: String = "",
    /** `host`, `client` or `none` for the private AP lane. */
    val apRole: String = "none",
    val capabilities: List<String> = emptyList(),
    val ttlSeconds: Int = 120
)

@Serializable
data class PresenceDto(
    val deviceId: String = "",
    val deviceName: String = "",
    val lanHost: String = "",
    val lanPort: Int = 0,
    val endpoint: String = "",
    val apRole: String = "none",
    val capabilities: List<String> = emptyList(),
    val lastSeenAt: Long = 0L,
    val expiresAt: Long = 0L
)

@Serializable
data class PresenceResponse(
    val devices: List<PresenceDto> = emptyList(),
    val serverTime: Long = 0L
)

/** "I want to reach device X; here is where I am." */
@Serializable
data class RendezvousOfferRequest(
    val fromDeviceId: String = "",
    val toDeviceId: String = "",
    val lanHost: String = "",
    val lanPort: Int = 0,
    val ttlSeconds: Int = 60
)

@Serializable
data class RendezvousOfferResponse(
    val rendezvousId: String = "",
    val expiresAt: Long = 0L
)

/** The other side answering: "reach me at this address". */
@Serializable
data class RendezvousAnswerRequest(
    val deviceId: String = "",
    val lanHost: String = "",
    val lanPort: Int = 0
)

@Serializable
data class RendezvousDto(
    val rendezvousId: String = "",
    val fromDeviceId: String = "",
    val toDeviceId: String = "",
    val lanHost: String = "",
    val lanPort: Int = 0,
    val answerHost: String = "",
    val answerPort: Int = 0,
    val answered: Boolean = false,
    val expiresAt: Long = 0L
)

/** One opaque frame; the hub never looks inside the payload. */
@Serializable
data class RelayFrameRequest(
    val fromDeviceId: String = "",
    val toDeviceId: String = "",
    val kind: String = "frame",
    val payload: String = "",
    val ttlSeconds: Int = 120
)

@Serializable
data class RelayFrameDto(
    val seq: Long = 0L,
    val fromDeviceId: String = "",
    val toDeviceId: String = "",
    val kind: String = "frame",
    val payload: String = "",
    val createdAt: Long = 0L
)

@Serializable
data class RelayFramesResponse(
    val frames: List<RelayFrameDto> = emptyList(),
    val serverTime: Long = 0L
)

/** Storage rows; not part of the wire contract. */
data class PresenceRow(
    val userId: Long,
    val deviceId: String,
    val deviceName: String,
    val lanHost: String,
    val lanPort: Int,
    val endpoint: String,
    val apRole: String,
    val capabilities: String,
    val lastSeenAt: Long,
    val expiresAt: Long
)

data class RendezvousRow(
    val rendezvousId: String,
    val userId: Long,
    val fromDeviceId: String,
    val toDeviceId: String,
    val lanHost: String,
    val lanPort: Int,
    val answerHost: String,
    val answerPort: Int,
    val createdAt: Long,
    val expiresAt: Long
)

data class RelayFrameRow(
    val seq: Long,
    val userId: Long,
    val fromDeviceId: String,
    val toDeviceId: String,
    val kind: String,
    val payload: String,
    val createdAt: Long
)
