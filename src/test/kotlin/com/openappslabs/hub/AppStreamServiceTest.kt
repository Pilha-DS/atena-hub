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

import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The universal stream rules, exercised without starting Ktor. */
class AppStreamServiceTest {

    private val app = "com.fossify.calendar"
    private val atena = "atena_7f3a9c"
    private val contract = "com.fossify.calendar/events@1"

    private fun hub(): Pair<Database, AppStreamService> {
        val dir = Files.createTempDirectory("atena-hub-streams")
        val database = Database(dir.resolve("hub.db"))
        database.init("master-token")
        return database to AppStreamService(database, 8192L * 1024L)
    }

    private fun snapshot(value: Int) = AppStreamPushRequest(
        contract = contract,
        updatedAt = 1_000L,
        originDeviceId = "android-1",
        data = JsonPrimitive(value)
    )

    @Test
    fun `lww keeps the newest snapshot and bumps the revision`() {
        val (database, service) = hub()
        val owner = database.ownerUserId()

        val first = service.push(owner, app, atena, snapshot(1))
        assertIs<PushResult.Applied>(first)
        assertEquals(1L, first.stream.revision)

        // An older snapshot loses and the answer already carries the winner.
        val stale = service.push(
            owner, app, atena,
            snapshot(2).copy(updatedAt = 500L, originDeviceId = "android-2")
        )
        assertIs<PushResult.Ignored>(stale)
        assertEquals(1L, stale.stream.revision)
        assertEquals(JsonPrimitive(1), stale.stream.data)

        val newer = service.push(
            owner, app, atena,
            snapshot(3).copy(updatedAt = 2_000L, originDeviceId = "android-2")
        )
        assertIs<PushResult.Applied>(newer)
        assertEquals(2L, newer.stream.revision)
        assertEquals(JsonPrimitive(3), newer.stream.data)
    }

    @Test
    fun `equal clocks are broken by the origin device id`() {
        val (database, service) = hub()
        val owner = database.ownerUserId()

        service.push(owner, app, atena, snapshot(1).copy(originDeviceId = "device-a"))

        val higher = service.push(owner, app, atena, snapshot(2).copy(originDeviceId = "device-b"))
        assertIs<PushResult.Applied>(higher)

        val lower = service.push(owner, app, atena, snapshot(3).copy(originDeviceId = "device-a"))
        assertIs<PushResult.Ignored>(lower)
        assertEquals(JsonPrimitive(2), lower.stream.data)
    }

    @Test
    fun `contract and base revision mismatches answer with the winner`() {
        val (database, service) = hub()
        val owner = database.ownerUserId()
        service.push(owner, app, atena, snapshot(1))

        val wrongContract = service.push(
            owner, app, atena,
            snapshot(2).copy(contract = "com.fossify.calendar/events@2", updatedAt = 2_000L)
        )
        assertIs<PushResult.Conflict>(wrongContract)
        assertEquals(1L, wrongContract.stream.revision)

        val staleBase = service.push(
            owner, app, atena,
            snapshot(2).copy(updatedAt = 2_000L, baseRevision = 99L)
        )
        assertIs<PushResult.Conflict>(staleBase)

        // force skips the optimistic lock, like the protocol documents.
        val forced = service.push(
            owner, app, atena,
            snapshot(2).copy(updatedAt = 2_000L, baseRevision = 99L, force = true)
        )
        assertIs<PushResult.Applied>(forced)
    }

    @Test
    fun `tombstone hides the payload and a newer push resurrects it`() {
        val (database, service) = hub()
        val owner = database.ownerUserId()
        service.push(owner, app, atena, snapshot(1))

        val removed = service.delete(owner, app, atena)
        assertNotNull(removed)
        assertTrue(removed.deleted)
        assertNull(removed.data)
        assertEquals(2L, removed.revision)

        val ignored = service.push(owner, app, atena, snapshot(2).copy(updatedAt = 1_500L))
        assertIs<PushResult.Ignored>(ignored)
        assertTrue(ignored.stream.deleted)
        assertNull(ignored.stream.data)

        val resurrected = service.push(
            owner, app, atena,
            snapshot(3).copy(updatedAt = System.currentTimeMillis() + 60_000L)
        )
        assertIs<PushResult.Applied>(resurrected)
        assertFalse(resurrected.stream.deleted)
        assertEquals(JsonPrimitive(3), resurrected.stream.data)
    }

    @Test
    fun `another account never sees or overwrites the stream`() {
        val (database, service) = hub()
        val owner = database.ownerUserId()
        service.push(owner, app, atena, snapshot(1))

        val other = assertNotNull(database.createUser("outra", "senha-boa-123"))
        assertNull(service.read(other.id, app, atena))
        assertFalse(service.exists(other.id, app, atena))
        assertNull(service.etag(other.id, app, atena))
        assertTrue(service.list(other.id).isEmpty())
        assertEquals(1, service.list(owner).size)

        // Same identity pushed by the other account is a different stream row.
        val applied = service.push(other.id, app, atena, snapshot(9).copy(updatedAt = 5_000L))
        assertIs<PushResult.Applied>(applied)
        assertEquals(1L, applied.stream.revision)
        assertEquals(1L, service.read(owner, app, atena)!!.revision)
        assertEquals(JsonPrimitive(1), service.read(owner, app, atena)!!.data)
    }

    @Test
    fun `invalid contracts are rejected before touching the database`() {
        val (database, service) = hub()
        val owner = database.ownerUserId()
        val invalid = service.push(owner, app, atena, snapshot(1).copy(contract = ""))
        assertIs<PushResult.Invalid>(invalid)
        assertNull(service.read(owner, app, atena))
    }
}
