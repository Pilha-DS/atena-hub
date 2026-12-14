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

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.http.content.LocalFileContent
import io.ktor.server.plugins.origin
import io.ktor.server.request.contentLength
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.head
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.utils.io.jvm.javaio.toInputStream
import java.nio.file.Files

/**
 * `/api/v1/apps/…` — the universal streams of Atena Protocol v1.
 *
 * The same routes exist on the Atena Sync daemon, so an app has one client and
 * switches methods by switching the base URL. Nothing here is specific to an
 * app: the identity in the path plus the token are the whole address, and the
 * payload is opaque.
 */
fun Route.appStreamsApi(
    config: Config,
    database: Database,
    service: AppStreamService,
    blobs: BlobStore
) {
    route("/apps") {

        /** Streams of the authenticated account, without their payloads. */
        get {
            if (!call.requireToken(database)) return@get
            call.respond(AppStreamListResponse(streams = service.list(call.callerUserId())))
        }

        get("/{appId}/{atenaId}") {
            val userId = call.requireStreamAccess(database) ?: return@get
            val appId = call.parameters["appId"].orEmpty()
            val atenaId = call.parameters["atenaId"].orEmpty()

            val etag = service.etag(userId, appId, atenaId)
            if (etag == null) {
                call.respond(HttpStatusCode.NotFound, ErrorResponse("stream not found"))
                return@get
            }
            call.response.header(HttpHeaders.ETag, etag)
            call.response.header(HttpHeaders.CacheControl, "no-store")
            // A snapshot can be large; a re-read that changed nothing is a 304.
            if (call.request.headers[HttpHeaders.IfNoneMatch]?.contains(etag.removeSurrounding("\"")) == true) {
                call.respond(HttpStatusCode.NotModified)
                return@get
            }
            call.respond(service.read(userId, appId, atenaId)!!)
        }

        post("/{appId}/{atenaId}") {
            val userId = call.requireStreamAccess(database) ?: return@post
            val appId = call.parameters["appId"].orEmpty()
            val atenaId = call.parameters["atenaId"].orEmpty()

            val declared = call.request.contentLength() ?: 0L
            if (declared > config.maxSnapshotBytes + MAX_ENVELOPE_BYTES) {
                call.respond(HttpStatusCode.PayloadTooLarge, ErrorResponse("snapshot too large"))
                return@post
            }
            val bytesIn = declared
            val body = call.receive<AppStreamPushRequest>()
            if (body.data == null) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse("data is required"))
                return@post
            }
            when (val result = service.push(userId, appId, atenaId, body, call.remoteHost(), call.caller(), bytesIn)) {
                is PushResult.Applied -> call.respond(result.stream)
                is PushResult.Ignored -> call.respond(result.stream)
                is PushResult.Conflict -> call.respond(
                    HttpStatusCode.Conflict,
                    AppStreamConflictResponse(error = result.reason, snapshot = result.stream)
                )
                PushResult.TooLarge ->
                    call.respond(HttpStatusCode.PayloadTooLarge, ErrorResponse("snapshot too large"))
                PushResult.Invalid ->
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("invalid contract"))
                PushResult.InvalidSecureEnvelope ->
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("invalid secure envelope"))
            }
        }

        delete("/{appId}/{atenaId}") {
            val userId = call.requireStreamAccess(database) ?: return@delete
            val appId = call.parameters["appId"].orEmpty()
            val atenaId = call.parameters["atenaId"].orEmpty()
            val version = call.request.queryParameters["updatedAt"]?.toLongOrNull()
            val removed = service.delete(userId, appId, atenaId, version, call.caller(), call.remoteHost())
            if (removed == null) {
                call.respond(HttpStatusCode.NotFound, ErrorResponse("stream not found"))
                return@delete
            }
            call.respond(removed)
        }

        route("/{appId}/{atenaId}/blobs") {

            /** Metadata of every file of the stream (bytes are not listed). */
            get {
                val userId = call.requireStreamAccess(database) ?: return@get
                val appId = call.parameters["appId"].orEmpty()
                val atenaId = call.parameters["atenaId"].orEmpty()
                val includeDeleted = call.request.queryParameters["includeDeleted"] == "1"
                val list = database.read { connection ->
                    val sql = "SELECT app_id, atena_id, name, hash, size, content_type, " +
                        "created_time, updated_time, deleted FROM app_blobs " +
                        "WHERE user_id = ? AND app_id = ? AND atena_id = ? " +
                        (if (includeDeleted) "" else "AND deleted = 0 ") +
                        "ORDER BY name LIMIT 500"
                    connection.queryList(sql, userId, appId, atenaId) { it.readAppBlob() }
                }
                call.respond(AppBlobListResponse(appId = appId, atenaId = atenaId, blobs = list))
            }

            put("/{name}") {
                val userId = call.requireStreamAccess(database) ?: return@put
                val appId = call.parameters["appId"].orEmpty()
                val atenaId = call.parameters["atenaId"].orEmpty()
                val name = call.parameters["name"].orEmpty()
                if (!Identifiers.blobName(name)) {
                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("invalid file name"))
                    return@put
                }
                // A blob hangs off a stream: uploading before the first push is
                // almost always a typo in app_id/atena_id.
                if (!service.exists(userId, appId, atenaId)) {
                    call.respond(HttpStatusCode.NotFound, ErrorResponse("stream not found"))
                    return@put
                }
                val declared = call.request.contentLength() ?: 0L
                if (declared > config.maxBlobBytes) {
                    call.respond(HttpStatusCode.PayloadTooLarge, ErrorResponse("file too large"))
                    return@put
                }
                val stored = call.receiveChannel().toInputStream().use { blobs.store(it) }
                if (stored == null) {
                    call.respond(HttpStatusCode.PayloadTooLarge, ErrorResponse("file too large"))
                    return@put
                }
                val contentType = call.request.headers[HttpHeaders.ContentType]
                    ?.take(128)
                    ?.takeIf { runCatching { ContentType.parse(it) }.isSuccess }
                    ?: "application/octet-stream"
                val now = System.currentTimeMillis()
                val oldHash = database.write { connection ->
                    val previous = connection.query(
                        "SELECT hash FROM app_blobs WHERE user_id = ? AND app_id = ? AND atena_id = ? AND name = ?",
                        userId, appId, atenaId, name
                    ) { it.getString(1) }
                    val created = connection.query(
                        "SELECT created_time FROM app_blobs " +
                            "WHERE user_id = ? AND app_id = ? AND atena_id = ? AND name = ?",
                        userId, appId, atenaId, name
                    ) { it.getLong(1) } ?: now
                    connection.execute(
                        "INSERT INTO app_blobs(user_id, app_id, atena_id, name, hash, size, content_type, " +
                            "created_time, updated_time, deleted, deleted_at) VALUES(?,?,?,?,?,?,?,?,?,0,0) " +
                            "ON CONFLICT(user_id, app_id, atena_id, name) DO UPDATE SET " +
                            "hash = excluded.hash, size = excluded.size, content_type = excluded.content_type, " +
                            "updated_time = excluded.updated_time, deleted = 0, deleted_at = 0",
                        userId, appId, atenaId, name, stored.hash, stored.size, contentType, created, now
                    )
                    previous
                }
                if (oldHash != null && oldHash != stored.hash) blobs.removeIfUnreferenced(database, oldHash)
                call.respond(
                    AppBlobDto(
                        appId = appId,
                        atenaId = atenaId,
                        name = name,
                        hash = stored.hash,
                        size = stored.size,
                        contentType = contentType,
                        createdTime = now,
                        updatedTime = now
                    )
                )
            }

            /** The bytes, streamed from disk; the ETag is the content hash. */
            get("/{name}") {
                val userId = call.requireStreamAccess(database) ?: return@get
                val appId = call.parameters["appId"].orEmpty()
                val atenaId = call.parameters["atenaId"].orEmpty()
                val name = call.parameters["name"].orEmpty()
                val blob = findAppBlob(database, userId, appId, atenaId, name)
                if (blob == null) {
                    call.respond(HttpStatusCode.NotFound, ErrorResponse("file not found"))
                    return@get
                }
                val path = blobs.file(blob.hash)
                if (!Files.isRegularFile(path)) {
                    call.respond(HttpStatusCode.NotFound, ErrorResponse("file content missing"))
                    return@get
                }
                call.response.header(HttpHeaders.ETag, "\"${blob.hash}\"")
                call.response.header(HttpHeaders.CacheControl, "no-store")
                if (call.request.headers[HttpHeaders.IfNoneMatch]?.contains(blob.hash) == true) {
                    call.respond(HttpStatusCode.NotModified)
                    return@get
                }
                call.respond(
                    LocalFileContent(
                        path.toFile(),
                        ContentType.parse(blob.contentType) ?: ContentType.Application.OctetStream
                    )
                )
            }

            head("/{name}") {
                val userId = call.requireStreamAccess(database) ?: return@head
                val appId = call.parameters["appId"].orEmpty()
                val atenaId = call.parameters["atenaId"].orEmpty()
                val name = call.parameters["name"].orEmpty()
                val blob = findAppBlob(database, userId, appId, atenaId, name)
                if (blob == null) {
                    call.respond(HttpStatusCode.NotFound)
                    return@head
                }
                call.response.header(HttpHeaders.ETag, "\"${blob.hash}\"")
                call.response.header(HttpHeaders.ContentLength, blob.size.toString())
                call.response.header(HttpHeaders.ContentType, blob.contentType)
                call.respond(HttpStatusCode.OK)
            }

            delete("/{name}") {
                val userId = call.requireStreamAccess(database) ?: return@delete
                val appId = call.parameters["appId"].orEmpty()
                val atenaId = call.parameters["atenaId"].orEmpty()
                val name = call.parameters["name"].orEmpty()
                val hash = database.write { connection ->
                    val previous = connection.query(
                        "SELECT hash FROM app_blobs WHERE user_id = ? AND app_id = ? AND atena_id = ? " +
                            "AND name = ? AND deleted = 0",
                        userId, appId, atenaId, name
                    ) { it.getString(1) } ?: return@write null
                    val now = System.currentTimeMillis()
                    connection.execute(
                        "UPDATE app_blobs SET deleted = 1, deleted_at = ?, updated_time = ? " +
                            "WHERE user_id = ? AND app_id = ? AND atena_id = ? AND name = ?",
                        now, now, userId, appId, atenaId, name
                    )
                    previous
                }
                if (hash == null) {
                    call.respond(HttpStatusCode.NotFound, ErrorResponse("file not found"))
                    return@delete
                }
                blobs.removeIfUnreferenced(database, hash)
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Access and validation
// ---------------------------------------------------------------------------

/**
 * Token + identity. The account id comes from the token, never from the path,
 * so a stream of another account is simply "not found" — the route does not
 * reveal that it exists.
 */
private suspend fun ApplicationCall.requireStreamAccess(database: Database): Long? {
    if (!requireToken(database)) return null
    val appId = parameters["appId"].orEmpty()
    val atenaId = parameters["atenaId"].orEmpty()
    val problem = when {
        !Identifiers.appId(appId) -> "invalid app_id"
        !Identifiers.atenaId(atenaId) -> "invalid atena_id"
        else -> null
    }
    if (problem != null) {
        respond(HttpStatusCode.BadRequest, ErrorResponse(problem))
        return null
    }
    return callerUserId()
}

private fun ApplicationCall.remoteHost(): String = runCatching {
    request.origin.remoteHost
}.getOrDefault("")

private fun findAppBlob(
    database: Database,
    userId: Long,
    appId: String,
    atenaId: String,
    name: String
): AppBlobDto? = database.read { connection ->
    connection.query(
        "SELECT app_id, atena_id, name, hash, size, content_type, created_time, updated_time, deleted " +
            "FROM app_blobs WHERE user_id = ? AND app_id = ? AND atena_id = ? AND name = ? AND deleted = 0",
        userId, appId, atenaId, name
    ) { it.readAppBlob() }
}

private fun java.sql.ResultSet.readAppBlob(): AppBlobDto = AppBlobDto(
    appId = getString("app_id") ?: "",
    atenaId = getString("atena_id") ?: "",
    name = getString("name") ?: "",
    hash = getString("hash") ?: "",
    size = getLong("size"),
    contentType = getString("content_type") ?: "application/octet-stream",
    createdTime = getLong("created_time"),
    updatedTime = getLong("updated_time"),
    deleted = getInt("deleted") != 0
)

/** Room for `contract`, clocks and JSON punctuation around the snapshot. */
private const val MAX_ENVELOPE_BYTES = 64L * 1024L
