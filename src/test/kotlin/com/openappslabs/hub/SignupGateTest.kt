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

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The signup gate, which is a runtime decision of the operator.
 *
 * The environment only seeds the first boot; after that the stored value wins,
 * every route that can create an account reads it, and a restart does not undo
 * the operator's choice.
 */
class SignupGateTest {

    /** The database plus the file it lives in, so a "restart" can reopen it. */
    private class Hub(val database: Database, val file: java.nio.file.Path)

    private fun ApplicationTestBuilder.installHub(envSignup: String? = null): Hub {
        val dir = Files.createTempDirectory("atena-hub-signup")
        val config = Config(
            port = 0,
            host = "127.0.0.1",
            dataDir = dir,
            tokenOverride = "master-token",
            publicUrl = null,
            adminUser = "admin",
            adminPassword = "senha-do-admin",
            signup = envSignup ?: Config.SIGNUP_CONTROLLED
        )
        val database = Database(config.databaseFile)
        database.init(config.tokenOverride, config.signupDefaultOpen)
        application {
            hubModule(
                database = database,
                syncService = SyncService(database),
                agendaSyncService = AgendaSyncService(database),
                agendaTimersSyncService = AgendaTimersSyncService(database),
                storeService = StoreService(database, config.maxRecordBytes),
                appStreamService = AppStreamService(database, config.maxSnapshotBytes),
                blobs = BlobStore(config.blobDir, config.maxBlobBytes),
                config = config
            )
        }
        return Hub(database, config.databaseFile)
    }

    private val admin = "Basic " + java.util.Base64.getEncoder()
        .encodeToString("admin:senha-do-admin".toByteArray())

    private fun cookiesOf(response: HttpResponse): String =
        response.headers.getAll(HttpHeaders.SetCookie).orEmpty()
            .joinToString("; ") { it.substringBefore(";") }

    @Test
    fun `closed by default and the form refuses`() = testApplication {
        installHub()
        assertEquals(HttpStatusCode.Forbidden, client.get("/signup").status)
        val register = client.post("/api/v1/auth/register") {
            contentType(ContentType.Application.Json)
            setBody("""{"username":"ana","password":"senha-boa-123"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, register.status)
        assertTrue(client.get("/api/v1/auth/mode").bodyAsText().contains("\"controlled\""))
    }

    @Test
    fun `the operator opens and closes it without a restart`() = testApplication {
        installHub()
        val direct = createClient { followRedirects = false }

        val opened = direct.post("/admin/cadastro/abrir") { header(HttpHeaders.Authorization, admin) }
        assertEquals(HttpStatusCode.Found, opened.status)
        assertEquals("/admin/cadastro?aviso=cadastro-aberto", opened.headers[HttpHeaders.Location])

        // The public form and the JSON route agree with the new state.
        assertEquals(HttpStatusCode.OK, client.get("/signup").status)
        assertTrue(client.get("/api/v1/auth/mode").bodyAsText().contains("\"public\""))
        assertTrue(client.get("/").bodyAsText().contains("Criar conta"))

        val register = client.post("/api/v1/auth/register") {
            contentType(ContentType.Application.Json)
            setBody("""{"username":"ana","password":"senha-boa-123"}""")
        }
        assertEquals(HttpStatusCode.OK, register.status)

        val closed = direct.post("/admin/cadastro/fechar") { header(HttpHeaders.Authorization, admin) }
        assertEquals(HttpStatusCode.Found, closed.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/signup").status)
        assertTrue(client.get("/api/v1/auth/mode").bodyAsText().contains("\"controlled\""))
        assertTrue(!client.get("/").bodyAsText().contains("Criar conta"))
    }

    @Test
    fun `the choice survives a restart`() = testApplication {
        val first = installHub()
        first.database.setSignupOpen(true)
        assertEquals(true, first.database.signupOpen())

        // Same file, same environment (which says "controlled"): the stored
        // decision is what counts.
        val reopened = Database(first.file)
        reopened.init("master-token", signupDefault = false)
        assertEquals(true, reopened.signupOpen(), "a restart reopened/closed the gate from the env")
    }

    @Test
    fun `the environment only seeds the first boot`() = testApplication {
        val seeded = installHub(envSignup = Config.SIGNUP_PUBLIC)
        assertEquals(true, seeded.database.signupOpen(), "the first boot must honour ATENA_SIGNUP=public")

        seeded.database.setSignupOpen(false)
        val reopened = Database(seeded.file)
        reopened.init("master-token", signupDefault = true)
        assertEquals(false, reopened.signupOpen(), "the env overrode the stored decision")
    }

    @Test
    fun `posting the switch without a session is refused`() = testApplication {
        val hub = installHub()
        val response = createClient { followRedirects = false }
            .post("/admin/cadastro/abrir") {
                contentType(ContentType.Application.FormUrlEncoded)
                header("Sec-Fetch-Site", "same-origin")
            }
        assertEquals(HttpStatusCode.Unauthorized, response.status)
        assertEquals(false, hub.database.signupOpen())
    }

    @Test
    fun `the operator screen answers with the current state`() = testApplication {
        val hub = installHub()
        hub.database.setSignupOpen(true)
        val html = client.get("/admin/cadastro") { header(HttpHeaders.Authorization, admin) }
            .bodyAsText()
        assertEquals(HttpStatusCode.OK, client.get("/admin/cadastro") {
            header(HttpHeaders.Authorization, admin)
        }.status)
        assertTrue(html.contains("Cadastro público"))
        assertTrue(html.contains("Fechar o cadastro"))
    }
}
