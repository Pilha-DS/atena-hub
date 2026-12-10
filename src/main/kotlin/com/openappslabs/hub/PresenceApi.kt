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

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.plugins.origin
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.Json
import java.util.UUID

/**
 * The hub's role in remote P2P: **presence**, **rendezvous** and **relay**.
 *
 * The hub never sees the stream payload of a direct connection — it only
 * tells devices where each other are. When NAT makes a direct path
 * impossible, the relay carries opaque frames, bounded by size, quota and TTL,
 * so a fallback cannot silently become an unmetered free-for-all.
 *
 * Everything is scoped by the account of the token (`callerUserId`), so two
 * people on the same hub never see each other's devices.
 */
fun Route.presenceApi(config: Config, database: Database, sockets: RelaySockets = RelaySockets()) {

    route("/presence") {
        put {
            if (!call.requireToken(database)) return@put
            val body = call.receive<PresenceRequest>()
            val deviceId = body.deviceId.trim()
            if (!Identifiers.atenaId(deviceId)) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse("invalid device_id"))
                return@put
            }
            val now = System.currentTimeMillis()
            val ttl = body.ttlSeconds.coerceIn(MIN_TTL_SECONDS, MAX_TTL_SECONDS)
            val userId = call.callerUserId()
            database.upsertPresence(
                PresenceRow(
                    userId = userId,
                    deviceId = deviceId,
                    deviceName = body.deviceName.take(64),
                    lanHost = body.lanHost.take(64),
                    lanPort = body.lanPort.coerceIn(0, 65535),
                    endpoint = body.endpoint.take(256).ifBlank { call.observedEndpoint() },
                    apRole = body.apRole.take(16),
                    capabilities = body.capabilities.take(16).joinToString(",") { it.take(32) },
                    lastSeenAt = now,
                    expiresAt = now + ttl * 1_000L
                )
            )
            call.respond(HttpStatusCode.OK, PresenceResponse(devices = listOf(), serverTime = now))
        }

        /** Every device of this account that is still inside its TTL. */
        get {
            if (!call.requireToken(database)) return@get
            val now = System.currentTimeMillis()
            val rows = database.presence(call.callerUserId(), now)
            call.respond(
                PresenceResponse(
                    devices = rows.map {
                        PresenceDto(
                            deviceId = it.deviceId,
                            deviceName = it.deviceName,
                            lanHost = it.lanHost,
                            lanPort = it.lanPort,
                            endpoint = it.endpoint,
                            apRole = it.apRole,
                            capabilities = it.capabilities.split(',').filter(String::isNotBlank),
                            lastSeenAt = it.lastSeenAt,
                            expiresAt = it.expiresAt
                        )
                    },
                    serverTime = now
                )
            )
        }
    }

    /** Offer: "I want to reach you; here is where I am." */
    post("/rendezvous") {
        if (!call.requireToken(database)) return@post
        val body = call.receive<RendezvousOfferRequest>()
        val from = body.fromDeviceId.trim()
        val to = body.toDeviceId.trim()
        if (!Identifiers.atenaId(from) || !Identifiers.atenaId(to)) {
            call.respond(HttpStatusCode.BadRequest, ErrorResponse("invalid device id"))
            return@post
        }
        if (from == to) {
            call.respond(HttpStatusCode.BadRequest, ErrorResponse("from and to are the same device"))
            return@post
        }
        val now = System.currentTimeMillis()
        val ttl = body.ttlSeconds.coerceIn(MIN_TTL_SECONDS, RENDEZVOUS_MAX_TTL_SECONDS)
        val id = UUID.randomUUID().toString()
        val expiresAt = now + ttl * 1_000L
        database.insertRendezvous(
            RendezvousRow(
                rendezvousId = id,
                userId = call.callerUserId(),
                fromDeviceId = from,
                toDeviceId = to,
                lanHost = body.lanHost.take(64),
                lanPort = body.lanPort.coerceIn(0, 65535),
                answerHost = "",
                answerPort = 0,
                createdAt = now,
                expiresAt = expiresAt
            )
        )
        call.respond(RendezvousOfferResponse(rendezvousId = id, expiresAt = expiresAt))
    }

    get("/rendezvous/{id}") {
        if (!call.requireToken(database)) return@get
        val userId = call.callerUserId()
        val id = call.parameters["id"].orEmpty()
        val row = database.rendezvous(userId, id, System.currentTimeMillis())
        if (row == null) {
            call.respond(HttpStatusCode.NotFound, ErrorResponse("rendezvous not found or expired"))
            return@get
        }
        call.respond(row.toDto())
    }

    /** Answer from the destination: "you can reach me at this address". */
    post("/rendezvous/{id}/answer") {
        if (!call.requireToken(database)) return@post
        val userId = call.callerUserId()
        val id = call.parameters["id"].orEmpty()
        val body = call.receive<RendezvousAnswerRequest>()
        if (!Identifiers.atenaId(body.deviceId.trim())) {
            call.respond(HttpStatusCode.BadRequest, ErrorResponse("invalid device id"))
            return@post
        }
        val row = database.rendezvous(userId, id, System.currentTimeMillis())
        if (row == null) {
            call.respond(HttpStatusCode.NotFound, ErrorResponse("rendezvous not found or expired"))
            return@post
        }
        if (row.toDeviceId != body.deviceId.trim()) {
            call.respond(HttpStatusCode.Forbidden, ErrorResponse("only the destination can answer"))
            return@post
        }
        database.answerRendezvous(userId, id, body.lanHost.take(64), body.lanPort.coerceIn(0, 65535))
        call.respond(HttpStatusCode.OK, OkResponse(ok = true))
    }

    /**
     * Relay fallback. `toDeviceId` is in the path; the sender is the body's
     * `fromDeviceId`. Frames are opaque and bounded.
     */
    /**
     * Pushes a freshly queued frame to the device, if it is listening. Reading
     * the row back instead of rebuilding it keeps the socket payload identical
     * to the one the pull returns — the client has a single decoder.
     */
    fun wake(userId: Long, to: String, seq: Long, now: Long) {
        val key = sockets.key(userId, to)
        if (!sockets.isLive(key)) return
        val rows = database.relayFrames(userId, to, seq - 1, now, 1)
        if (rows.isEmpty()) return
        sockets.deliver(key, relayJson.encodeToString(RelayFramesResponse.serializer(), relayBatch(rows, now)))
    }

    route("/relay/{deviceId}") {
        post {
            if (!call.requireToken(database)) return@post
            val to = call.parameters["deviceId"].orEmpty()
            if (!Identifiers.atenaId(to)) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse("invalid device id"))
                return@post
            }
            val body = call.receive<RelayFrameRequest>()
            val from = body.fromDeviceId.trim()
            if (!Identifiers.atenaId(from)) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse("invalid device id"))
                return@post
            }
            if (body.payload.length > MAX_FRAME_CHARS) {
                call.respond(HttpStatusCode.PayloadTooLarge, ErrorResponse("frame too large"))
                return@post
            }
            val now = System.currentTimeMillis()
            val userId = call.callerUserId()
            if (database.relayQueueDepth(userId, to, now) >= MAX_QUEUE_DEPTH) {
                call.respond(HttpStatusCode.TooManyRequests, ErrorResponse("relay queue full"))
                return@post
            }
            val ttl = body.ttlSeconds.coerceIn(MIN_TTL_SECONDS, RELAY_MAX_TTL_SECONDS)
            val seq = database.insertRelayFrame(
                userId = userId,
                fromDeviceId = from,
                toDeviceId = to,
                kind = body.kind.take(32).ifBlank { "frame" },
                payload = body.payload,
                expiresAt = now + ttl * 1_000L
            )
            // The queue was written first, so this is only a shortcut: a device
            // holding a socket is woken now, and one that is not still finds the
            // frame on its next pull.
            if (seq != null) wake(userId, to, seq, now)
            call.respond(HttpStatusCode.Accepted, OkResponse(ok = seq != null))
        }

        /** Long-poll style pull: frames addressed to [deviceId] after `since`. */
        get {
            if (!call.requireToken(database)) return@get
            val to = call.parameters["deviceId"].orEmpty()
            if (!Identifiers.atenaId(to)) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse("invalid device id"))
                return@get
            }
            val since = call.request.queryParameters["since"]?.toLongOrNull() ?: 0L
            val limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: 50).coerceIn(1, 200)
            val now = System.currentTimeMillis()
            val rows = database.relayFrames(call.callerUserId(), to, since, now, limit)
            call.respond(relayBatch(rows, now))
        }

        /** Ack: the receiver drops everything up to `through`. */
        delete {
            if (!call.requireToken(database)) return@delete
            val to = call.parameters["deviceId"].orEmpty()
            val through = call.request.queryParameters["through"]?.toLongOrNull() ?: 0L
            database.dropRelayFrames(call.callerUserId(), to, through)
            call.respond(OkResponse(ok = true))
        }
    }

    /**
     * Live inbox. The device holds this socket open and the hub writes the very
     * same batch the pull returns, so the client keeps one decoder and keeps
     * acking with DELETE. Closing the socket never loses a frame: the queue is
     * written before the push.
     *
     * The device is a query parameter because Ktor does not resolve
     * `{deviceId}` inside `webSocket(path)` — the socket gets its own static
     * path instead of living in the pull's parameter tree.
     */
    webSocket("/relayws") {
        val to = call.request.queryParameters["deviceId"].orEmpty()
        // The handshake carries headers, so the token travels the same way it
        // does on every other route — no secret in the query string, hence none
        // in the access log.
        val label = call.bearerToken()?.let { database.tokenIdentity(it) }
        if (label == null || !Identifiers.atenaId(to)) {
            close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "invalid token"))
            return@webSocket
        }
        val key = sockets.key(label.userId, to)
        val slot = Channel<String>(capacity = LIVE_QUEUE_DEPTH)
        sockets.register(key, slot)
        try {
            // A frame may have been queued between the last pull and this
            // handshake, so the backlog goes out before the live ones.
            val since = call.request.queryParameters["since"]?.toLongOrNull() ?: 0L
            val now = System.currentTimeMillis()
            val pending = database.relayFrames(label.userId, to, since, now, 50)
            if (pending.isNotEmpty()) {
                send(Frame.Text(relayJson.encodeToString(RelayFramesResponse.serializer(), relayBatch(pending, now))))
            }
            for (json in slot) send(Frame.Text(json))
        } finally {
            sockets.unregister(key, slot)
        }
    }
}

/** One wire shape for the pull and for the socket. */
private fun relayBatch(rows: List<RelayFrameRow>, now: Long): RelayFramesResponse = RelayFramesResponse(
    frames = rows.map {
        RelayFrameDto(
            seq = it.seq,
            fromDeviceId = it.fromDeviceId,
            toDeviceId = it.toDeviceId,
            kind = it.kind,
            payload = it.payload,
            createdAt = it.createdAt
        )
    },
    serverTime = now
)

private val relayJson = Json {
    encodeDefaults = true
    explicitNulls = true
}

private fun RendezvousRow.toDto(): RendezvousDto = RendezvousDto(
    rendezvousId = rendezvousId,
    fromDeviceId = fromDeviceId,
    toDeviceId = toDeviceId,
    lanHost = lanHost,
    lanPort = lanPort,
    answerHost = answerHost,
    answerPort = answerPort,
    answered = answerHost.isNotBlank() || answerPort > 0,
    expiresAt = expiresAt
)

/** Public address the hub sees; a hint, never a guarantee behind NAT. */
private fun ApplicationCall.observedEndpoint(): String = runCatching {
    "http://${request.origin.remoteHost}"
}.getOrDefault("")

private const val MIN_TTL_SECONDS = 15
private const val MAX_TTL_SECONDS = 600
private const val RENDEZVOUS_MAX_TTL_SECONDS = 120
private const val RELAY_MAX_TTL_SECONDS = 300
internal const val MAX_FRAME_CHARS = 256 * 1024
private const val MAX_QUEUE_DEPTH = 500
/** Batches buffered for one socket before the device is asked to reconnect. */
private const val LIVE_QUEUE_DEPTH = 64
