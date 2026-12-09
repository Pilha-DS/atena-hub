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
 * The operator screen, which is the only HTML that is gated.
 *
 * The cases that matter to an operator: the page does not exist without
 * credentials, a browser gets a form instead of the native basic-auth dialog,
 * the form really opens the session, and posting without a session or from
 * another site is refused.
 */
class AdminWebTest {

    private fun ApplicationTestBuilder.installHub(
        adminUser: String? = null,
        adminPassword: String? = null
    ) {
        val dir = Files.createTempDirectory("atena-hub-admin")
        val config = Config(
            port = 0,
            host = "127.0.0.1",
            dataDir = dir,
            tokenOverride = "master-token",
            publicUrl = null,
            adminUser = adminUser,
            adminPassword = adminPassword
        )
        val database = Database(config.databaseFile)
        database.init(config.tokenOverride)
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
    }

    /** Just `name=value`, which is what a client sends back. */
    private fun cookiesOf(response: HttpResponse): String =
        response.headers.getAll(HttpHeaders.SetCookie).orEmpty()
            .joinToString("; ") { it.substringBefore(";") }

    /** The full `Set-Cookie` lines, to assert the security attributes. */
    private fun setCookieHeader(response: HttpResponse): String =
        response.headers.getAll(HttpHeaders.SetCookie).orEmpty().joinToString(" | ")

    @Test
    fun `admin does not exist without credentials`() = testApplication {
        installHub()
        assertEquals(HttpStatusCode.NotFound, client.get("/admin").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/admin/login").status)
    }

    @Test
    fun `a browser gets the login form, never the basic dialog`() = testApplication {
        installHub(adminUser = "admin", adminPassword = "senha-do-admin")
        val response = client.get("/admin")

        assertEquals(HttpStatusCode.Unauthorized, response.status)
        // A `WWW-Authenticate` here would make the browser open its own prompt
        // and the styled form would never appear.
        assertEquals(null, response.headers[HttpHeaders.WWWAuthenticate])
        assertTrue(response.bodyAsText().contains("Painel do administrador"))
    }

    @Test
    fun `the form opens a session and the panel answers with it`() = testApplication {
        installHub(adminUser = "admin", adminPassword = "senha-do-admin")

        val wrong = client.post("/admin/login") {
            contentType(ContentType.Application.FormUrlEncoded)
            setBody("username=admin&password=errada")
        }
        assertEquals(HttpStatusCode.Unauthorized, wrong.status)

        val direct = createClient { followRedirects = false }
        val ok = direct.post("/admin/login") {
            contentType(ContentType.Application.FormUrlEncoded)
            setBody("username=admin&password=senha-do-admin")
        }
        assertEquals(HttpStatusCode.Found, ok.status)
        assertEquals("/admin", ok.headers[HttpHeaders.Location])
        val cookie = cookiesOf(ok)
        assertTrue(cookie.contains("atena_admin=v1."), "session cookie was not set: $cookie")
        val attributes = setCookieHeader(ok)
        assertTrue(attributes.contains("HttpOnly"), attributes)
        assertTrue(attributes.contains("SameSite=Strict"), attributes)
        assertTrue(attributes.contains("Path=/admin"), attributes)

        val panel = client.get("/admin") { header(HttpHeaders.Cookie, cookie) }
        assertEquals(HttpStatusCode.OK, panel.status)
        val html = panel.bodyAsText()
        assertTrue(html.contains("Visão geral"), "panel body missing the overview")
        assertTrue(html.contains("Dispositivos"))
        // One destination per screen: each section is its own route, not a
        // block stacked on the overview.
        for (section in listOf(
            "contas", "dispositivos", "atividade", "streams",
            "armazenamento", "tokens", "tokens-clientes"
        )) {
            val page = client.get("/admin/$section") { header(HttpHeaders.Cookie, cookie) }
            assertEquals(HttpStatusCode.OK, page.status, "/admin/$section did not render")
        }
    }

    @Test
    fun `a forged or expired session is refused`() = testApplication {
        installHub(adminUser = "admin", adminPassword = "senha-do-admin")
        val forged = client.get("/admin") {
            header(HttpHeaders.Cookie, "atena_admin=v1.9999999999999.deadbeef")
        }
        assertEquals(HttpStatusCode.Unauthorized, forged.status)
    }

    @Test
    fun `basic auth keeps working for scripts`() = testApplication {
        installHub(adminUser = "admin", adminPassword = "senha-do-admin")
        val basic = "Basic " + java.util.Base64.getEncoder()
            .encodeToString("admin:senha-do-admin".toByteArray())
        assertEquals(
            HttpStatusCode.OK,
            client.get("/admin") { header(HttpHeaders.Authorization, basic) }.status
        )
    }

    @Test
    fun `posting without a session or from another site is refused`() = testApplication {
        installHub(adminUser = "admin", adminPassword = "senha-do-admin")

        val anonymous = client.post("/admin/contas") {
            contentType(ContentType.Application.FormUrlEncoded)
            header("Sec-Fetch-Site", "same-origin")
            setBody("username=invasor&password=senha-boa-123")
        }
        assertEquals(HttpStatusCode.Unauthorized, anonymous.status)

        val login = createClient { followRedirects = false }.post("/admin/login") {
            contentType(ContentType.Application.FormUrlEncoded)
            setBody("username=admin&password=senha-do-admin")
        }
        val cookie = cookiesOf(login)

        val crossSite = client.post("/admin/contas") {
            contentType(ContentType.Application.FormUrlEncoded)
            header(HttpHeaders.Cookie, cookie)
            header("Sec-Fetch-Site", "cross-site")
            setBody("username=invasor&password=senha-boa-123")
        }
        assertEquals(HttpStatusCode.Forbidden, crossSite.status)
    }

    @Test
    fun `logout clears the session cookie`() = testApplication {
        installHub(adminUser = "admin", adminPassword = "senha-do-admin")
        val response = createClient { followRedirects = false }.get("/admin/logout")
        assertEquals(HttpStatusCode.Found, response.status)
        val attributes = setCookieHeader(response)
        assertTrue(attributes.contains("Max-Age=0"), attributes)
        assertEquals("/admin/login?left=1", response.headers[HttpHeaders.Location])
    }
}
