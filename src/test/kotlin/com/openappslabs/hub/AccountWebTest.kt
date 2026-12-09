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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The account area: the same accounts the apps use, seen by their owner.
 *
 * What matters: the pages are private, a session is required to post, and one
 * account cannot revoke another account's token.
 */
class AccountWebTest {

    private class Hub(val database: Database)

    private fun ApplicationTestBuilder.installHub(): Hub {
        val dir = Files.createTempDirectory("atena-hub-conta")
        val config = Config(
            port = 0,
            host = "127.0.0.1",
            dataDir = dir,
            tokenOverride = "master-token",
            publicUrl = null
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
        return Hub(database)
    }

    private fun cookiesOf(response: HttpResponse): String =
        response.headers.getAll(HttpHeaders.SetCookie).orEmpty()
            .joinToString("; ") { it.substringBefore(";") }

    private suspend fun login(
        builder: ApplicationTestBuilder,
        username: String,
        password: String
    ): String {
        val response = builder.createClient { followRedirects = false }.post("/entrar") {
            contentType(ContentType.Application.FormUrlEncoded)
            setBody("username=$username&password=$password")
        }
        assertEquals(HttpStatusCode.Found, response.status)
        assertEquals("/conta", response.headers[HttpHeaders.Location])
        val cookie = cookiesOf(response)
        assertTrue(cookie.contains("atena_conta=v1."), "session cookie was not set: $cookie")
        return cookie
    }

    @Test
    fun `the account pages are private`() = testApplication {
        installHub()
        val direct = createClient { followRedirects = false }
        for (page in listOf("/conta", "/conta/aparelhos", "/conta/tokens", "/conta/apps")) {
            val response = direct.get(page)
            assertEquals(HttpStatusCode.Found, response.status, "$page answered without a session")
            assertTrue(
                response.headers[HttpHeaders.Location].orEmpty().startsWith("/entrar"),
                "$page did not send the visitor to the form"
            )
        }
    }

    @Test
    fun `login opens a strict cookie and the pages render`() = testApplication {
        val hub = installHub()
        hub.database.createUser("ana", "senha-boa-123")

        val loginPage = client.get("/entrar")
        assertEquals(HttpStatusCode.OK, loginPage.status)
        assertTrue(loginPage.bodyAsText().contains("Sua conta neste servidor"))

        val cookie = login(this, "ana", "senha-boa-123")
        val token = createClient { followRedirects = false }.post("/entrar") {
            contentType(ContentType.Application.FormUrlEncoded)
            setBody("username=ana&password=senha-boa-123")
        }
        val attributes = token.headers.getAll(HttpHeaders.SetCookie).orEmpty().joinToString(" | ")
        assertTrue(attributes.contains("HttpOnly"), attributes)
        assertTrue(attributes.contains("SameSite=Strict"), attributes)

        for (page in listOf("/conta", "/conta/aparelhos", "/conta/tokens", "/conta/apps")) {
            val response = client.get(page) { header(HttpHeaders.Cookie, cookie) }
            assertEquals(HttpStatusCode.OK, response.status, "$page failed")
        }
        assertTrue(
            client.get("/conta") { header(HttpHeaders.Cookie, cookie) }
                .bodyAsText().contains("Resumo")
        )
    }

    @Test
    fun `a wrong password does not open a session`() = testApplication {
        val hub = installHub()
        hub.database.createUser("ana", "senha-boa-123")
        val response = createClient { followRedirects = false }.post("/entrar") {
            contentType(ContentType.Application.FormUrlEncoded)
            setBody("username=ana&password=errada")
        }
        assertEquals(HttpStatusCode.Unauthorized, response.status)
        assertTrue(cookiesOf(response).isBlank(), "a failed login must not set a cookie")
    }

    @Test
    fun `one account cannot revoke another account's token`() = testApplication {
        val hub = installHub()
        hub.database.createUser("ana", "senha-boa-123")
        val bruno = hub.database.createUser("bruno", "senha-boa-123")!!
        val token = hub.database.createUserToken(bruno.id, "celular")!!

        val ana = login(this, "ana", "senha-boa-123")
        val response = createClient { followRedirects = false }.post("/conta/tokens/${token.id}/revogar") {
            header(HttpHeaders.Cookie, ana)
        }
        assertEquals(HttpStatusCode.Found, response.status)
        assertTrue(
            response.headers[HttpHeaders.Location].orEmpty().contains("erro-token-alheio"),
            "the redirect did not report the refusal"
        )
        assertFalse(
            hub.database.read { connection -> hub.database.userTokensFor(connection, bruno.id) }
                .single().revoked,
            "another account's token was revoked"
        )
    }

    @Test
    fun `creating a token shows the secret once`() = testApplication {
        val hub = installHub()
        val user = hub.database.createUser("ana", "senha-boa-123")!!
        val ana = login(this, "ana", "senha-boa-123")

        val response = client.post("/conta/tokens") {
            header(HttpHeaders.Cookie, ana)
            contentType(ContentType.Application.FormUrlEncoded)
            setBody("label=celular")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        val html = response.bodyAsText()
        assertTrue(html.contains("Token criado"), "the page did not render the created token")
        assertTrue(html.contains("Cole no app"))
        val stored = hub.database.read { connection ->
            hub.database.userTokensFor(connection, user.id)
        }
        assertEquals(1, stored.size)
        assertEquals("celular", stored.single().label)
    }

    @Test
    fun `posting from another site is refused`() = testApplication {
        val hub = installHub()
        hub.database.createUser("ana", "senha-boa-123")
        val ana = login(this, "ana", "senha-boa-123")
        val response = client.post("/conta/tokens") {
            header(HttpHeaders.Cookie, ana)
            header("Sec-Fetch-Site", "cross-site")
            contentType(ContentType.Application.FormUrlEncoded)
            setBody("label=celular")
        }
        assertEquals(HttpStatusCode.Forbidden, response.status)
    }
}
