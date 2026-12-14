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
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Security Core surface of the Hub: opaque records, authority pinning, 2FA vault. */
class HubSecurityApiTest {

    private data class Fixture(val database: Database, val token: String, val userId: Long)

    private fun ApplicationTestBuilder.installHub(): Fixture {
        val dir = Files.createTempDirectory("atena-hub-security")
        val config = Config(
            port = 0,
            host = "127.0.0.1",
            dataDir = dir,
            tokenOverride = "master-token",
            publicUrl = null,
            signup = Config.SIGNUP_CONTROLLED,
            passwordMin = 6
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
        val user = assertNotNull(database.createUser("ana", "senha-boa-123"))
        val token = assertNotNull(database.createUserToken(user.id, "teste")).secret
        return Fixture(database, assertNotNull(token), user.id)
    }

    private fun auth(token: String) = "Bearer $token"

    private fun b64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)

    private fun secureEnvelopeJson(): String {
        val nonce = b64(ByteArray(12) { (it + 1).toByte() })
        val cipher = b64("opaque-ciphertext".toByteArray())
        val sig = b64(ByteArray(64) { (it + 7).toByte() })
        return """
            {"format":"atena-envelope-v2","version":2,"suite":"X25519-HKDF-SHA256-AES256GCM",
             "contextId":"ctx-1","keyId":"key-1","generation":1,"nonce":"$nonce",
             "header":{"deviceId":"a"},"ciphertext":"$cipher","signature":"$sig"}
        """.trimIndent()
    }

    @Test
    fun `authority pinning is monotonic and records are opaque and idempotent`() = testApplication {
        val f = installHub()

        val authority = """{"accountId":"acc-1","authorityId":"auth-1","authorityEpoch":2,"publicKey":"cHVibGlj"}"""
        val first = client.put("/api/v1/security/authority") {
            header(HttpHeaders.Authorization, auth(f.token))
            contentType(ContentType.Application.Json)
            setBody(authority)
        }
        assertEquals(HttpStatusCode.OK, first.status)

        val rollback = client.put("/api/v1/security/authority") {
            header(HttpHeaders.Authorization, auth(f.token))
            contentType(ContentType.Application.Json)
            setBody("""{"accountId":"acc-1","authorityId":"auth-1","authorityEpoch":1,"publicKey":"cHVibGlj"}""")
        }
        assertEquals(HttpStatusCode.Conflict, rollback.status)

        val conflict = client.put("/api/v1/security/authority") {
            header(HttpHeaders.Authorization, auth(f.token))
            contentType(ContentType.Application.Json)
            setBody("""{"accountId":"acc-1","authorityId":"auth-2","authorityEpoch":2,"publicKey":"b3V0cm8="}""")
        }
        assertEquals(HttpStatusCode.Conflict, conflict.status)

        val recordBody = """{"records":[{"recordId":"rec-1","kind":"certificate","payload":"opaque-signed-payload"}]}"""
        val stored = client.post("/api/v1/security/records") {
            header(HttpHeaders.Authorization, auth(f.token))
            contentType(ContentType.Application.Json)
            setBody(recordBody)
        }
        assertEquals(HttpStatusCode.OK, stored.status)
        val idempotent = client.post("/api/v1/security/records") {
            header(HttpHeaders.Authorization, auth(f.token))
            contentType(ContentType.Application.Json)
            setBody(recordBody)
        }
        assertEquals(HttpStatusCode.OK, idempotent.status)

        val conflictingRecord = client.post("/api/v1/security/records") {
            header(HttpHeaders.Authorization, auth(f.token))
            contentType(ContentType.Application.Json)
            setBody("""{"records":[{"recordId":"rec-1","kind":"certificate","payload":"tampered"}]}""")
        }
        assertEquals(HttpStatusCode.Conflict, conflictingRecord.status)

        val listed = client.get("/api/v1/security/records") {
            header(HttpHeaders.Authorization, auth(f.token))
        }
        assertEquals(HttpStatusCode.OK, listed.status)
        val records = Json.parseToJsonElement(listed.bodyAsText()).jsonObject["records"]!!
        assertTrue(records.toString().contains("opaque-signed-payload"))
    }

    @Test
    fun `secure streams reject downgrade and malformed envelopes`() = testApplication {
        val f = installHub()
        val path = "/api/v1/apps/app.test/atena_1"
        val legacy = client.post(path) {
            header(HttpHeaders.Authorization, auth(f.token))
            contentType(ContentType.Application.Json)
            setBody("""{"contract":"app.test/data@1","updatedAt":1000,"originDeviceId":"a","data":{"v":1}}""")
        }
        assertEquals(HttpStatusCode.OK, legacy.status)

        val invalidSecure = client.post(path) {
            header(HttpHeaders.Authorization, auth(f.token))
            contentType(ContentType.Application.Json)
            setBody("""{"contract":"app.test/data@1","updatedAt":2000,"originDeviceId":"a","securityProfile":"SECURE","securityVersion":2,"data":{"plaintext":true}}""")
        }
        assertEquals(HttpStatusCode.BadRequest, invalidSecure.status)

        val secureBody = """{"contract":"app.test/data@1","updatedAt":3000,"originDeviceId":"a","securityProfile":"SECURE","securityVersion":2,"data":${secureEnvelopeJson()}}"""
        val secure = client.post(path) {
            header(HttpHeaders.Authorization, auth(f.token))
            contentType(ContentType.Application.Json)
            setBody(secureBody)
        }
        assertEquals(HttpStatusCode.OK, secure.status)

        val downgrade = client.post(path) {
            header(HttpHeaders.Authorization, auth(f.token))
            contentType(ContentType.Application.Json)
            setBody("""{"contract":"app.test/data@1","updatedAt":4000,"originDeviceId":"a","data":{"plaintext":"downgrade"}}""")
        }
        assertEquals(HttpStatusCode.Conflict, downgrade.status)

        val malformed = client.post(path) {
            header(HttpHeaders.Authorization, auth(f.token))
            contentType(ContentType.Application.Json)
            setBody("""{"contract":"app.test/data@1","updatedAt":5000,"originDeviceId":"a","securityProfile":"SECURE","securityVersion":2,"data":{"not":"v2"}}""")
        }
        assertEquals(HttpStatusCode.Conflict, malformed.status)
    }

    @Test
    fun `totp gates single-use recovery read of zero-knowledge vault`() = testApplication {
        val f = installHub()

        val setup = client.post("/api/v1/security/recovery/totp/setup") {
            header(HttpHeaders.Authorization, auth(f.token))
        }
        assertEquals(HttpStatusCode.OK, setup.status)
        val secret = Json.parseToJsonElement(setup.bodyAsText()).jsonObject["secret"]!!.jsonPrimitive.content

        val wrongConfirm = client.post("/api/v1/security/recovery/totp/confirm") {
            header(HttpHeaders.Authorization, auth(f.token))
            contentType(ContentType.Application.Json)
            setBody("""{"code":"000000"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, wrongConfirm.status)

        val code = SecurityTotp.codeFor(secret, System.currentTimeMillis())
        val confirm = client.post("/api/v1/security/recovery/totp/confirm") {
            header(HttpHeaders.Authorization, auth(f.token))
            contentType(ContentType.Application.Json)
            setBody("""{"code":"$code"}""")
        }
        assertEquals(HttpStatusCode.OK, confirm.status)
        val backupCodes = Json.parseToJsonElement(confirm.bodyAsText()).jsonObject["backupCodes"]!!
        assertTrue(backupCodes.toString().contains(","))

        val vaultV1 = """
            {"format":"atena-recovery-vault-v1","accountId":"acc-1","vaultId":"vault-1","version":1,
             "authorityEpoch":1,"policyVersion":1,"kdf":{"algorithm":"Argon2id"},
             "nonce":"${b64(ByteArray(12))}","ciphertext":"${b64("sealed-vault".toByteArray())}",
             "payloadSha256":"${"a".repeat(64)}"}
        """.trimIndent()
        val put1 = client.put("/api/v1/security/recovery/vault") {
            header(HttpHeaders.Authorization, auth(f.token))
            contentType(ContentType.Application.Json)
            setBody(vaultV1)
        }
        assertEquals(HttpStatusCode.OK, put1.status)

        val vaultV2 = vaultV1
            .replace("\"version\":1", "\"version\":2")
            .replace("\"authorityEpoch\":1", "\"authorityEpoch\":2")
            .replace("\"ciphertext\":\"${b64("sealed-vault".toByteArray())}\"", "\"ciphertext\":\"${b64("sealed-vault-2".toByteArray())}\"")
        val put2 = client.put("/api/v1/security/recovery/vault") {
            header(HttpHeaders.Authorization, auth(f.token))
            contentType(ContentType.Application.Json)
            setBody(vaultV2)
        }
        assertEquals(HttpStatusCode.OK, put2.status)

        val rollback = client.put("/api/v1/security/recovery/vault") {
            header(HttpHeaders.Authorization, auth(f.token))
            contentType(ContentType.Application.Json)
            setBody(vaultV1)
        }
        assertEquals(HttpStatusCode.Conflict, rollback.status)

        val noAuthRead = client.get("/api/v1/security/recovery/vault") {
            header(HttpHeaders.Authorization, auth(f.token))
        }
        assertEquals(HttpStatusCode.Forbidden, noAuthRead.status)

        val requestCode = SecurityTotp.codeFor(secret, System.currentTimeMillis())
        val recovery = client.post("/api/v1/security/recovery/request") {
            header(HttpHeaders.Authorization, auth(f.token))
            contentType(ContentType.Application.Json)
            setBody("""{"code":"$requestCode"}""")
        }
        assertEquals(HttpStatusCode.OK, recovery.status)
        val requestId = Json.parseToJsonElement(recovery.bodyAsText()).jsonObject["requestId"]!!.jsonPrimitive.content

        val read = client.get("/api/v1/security/recovery/vault") {
            header(HttpHeaders.Authorization, auth(f.token))
            header("X-Atena-Recovery-Request", requestId)
        }
        assertEquals(HttpStatusCode.OK, read.status)
        val readBody = read.bodyAsText()
        assertTrue(readBody.contains("\"version\":2"))
        assertFalse(readBody.contains("sealed-vault"))

        val secondRead = client.get("/api/v1/security/recovery/vault") {
            header(HttpHeaders.Authorization, auth(f.token))
            header("X-Atena-Recovery-Request", requestId)
        }
        assertEquals(HttpStatusCode.Forbidden, secondRead.status)

        val status = client.get("/api/v1/security/recovery/totp/status") {
            header(HttpHeaders.Authorization, auth(f.token))
        }
        assertEquals(HttpStatusCode.OK, status.status)
        assertEquals(true, Json.parseToJsonElement(status.bodyAsText()).jsonObject["enabled"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test
    fun `recovery audit exposes actions without secret material`() = testApplication {
        val f = installHub()
        val setup = client.post("/api/v1/security/recovery/totp/setup") {
            header(HttpHeaders.Authorization, auth(f.token))
        }
        val secret = Json.parseToJsonElement(setup.bodyAsText()).jsonObject["secret"]!!.jsonPrimitive.content
        val code = SecurityTotp.codeFor(secret, System.currentTimeMillis())
        val confirm = client.post("/api/v1/security/recovery/totp/confirm") {
            header(HttpHeaders.Authorization, auth(f.token))
            contentType(ContentType.Application.Json)
            setBody("""{"code":"$code"}""")
        }
        val confirmBody = confirm.bodyAsText()
        val backupCodes = Json.parseToJsonElement(confirmBody).jsonObject["backupCodes"]!!
        val backupList = Json.parseToJsonElement(backupCodes.toString()).let { arr ->
            (arr as kotlinx.serialization.json.JsonArray).map { it.jsonPrimitive.content }
        }
        assertTrue(backupList.isNotEmpty())

        val recovery = client.post("/api/v1/security/recovery/request") {
            header(HttpHeaders.Authorization, auth(f.token))
            contentType(ContentType.Application.Json)
            setBody("""{"code":"${backupList.first()}"}""")
        }
        assertEquals(HttpStatusCode.OK, recovery.status)

        // Reusing a consumed backup code fails.
        val reuse = client.post("/api/v1/security/recovery/request") {
            header(HttpHeaders.Authorization, auth(f.token))
            contentType(ContentType.Application.Json)
            setBody("""{"code":"${backupList.first()}"}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, reuse.status)

        val audit = client.get("/api/v1/security/audit") {
            header(HttpHeaders.Authorization, auth(f.token))
        }
        assertEquals(HttpStatusCode.OK, audit.status)
        val body = audit.bodyAsText()
        assertTrue(body.contains("totp_confirmed"))
        assertTrue(body.contains("recovery_request_created"))
        assertFalse(body.contains(secret))
        assertFalse(body.contains(backupList.first()))
    }
}
