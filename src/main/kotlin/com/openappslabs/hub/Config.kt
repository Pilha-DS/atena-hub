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

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.UUID

/**
 * Server configuration. Everything comes from environment variables so the
 * container needs no config file.
 *
 * The `ATENA_*` names are the current ones; the older `JOTTER_*` names keep
 * working so an existing deployment can upgrade without touching its compose
 * file (or its saved clients).
 *
 *  - `ATENA_PORT` / `JOTTER_PORT`            port to listen on (default 8080)
 *  - `ATENA_HOST` / `JOTTER_HOST`            bind address (default 0.0.0.0)
 *  - `ATENA_DATA_DIR` / `JOTTER_DATA_DIR`    where the SQLite file lives
 *  - `ATENA_TOKEN` / `JOTTER_SERVER_TOKEN`   fixed token; otherwise generated
 *  - `ATENA_PUBLIC_URL` / `JOTTER_PUBLIC_URL` shown on the start page
 *  - `ADMIN_USER` / `ADMIN_PASSWORD`         credentials of the admin screen
 *  - `ATENA_MAX_RECORD_KB`                   cap for one record of the store
 *  - `ATENA_MAX_BLOB_MB`                     cap for one uploaded file
 *  - `ATENA_MAX_SNAPSHOT_KB`                 cap for one universal app snapshot
 *  - `ATENA_SIGNUP`                          `controlled` (default) or `public`
 *  - `ATENA_PASSWORD_MIN`                    minimum account password length
 *
 * The admin screen is the only place with a login. Regular clients keep using a
 * token: no accounts, no sessions, nothing to manage on their side.
 */
data class Config(
    val port: Int,
    val host: String,
    val dataDir: Path,
    val tokenOverride: String?,
    val publicUrl: String?,
    val adminUser: String? = null,
    val adminPassword: String? = null,
    /** One record is a document, not a dump: the store keeps it small. */
    val maxRecordBytes: Long = 512L * 1024L,
    /** Files are streamed to disk, so the cap can be generous. */
    val maxBlobBytes: Long = 256L * 1024L * 1024L,
    /** A universal stream is a state snapshot, not a backup: keep it bounded. */
    val maxSnapshotBytes: Long = 8L * 1024L * 1024L,
    /**
     * Only the *initial* value of the signup gate. On the first boot the hub
     * stores it in the database; after that `/admin/cadastro` decides, so a
     * restart no longer reopens or recloses anything.
     */
    val signup: String = SIGNUP_CONTROLLED,
    val passwordMin: Int = 10
) {
    /** Whether the configured default is an open signup. */
    val signupDefaultOpen: Boolean
        get() = signup == SIGNUP_PUBLIC
    /**
     * The admin screen only exists when both credentials are configured.
     * Without them `/admin` answers 404, so a deployment that never set the
     * variables does not expose a login form with a guessable password.
     */
    val adminEnabled: Boolean
        get() = !adminUser.isNullOrBlank() && !adminPassword.isNullOrBlank()
    /**
     * The hub keeps one SQLite file. A deployment that already has
     * `jotter-server.db` keeps using it, so upgrading the image never looks
     * like an empty server to the apps that are syncing.
     */
    val databaseFile: Path
        get() {
            val current = dataDir.resolve("atena-hub.db")
            if (Files.exists(current)) return current
            val legacy = dataDir.resolve(LEGACY_DATABASE)
            if (Files.exists(legacy)) return legacy
            return current
        }

    val isUsingLegacyDatabase: Boolean
        get() = databaseFile.fileName.toString() == LEGACY_DATABASE

    /** Files uploaded through the universal store live beside the database. */
    val blobDir: Path
        get() = databaseFile.toAbsolutePath().parent.resolve("blobs")

    companion object {
        const val LEGACY_DATABASE = "jotter-server.db"

        const val SIGNUP_CONTROLLED = "controlled"
        const val SIGNUP_PUBLIC = "public"

        fun fromEnv(env: Map<String, String> = System.getenv()): Config {
            fun value(vararg keys: String): String? = keys
                .firstNotNullOfOrNull { env[it]?.trim()?.takeIf(String::isNotEmpty) }

            return Config(
                port = value("ATENA_PORT", "JOTTER_PORT")?.toIntOrNull() ?: 8080,
                host = value("ATENA_HOST", "JOTTER_HOST") ?: "0.0.0.0",
                dataDir = Paths.get(value("ATENA_DATA_DIR", "JOTTER_DATA_DIR") ?: "/data"),
                tokenOverride = value("ATENA_TOKEN", "JOTTER_SERVER_TOKEN"),
                publicUrl = value("ATENA_PUBLIC_URL", "JOTTER_PUBLIC_URL"),
                adminUser = value("ADMIN_USER", "ATENA_ADMIN_USER"),
                adminPassword = value("ADMIN_PASSWORD", "ATENA_ADMIN_PASSWORD"),
                maxRecordBytes = (value("ATENA_MAX_RECORD_KB")?.toLongOrNull() ?: 512L) * 1024L,
                maxBlobBytes = (value("ATENA_MAX_BLOB_MB")?.toLongOrNull() ?: 256L) * 1024L * 1024L,
                maxSnapshotBytes = (value("ATENA_MAX_SNAPSHOT_KB")?.toLongOrNull() ?: 8192L) * 1024L,
                // Anything that is not explicitly public stays controlled: a
                // typo in the variable must not open the server to signups.
                signup = if (value("ATENA_SIGNUP")?.lowercase() == SIGNUP_PUBLIC) {
                    SIGNUP_PUBLIC
                } else {
                    SIGNUP_CONTROLLED
                },
                passwordMin = value("ATENA_PASSWORD_MIN")?.toIntOrNull()?.coerceIn(6, 256) ?: 10
            )
        }
    }
}

/** Build-time identity, shown by `/health`, `/api/v1/ping` and the start page. */
object BuildInfo {
    const val NAME = "atena-hub"
    const val VERSION = "3.0.0"
}

internal fun newToken(): String = UUID.randomUUID().toString().replace("-", "")
