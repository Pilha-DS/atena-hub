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

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.Base64

/**
 * Protocol-side stream security rules shared with the SDK and the Sync daemon.
 * The Hub never decrypts: it only rejects profile downgrades and structurally
 * malformed v2 envelopes once a stream is secure.
 */
internal enum class StreamSecurityRuleResult {
    OK,
    DOWNGRADE_REJECTED,
    INVALID_SECURE_ENVELOPE
}

internal object StreamSecurityRules {
    const val LEGACY = "LEGACY"
    const val MIGRATING = "MIGRATING"
    const val SECURE = "SECURE"
    const val ENVELOPE_VERSION = 2
    const val ENVELOPE_FORMAT = "atena-envelope-v2"
    const val SUITE = "X25519-HKDF-SHA256-AES256GCM"

    private val requiredEnvelopeFields = setOf(
        "format", "version", "suite", "contextId", "keyId", "generation",
        "nonce", "header", "ciphertext", "signature"
    )

    fun normalizeProfile(raw: String?): String? = when (raw?.trim()?.uppercase().orEmpty()) {
        "", "LEGACY" -> LEGACY
        "MIGRATING" -> MIGRATING
        "SECURE" -> SECURE
        else -> null
    }

    fun isV2(data: JsonElement?): Boolean {
        val obj = data as? JsonObject ?: return false
        if (!requiredEnvelopeFields.all { it in obj }) return false
        fun str(key: String): String? =
            (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

        fun num(key: String): Long? =
            (obj[key] as? JsonPrimitive)?.content?.toLongOrNull()

        if (str("format") != ENVELOPE_FORMAT) return false
        if ((num("version") ?: 0L) < ENVELOPE_VERSION) return false
        if (str("suite") != SUITE) return false
        if (str("contextId").isNullOrBlank() || str("keyId").isNullOrBlank()) return false
        if ((num("generation") ?: 0L) < 1L) return false
        val nonce = str("nonce") ?: return false
        val cipher = str("ciphertext") ?: return false
        val signature = str("signature") ?: return false
        val header = obj["header"] as? JsonObject ?: return false
        if (header.isEmpty()) return false
        return runCatching {
            val decoder = Base64.getDecoder()
            decoder.decode(nonce).size == 12 &&
                decoder.decode(cipher).isNotEmpty() &&
                decoder.decode(signature).size == 64
        }.getOrDefault(false)
    }

    fun check(
        existingProfileRaw: String?,
        existingVersion: Int,
        incomingProfileRaw: String?,
        incomingVersion: Int,
        data: JsonElement?
    ): StreamSecurityRuleResult {
        val incomingProfile = normalizeProfile(incomingProfileRaw)
            ?: return StreamSecurityRuleResult.DOWNGRADE_REJECTED
        val existingProfile = normalizeProfile(existingProfileRaw) ?: LEGACY
        val version = incomingVersion.coerceAtLeast(0)

        if (existingProfile == SECURE) {
            if (incomingProfile != SECURE) return StreamSecurityRuleResult.DOWNGRADE_REJECTED
            if (version < ENVELOPE_VERSION) return StreamSecurityRuleResult.DOWNGRADE_REJECTED
            if (!isV2(data)) return StreamSecurityRuleResult.DOWNGRADE_REJECTED
        } else if (incomingProfile == SECURE) {
            if (version < ENVELOPE_VERSION || !isV2(data)) {
                return StreamSecurityRuleResult.INVALID_SECURE_ENVELOPE
            }
        }
        if (incomingProfile == LEGACY && existingProfile == MIGRATING && version > 0) {
            return StreamSecurityRuleResult.DOWNGRADE_REJECTED
        }
        return StreamSecurityRuleResult.OK
    }
}
