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
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.origin
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.contentLength
import io.ktor.server.request.path
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import kotlinx.serialization.json.Json
import kotlin.time.Duration.Companion.seconds
import org.slf4j.LoggerFactory
import org.slf4j.event.Level

private val log = LoggerFactory.getLogger("AtenaHub")

fun main() {
    val config = Config.fromEnv()
    val database = Database(config.databaseFile)
    database.init(config.tokenOverride, config.signupDefaultOpen)
    val syncService = SyncService(database)
    val agendaSyncService = AgendaSyncService(database)
    val agendaTimersSyncService = AgendaTimersSyncService(database)
    val storeService = StoreService(database, config.maxRecordBytes)
    val appStreamService = AppStreamService(database, config.maxSnapshotBytes)
    val blobs = BlobStore(config.blobDir, config.maxBlobBytes)
    blobs.purgeStaleTemporaries()

    printBanner(config, database)

    embeddedServer(Netty, port = config.port, host = config.host) {
        hubModule(
            database = database,
            syncService = syncService,
            agendaSyncService = agendaSyncService,
            agendaTimersSyncService = agendaTimersSyncService,
            storeService = storeService,
            appStreamService = appStreamService,
            blobs = blobs,
            config = config
        )
    }.start(wait = true)
}

/**
 * Prints the token once at boot. A container has no other way to show a
 * generated secret, and `docker compose logs` is where the user looks for it.
 */
private fun printBanner(config: Config, database: Database) {
    val token = database.authToken()
    val line = "=".repeat(64)
    log.info(line)
    log.info(" Atena Hub {} listening on {}:{}", BuildInfo.VERSION, config.host, config.port)
    log.info(" data file: {}", config.databaseFile.toAbsolutePath())
    if (config.isUsingLegacyDatabase) {
        log.info(" using the previous Jotter database (nothing to migrate)")
    }
    log.info(" tools: {}", Tools.all.joinToString { "${it.id} ${it.version}" })
    log.info(" store: universal (records + files), no release needed for a new app")
    log.info(
        " app streams: /api/v1/apps (Atena Protocol v1, users: {}, signup: {})",
        database.userCount(), if (database.signupOpen()) Config.SIGNUP_PUBLIC else Config.SIGNUP_CONTROLLED
    )
    log.info("")
    log.info(" hub token (treat it like a password):")
    log.info("   {}", token)
    log.info("")
    log.info(" clients: server URL = http://<this-machine>:{}", config.port)
    config.publicUrl?.let { log.info(" public URL: {}", it) }
    if (config.adminEnabled) {
        log.info(" admin screen: /admin (login \"{}\", password from ADMIN_PASSWORD)", config.adminUser)
    } else {
        log.info(" admin screen: disabled (set ADMIN_USER and ADMIN_PASSWORD to enable it)")
    }
    log.info(line)
}

internal fun Application.hubModule(
    database: Database,
    syncService: SyncService,
    agendaSyncService: AgendaSyncService,
    agendaTimersSyncService: AgendaTimersSyncService,
    storeService: StoreService,
    appStreamService: AppStreamService,
    blobs: BlobStore,
    config: Config
) {
    // One registry for the whole application: the relay POST has to find the
    // socket opened by the GET-side device, and both live in this module.
    val relaySockets = RelaySockets()

    install(ContentNegotiation) {
        json(
            Json {
                ignoreUnknownKeys = true
                encodeDefaults = true
                explicitNulls = true
            }
        )
    }
    install(CallLogging) {
        level = Level.INFO
        filter { call -> call.request.path().startsWith("/api/") }
    }
    // Live relay inbox. A device that holds this socket is woken by the hub
    // instead of polling; the queue stays as the offline buffer. The ping keeps
    // the connection alive through Cloudflare and through idle NAT timeouts.
    install(WebSockets) {
        pingPeriod = 30.seconds
        timeout = 90.seconds
        maxFrameSize = MAX_FRAME_CHARS + 4_096L
    }
    install(StatusPages) {
        // A client sending malformed JSON is a client bug, not a server crash.
        exception<BadRequestException> { call, cause ->
            log.warn("bad request on ${call.request.path()}: ${cause.message}")
            call.respond(
                HttpStatusCode.BadRequest,
                ErrorResponse("invalid request: ${cause.message ?: "malformed body"}")
            )
        }
        exception<Throwable> { call, cause ->
            log.error("request failed: ${call.request.path()}", cause)
            call.respond(
                HttpStatusCode.InternalServerError,
                ErrorResponse(cause.message ?: "internal error")
            )
        }
    }

    routing {
        get("/health") {
            val notes = database.read { connection ->
                connection.query("SELECT COUNT(*) FROM notes") { it.getInt(1) } ?: 0
            }
            call.respond(
                HealthResponse(status = "ok", notes = notes, tools = Tools.all.size)
            )
        }

        // The landing page and the public signup form (Home.kt).
        homeRoutes(config, database)

        // The account area: the same accounts, seen by their owner (Account.kt).
        accountRoutes(config, database, appStreamService)

        // The admin screen is HTML and lives outside /api: it authenticates
        // with ADMIN_USER/ADMIN_PASSWORD, not with a client token.
        adminRoutes(config, database, storeService, appStreamService)

        route("/api/v1") {
            /**
             * Atena Protocol v1: accounts and universal app streams. The
             * routes below are additive — `/sync`, `/tools/…` and `/store/…`
             * keep serving the clients that were already deployed.
             */
            authApi(config, database)
            securityApi(database)
            appStreamsApi(config, database, appStreamService, blobs)
            // Remote P2P: presence, rendezvous and the relay fallback.
            presenceApi(config, database, relaySockets)

            get("/ping") {
                if (!call.requireToken(database)) return@get
                call.respond(PingResponse(serverTime = System.currentTimeMillis()))
            }

            /** Discovery: what this hub hosts, so clients can adapt. */
            get("/tools") {
                if (!call.requireToken(database)) return@get
                call.respond(ToolsResponse(tools = Tools.all.map(ToolInfo::toDto)))
            }

            get("/stats") {
                if (!call.requireToken(database)) return@get
                val stats = database.read { connection ->
                    StatsResponse(
                        notes = connection.query("SELECT COUNT(*) FROM notes WHERE is_trashed = 0") { it.getInt(1) } ?: 0,
                        trashed = connection.query("SELECT COUNT(*) FROM notes WHERE is_trashed = 1") { it.getInt(1) } ?: 0,
                        tombstones = connection.query("SELECT COUNT(*) FROM tombstones") { it.getInt(1) } ?: 0,
                        categories = connection.query("SELECT COUNT(*) FROM categories") { it.getInt(1) } ?: 0,
                        cursor = connection.query(
                            "SELECT value FROM meta WHERE key = ?", Database.KEY_SEQ
                        ) { it.getString(1)?.toLongOrNull() ?: 0L } ?: 0L,
                        serverTime = System.currentTimeMillis(),
                        devices = database.devices(connection)
                    )
                }
                call.respond(stats)
            }

            /**
             * Legacy path, kept exactly as it was: the Jotter apps on Android
             * and Linux are already deployed and must keep syncing.
             */
            post("/sync") {
                if (!call.requireToken(database)) return@post
                val bytesIn = call.request.contentLength() ?: 0L
                val request = call.receive<SyncRequest>()
                val remoteIp = call.request.origin.remoteHost
                call.respond(syncService.sync(request, remoteIp, call.caller(), bytesIn))
            }

            // Read API used by other tools (read-only consumers of the notes).
            jotterNotesApi(database)

            /**
             * Agenda: events have their own stream and cursor. The path is
             * namespaced by tool, unlike the legacy `/sync` kept for Jotter.
             */
            post("/tools/agenda/sync") {
                if (!call.requireToken(database)) return@post
                val bytesIn = call.request.contentLength() ?: 0L
                val request = call.receive<AgendaSyncRequest>()
                call.respond(
                    agendaSyncService.sync(
                        request,
                        call.request.origin.remoteHost,
                        call.caller(),
                        bytesIn
                    )
                )
            }

            /**
             * Quick timers are agenda data but travel on their own stream, so
             * the events cursor and the timers cursor never mix.
             */
            post("/tools/agenda/timers/sync") {
                if (!call.requireToken(database)) return@post
                val bytesIn = call.request.contentLength() ?: 0L
                val request = call.receive<AgendaTimerSyncRequest>()
                call.respond(
                    agendaTimersSyncService.sync(
                        request,
                        call.request.origin.remoteHost,
                        call.caller(),
                        bytesIn
                    )
                )
            }

            /**
             * The universal store. It is not a tool: it is what a *new* tool
             * uses instead of asking for a new endpoint here. Records have a
             * cursor per namespace/collection; files are content-addressed.
             */
            storeApi(config, database, storeService, blobs)
        }
    }
}

/** Names and addresses are user input, so they must not break the pages. */
internal fun escapeHtml(value: String): String = value
    .replace("&", "&amp;")
    .replace("<", "&lt;")
    .replace(">", "&gt;")
    .replace("\"", "&quot;")
