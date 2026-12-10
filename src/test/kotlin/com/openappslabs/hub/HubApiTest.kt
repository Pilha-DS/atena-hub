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

import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Auth and blob isolation over the real routes, without opening a port. */
class HubApiTest {

    private class Fixture(val database: Database, val service: AppStreamService)

    private fun ApplicationTestBuilder.installHub(
        signup: String = Config.SIGNUP_CONTROLLED,
        passwordMin: Int = 6
    ): Fixture {
        val dir = Files.createTempDirectory("atena-hub-api")
        val config = Config(
            port = 0,
            host = "127.0.0.1",
            dataDir = dir,
            tokenOverride = "master-token",
            publicUrl = null,
            signup = signup,
            passwordMin = passwordMin
        )
        val database = Database(config.databaseFile)
        database.init(config.tokenOverride, config.signupDefaultOpen)
        val service = AppStreamService(database, config.maxSnapshotBytes)
        val blobs = BlobStore(config.blobDir, config.maxBlobBytes)
        application {
            hubModule(
                database = database,
                syncService = SyncService(database),
                agendaSyncService = AgendaSyncService(database),
                agendaTimersSyncService = AgendaTimersSyncService(database),
                storeService = StoreService(database, config.maxRecordBytes),
                appStreamService = service,
                blobs = blobs,
                config = config
            )
        }
        return Fixture(database, service)
    }

    private fun auth(token: String) = "Bearer $token"

    @Test
    fun `controlled signup is closed and login rejects the wrong password`() = testApplication {
        val fixture = installHub()
        assertNotNull(fixture.database.createUser("ana", "senha-boa-123"))

        val closed = client.post("/api/v1/auth/register") {
            contentType(ContentType.Application.Json)
            setBody("""{"username":"novo","password":"senha-boa-123","label":"teste"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, closed.status)

        val wrong = client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"username":"ana","password":"senha-errada","label":"teste"}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, wrong.status)

        val ok = client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"username":"ana","password":"senha-boa-123","label":"celular"}""")
        }
        assertEquals(HttpStatusCode.OK, ok.status)
        val token = Json.parseToJsonElement(ok.bodyAsText()).jsonObject["token"]!!.jsonPrimitive.content
        assertEquals(64, token.length)

        val me = client.get("/api/v1/me") { header(HttpHeaders.Authorization, auth(token)) }
        assertEquals(HttpStatusCode.OK, me.status)
        assertEquals("ana", Json.parseToJsonElement(me.bodyAsText()).jsonObject["username"]!!.jsonPrimitive.content)
    }

    @Test
    fun `public signup creates an account and returns a working token`() = testApplication {
        installHub(signup = Config.SIGNUP_PUBLIC)

        val created = client.post("/api/v1/auth/register") {
            contentType(ContentType.Application.Json)
            setBody("""{"username":"beto","password":"segredo-bom","label":"celular"}""")
        }
        assertEquals(HttpStatusCode.OK, created.status)
        val body = Json.parseToJsonElement(created.bodyAsText()).jsonObject
        val token = body["token"]!!.jsonPrimitive.content

        val me = client.get("/api/v1/me") { header(HttpHeaders.Authorization, auth(token)) }
        assertEquals(HttpStatusCode.OK, me.status)
        assertEquals("beto", Json.parseToJsonElement(me.bodyAsText()).jsonObject["username"]!!.jsonPrimitive.content)

        val duplicate = client.post("/api/v1/auth/register") {
            contentType(ContentType.Application.Json)
            setBody("""{"username":"beto","password":"segredo-bom","label":"outro"}""")
        }
        assertEquals(HttpStatusCode.Conflict, duplicate.status)
    }

    @Test
    fun `a blob is scoped to the account that owns the stream`() = testApplication {
        val fixture = installHub()
        val ana = assertNotNull(fixture.database.createUser("ana", "senha-boa-123")).id
        val beto = assertNotNull(fixture.database.createUser("beto", "senha-boa-123")).id
        val anaToken = assertNotNull(assertNotNull(fixture.database.createUserToken(ana, "ana")).secret)
        val betoToken = assertNotNull(assertNotNull(fixture.database.createUserToken(beto, "beto")).secret)
        assertNotNull(anaToken)
        assertNotNull(betoToken)

        val app = "com.fossify.calendar"
        val atena = "atena_7f3a9c"
        val pushed = client.post("/api/v1/apps/$app/$atena") {
            header(HttpHeaders.Authorization, auth(anaToken))
            contentType(ContentType.Application.Json)
            setBody("""{"contract":"$app/events@1","updatedAt":1000,"originDeviceId":"a","data":{"v":1}}""")
        }
        assertEquals(HttpStatusCode.OK, pushed.status)

        val uploaded = client.put("/api/v1/apps/$app/$atena/blobs/foto.txt") {
            header(HttpHeaders.Authorization, auth(anaToken))
            contentType(ContentType.Text.Plain)
            setBody("conteudo-do-blob")
        }
        assertEquals(HttpStatusCode.OK, uploaded.status)

        val ownRead = client.get("/api/v1/apps/$app/$atena/blobs/foto.txt") {
            header(HttpHeaders.Authorization, auth(anaToken))
        }
        assertEquals(HttpStatusCode.OK, ownRead.status)
        assertEquals("conteudo-do-blob", ownRead.bodyAsText())

        // Another account cannot even tell the stream (or the blob) exists.
        val foreignRead = client.get("/api/v1/apps/$app/$atena/blobs/foto.txt") {
            header(HttpHeaders.Authorization, auth(betoToken))
        }
        assertEquals(HttpStatusCode.NotFound, foreignRead.status)

        val foreignStream = client.get("/api/v1/apps/$app/$atena") {
            header(HttpHeaders.Authorization, auth(betoToken))
        }
        assertEquals(HttpStatusCode.NotFound, foreignStream.status)

        val removed = client.delete("/api/v1/apps/$app/$atena/blobs/foto.txt") {
            header(HttpHeaders.Authorization, auth(anaToken))
        }
        assertEquals(HttpStatusCode.NoContent, removed.status)

        val gone = client.get("/api/v1/apps/$app/$atena/blobs/foto.txt") {
            header(HttpHeaders.Authorization, auth(anaToken))
        }
        assertEquals(HttpStatusCode.NotFound, gone.status)
        assertNull(fixture.service.read(beto, app, atena))
    }

    @Test
    fun `presence is scoped to the account of the token`() = testApplication {
        val fixture = installHub()
        val ana = assertNotNull(fixture.database.createUser("ana", "senha-boa-123")).id
        val beto = assertNotNull(fixture.database.createUser("beto", "senha-boa-123")).id
        val anaToken = assertNotNull(assertNotNull(fixture.database.createUserToken(ana, "ana")).secret)
        val betoToken = assertNotNull(assertNotNull(fixture.database.createUserToken(beto, "beto")).secret)

        val published = client.put("/api/v1/presence") {
            header(HttpHeaders.Authorization, auth(anaToken))
            contentType(ContentType.Application.Json)
            setBody(
                """{"deviceId":"atena_ana","deviceName":"Desktop","lanHost":"192.168.1.20","lanPort":8787,"apRole":"host","capabilities":["app_streams"],"ttlSeconds":60}"""
            )
        }
        assertEquals(HttpStatusCode.OK, published.status)

        val own = client.get("/api/v1/presence") { header(HttpHeaders.Authorization, auth(anaToken)) }
        assertEquals(HttpStatusCode.OK, own.status)
        val ownDevices = Json.parseToJsonElement(own.bodyAsText()).jsonObject["devices"]!!.jsonArray
        assertEquals(1, ownDevices.size)
        assertEquals("atena_ana", ownDevices[0].jsonObject["deviceId"]!!.jsonPrimitive.content)

        val foreign = client.get("/api/v1/presence") { header(HttpHeaders.Authorization, auth(betoToken)) }
        assertEquals(HttpStatusCode.OK, foreign.status)
        val foreignDevices = Json.parseToJsonElement(foreign.bodyAsText()).jsonObject["devices"]!!.jsonArray
        assertEquals(0, foreignDevices.size)
    }

    @Test
    fun `rendezvous is answered only by the destination and expires`() = testApplication {
        val fixture = installHub()
        val ana = assertNotNull(fixture.database.createUser("ana", "senha-boa-123")).id
        val anaToken = assertNotNull(assertNotNull(fixture.database.createUserToken(ana, "ana")).secret)

        val offer = client.post("/api/v1/rendezvous") {
            header(HttpHeaders.Authorization, auth(anaToken))
            contentType(ContentType.Application.Json)
            setBody(
                """{"fromDeviceId":"atena_pc","toDeviceId":"atena_phone","lanHost":"10.0.0.5","lanPort":8787,"ttlSeconds":60}"""
            )
        }
        assertEquals(HttpStatusCode.OK, offer.status)
        val id = Json.parseToJsonElement(offer.bodyAsText())
            .jsonObject["rendezvousId"]!!.jsonPrimitive.content

        val wrong = client.post("/api/v1/rendezvous/$id/answer") {
            header(HttpHeaders.Authorization, auth(anaToken))
            contentType(ContentType.Application.Json)
            setBody("""{"deviceId":"atena_pc","lanHost":"10.0.0.9","lanPort":9999}""")
        }
        assertEquals(HttpStatusCode.Forbidden, wrong.status)

        val answer = client.post("/api/v1/rendezvous/$id/answer") {
            header(HttpHeaders.Authorization, auth(anaToken))
            contentType(ContentType.Application.Json)
            setBody("""{"deviceId":"atena_phone","lanHost":"10.0.0.9","lanPort":9999}""")
        }
        assertEquals(HttpStatusCode.OK, answer.status)

        val read = client.get("/api/v1/rendezvous/$id") { header(HttpHeaders.Authorization, auth(anaToken)) }
        assertEquals(HttpStatusCode.OK, read.status)
        val body = Json.parseToJsonElement(read.bodyAsText()).jsonObject
        assertEquals("10.0.0.9", body["answerHost"]!!.jsonPrimitive.content)
        assertEquals(true, body["answered"]!!.jsonPrimitive.content.toBoolean())

        // An expired offer is invisible even with the right token.
        fixture.database.insertRendezvous(
            RendezvousRow(
                rendezvousId = "expired-offer",
                userId = ana,
                fromDeviceId = "atena_pc",
                toDeviceId = "atena_phone",
                lanHost = "10.0.0.5",
                lanPort = 8787,
                answerHost = "",
                answerPort = 0,
                createdAt = System.currentTimeMillis() - 120_000,
                expiresAt = System.currentTimeMillis() - 60_000
            )
        )
        val expired = client.get("/api/v1/rendezvous/expired-offer") {
            header(HttpHeaders.Authorization, auth(anaToken))
        }
        assertEquals(HttpStatusCode.NotFound, expired.status)
    }

    @Test
    fun `relay accepts bounded frames, delivers them and drops on ack`() = testApplication {
        val fixture = installHub()
        val ana = assertNotNull(fixture.database.createUser("ana", "senha-boa-123")).id
        val anaToken = assertNotNull(assertNotNull(fixture.database.createUserToken(ana, "ana")).secret)

        val sent = client.post("/api/v1/relay/atena_phone") {
            header(HttpHeaders.Authorization, auth(anaToken))
            contentType(ContentType.Application.Json)
            setBody("""{"fromDeviceId":"atena_pc","kind":"appreq","payload":"{\"op\":\"list\"}","ttlSeconds":60}""")
        }
        assertEquals(HttpStatusCode.Accepted, sent.status)

        val inbox = client.get("/api/v1/relay/atena_phone") {
            header(HttpHeaders.Authorization, auth(anaToken))
        }
        assertEquals(HttpStatusCode.OK, inbox.status)
        val frames = Json.parseToJsonElement(inbox.bodyAsText()).jsonObject["frames"]!!.jsonArray
        assertEquals(1, frames.size)
        assertEquals("atena_pc", frames[0].jsonObject["fromDeviceId"]!!.jsonPrimitive.content)

        val seq = frames[0].jsonObject["seq"]!!.jsonPrimitive.content
        val acked = client.delete("/api/v1/relay/atena_phone?through=$seq") {
            header(HttpHeaders.Authorization, auth(anaToken))
        }
        assertEquals(HttpStatusCode.OK, acked.status)

        val afterAck = client.get("/api/v1/relay/atena_phone") {
            header(HttpHeaders.Authorization, auth(anaToken))
        }
        assertEquals(0, Json.parseToJsonElement(afterAck.bodyAsText()).jsonObject["frames"]!!.jsonArray.size)

        // Frames above the cap are refused instead of buffered.
        val huge = "x".repeat(256 * 1024 + 1)
        val tooLarge = client.post("/api/v1/relay/atena_phone") {
            header(HttpHeaders.Authorization, auth(anaToken))
            contentType(ContentType.Application.Json)
            setBody("""{"fromDeviceId":"atena_pc","kind":"appreq","payload":"$huge","ttlSeconds":60}""")
        }
        assertEquals(HttpStatusCode.PayloadTooLarge, tooLarge.status)
    }

    @Test
    fun `relay socket replays the backlog and wakes on a new frame`() = testApplication {
        val fixture = installHub()
        val ana = assertNotNull(fixture.database.createUser("ana", "senha-boa-123")).id
        val anaToken = assertNotNull(assertNotNull(fixture.database.createUserToken(ana, "ana")).secret)

        suspend fun push(): HttpStatusCode = client.post("/api/v1/relay/atena_phone") {
            header(HttpHeaders.Authorization, auth(anaToken))
            contentType(ContentType.Application.Json)
            setBody("""{"fromDeviceId":"atena_pc","kind":"appreq","payload":"{\"op\":\"list\"}","ttlSeconds":60}""")
        }.status

        // Queued while no device is listening: the handshake has to hand it
        // over, otherwise the gap between pull and socket would lose a frame.
        assertEquals(HttpStatusCode.Accepted, push())

        val socketClient = createClient { install(WebSockets) }
        withTimeout(10_000) {
            socketClient.webSocket({
                url("/api/v1/relayws?deviceId=atena_phone")
                header(HttpHeaders.Authorization, auth(anaToken))
            }) {
                val backlog = Json.parseToJsonElement((incoming.receive() as Frame.Text).readText())
                    .jsonObject["frames"]!!.jsonArray
                assertEquals(1, backlog.size, "the pending frame should arrive on connect")

                val seq = backlog[0].jsonObject["seq"]!!.jsonPrimitive.content
                val acked = client.delete("/api/v1/relay/atena_phone?through=$seq") {
                    header(HttpHeaders.Authorization, auth(anaToken))
                }
                assertEquals(HttpStatusCode.OK, acked.status)

                // A frame pushed while the socket is open must not wait for a
                // poll: it is written straight to this connection.
                assertEquals(HttpStatusCode.Accepted, push())
                val live = Json.parseToJsonElement((incoming.receive() as Frame.Text).readText())
                    .jsonObject["frames"]!!.jsonArray
                assertEquals(1, live.size, "the pushed frame should arrive without a poll")
                assertEquals("atena_pc", live[0].jsonObject["fromDeviceId"]!!.jsonPrimitive.content)
            }
        }
    }

    @Test
    fun `relay socket refuses an anonymous handshake`() = testApplication {
        installHub()
        val socketClient = createClient { install(WebSockets) }
        withTimeout(10_000) {
            runCatching {
                socketClient.webSocket({ url("/api/v1/relayws?deviceId=atena_phone") }) {
                    // The hub closes right after the upgrade, so nothing may
                    // arrive here — a frame would be a leak to an anonymous
                    // caller.
                    val leaked = runCatching { incoming.receive() }.getOrNull()
                    assertNull(leaked, "an anonymous socket must not receive frames")
                }
            }
        }
    }

}
