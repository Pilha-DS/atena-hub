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

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Password hashing, token hashing and the identifier rules. */
class ProtocolTest {

    @Test
    fun `pbkdf2 hash verifies the right password and rejects the wrong one`() {
        val hash = PasswordHash.hash("uma-senha-boa")
        assertTrue(hash.startsWith("pbkdf2_sha256\$"))
        assertNotEquals("uma-senha-boa", hash)
        assertTrue(PasswordHash.verify("uma-senha-boa", hash))
        assertFalse(PasswordHash.verify("uma-senha-ruim", hash))
        assertFalse(PasswordHash.verify("uma-senha-boa", "lixo"))
    }

    @Test
    fun `two hashes of the same password use different salts`() {
        assertNotEquals(PasswordHash.hash("mesma-senha-123"), PasswordHash.hash("mesma-senha-123"))
    }

    @Test
    fun `token hashing never stores the secret`() {
        val token = newToken()
        val hash = sha256Hex(token)
        assertEquals(64, hash.length)
        assertNotEquals(token, hash)
        assertEquals(hash, sha256Hex(token))
    }

    @Test
    fun `identifiers follow the protocol rules`() {
        assertTrue(Identifiers.appId("com.fossify.calendar"))
        assertTrue(Identifiers.appId("org.exemplo.app_2"))
        assertFalse(Identifiers.appId("Com.Fossify"))
        assertFalse(Identifiers.appId("sem-ponto"))
        assertFalse(Identifiers.appId(""))
        assertFalse(Identifiers.appId("a..b"))

        assertTrue(Identifiers.atenaId("atena_7f3a9c"))
        assertTrue(Identifiers.atenaId("A"))
        assertFalse(Identifiers.atenaId("-comeca-com-hifen"))
        assertFalse(Identifiers.atenaId("com espaço"))

        assertTrue(Identifiers.contract("com.fossify.calendar/events@1"))
        assertFalse(Identifiers.contract(""))

        assertTrue(Identifiers.blobName("ferias.jpg"))
        assertFalse(Identifiers.blobName("../etc/passwd"))
        assertFalse(Identifiers.blobName(""))
    }
}
