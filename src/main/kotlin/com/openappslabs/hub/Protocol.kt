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

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * The Atena Protocol v1 identifiers (see `PROTOCOL.md`).
 *
 * They are validated here, in one place, so the routes and the store cannot
 * disagree: a stream is only reachable by an identity both accept.
 */
internal object Identifiers {

    /** Reverse-DNS style: `com.fossify.calendar`. */
    private val APP_ID = Regex("[a-z][a-z0-9]*(\\.[a-z0-9][a-z0-9_-]*)+")

    /** Opaque, app-chosen: `atena_adwnd2qoi21n1902e0o2iqdan992e3`. */
    private val ATENA_ID = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")

    /** `app_id/contract@N`, so a reader can tell whose format it is. */
    private val CONTRACT = Regex("[A-Za-z0-9._-]+/[A-Za-z0-9._-]+@[0-9]+")

    fun appId(value: String): Boolean = value.length in 3..128 && value.matches(APP_ID)

    fun atenaId(value: String): Boolean = value.length in 1..128 && value.matches(ATENA_ID)

    fun contract(value: String): Boolean = value.length <= 160 && value.matches(CONTRACT)

    fun blobName(value: String): Boolean =
        value.length in 1..128 && value.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}"))
}

/** Lowercase hex SHA-256; used for token storage and for the ETag digest. */
internal fun sha256Hex(value: String): String = sha256Hex(value.toByteArray(Charsets.UTF_8))

internal fun sha256Hex(value: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(value).joinToString("") { "%02x".format(it) }

/**
 * Password storage: PBKDF2-HMAC-SHA256 with a random salt per user.
 *
 * Pure JDK on purpose — the hub has no crypto dependency and adding one for a
 * single primitive would only enlarge the container. The format is
 * `pbkdf2_sha256$<iterations>$<salt base64>$<hash base64>`, so the cost can be
 * raised later without breaking stored passwords.
 */
internal object PasswordHash {

    const val ITERATIONS = 600_000
    private const val ALGORITHM = "PBKDF2WithHmacSHA256"
    private const val KEY_BITS = 256
    private const val SALT_BYTES = 16
    private const val PREFIX = "pbkdf2_sha256"
    private val random = SecureRandom()

    fun hash(password: String): String {
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        val derived = derive(password, salt, ITERATIONS)
        val encoder = Base64.getEncoder()
        return "$PREFIX\$$ITERATIONS\$${encoder.encodeToString(salt)}\$${encoder.encodeToString(derived)}"
    }

    /** Constant-time check; a malformed stored value simply never matches. */
    fun verify(password: String, stored: String): Boolean {
        val parts = stored.split('$')
        if (parts.size != 4 || parts[0] != PREFIX) return false
        val iterations = parts[1].toIntOrNull() ?: return false
        val decoder = Base64.getDecoder()
        val salt = runCatching { decoder.decode(parts[2]) }.getOrNull() ?: return false
        val expected = runCatching { decoder.decode(parts[3]) }.getOrNull() ?: return false
        val actual = derive(password, salt, iterations)
        return MessageDigest.isEqual(expected, actual)
    }

    private fun derive(password: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, KEY_BITS)
        return SecretKeyFactory.getInstance(ALGORITHM).generateSecret(spec).encoded
    }
}

/**
 * In-memory throttle for login and signup, per IP + username.
 *
 * It is a fixed window over a short period: enough to make a password guess
 * uninteresting, small enough to forget. A restart clears it, which is
 * acceptable — the same restart also clears the attack.
 */
internal class RateLimiter(
    private val maxAttempts: Int = 8,
    private val windowMs: Long = 60_000L
) {
    private val hits = ConcurrentHashMap<String, ArrayDeque<Long>>()

    /** Records one attempt and returns `true` when the caller must be blocked. */
    fun hit(key: String): Boolean {
        val now = System.currentTimeMillis()
        val window = windowMs
        val queue = hits.computeIfAbsent(key) { ArrayDeque() }
        synchronized(queue) {
            while (queue.isNotEmpty() && now - queue.first() > window) queue.removeFirst()
            queue.addLast(now)
            return queue.size > maxAttempts
        }
    }

    /** A successful login forgets the failures of that key. */
    fun reset(key: String) {
        hits.remove(key)
    }
}
