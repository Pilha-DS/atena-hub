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

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.plugins.origin
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("AtenaHubAuth")

/** One throttle for login and one for signup, shared by every request.
 *  `internal` so the HTML signup form (`Home.kt`) uses the same bucket as the
 *  JSON endpoint: switching pages must not reset the counter. */
private val loginLimiter = RateLimiter(maxAttempts = 8)
internal val signupLimiter = RateLimiter(maxAttempts = 5)

/**
 * Accounts for the universal streams (Atena Protocol v1).
 *
 * A person logs in once per appliance and receives a token; the token is what
 * every `/api/v1/apps/…` request carries. The secret is shown once, only its
 * SHA-256 is stored, and revoking one token never disturbs the others.
 *
 * Signup has two modes, decided by `ATENA_SIGNUP`:
 *
 *  - `controlled` (default): only the admin creates accounts;
 *  - `public`: `/auth/register` is open.
 */
fun Route.authApi(config: Config, database: Database) {

    /** What a client needs to know before it has a token. */
    get("/auth/mode") {
        call.noStore()
        call.respond(
            SignupModeResponse(
                signup = if (database.signupOpen()) Config.SIGNUP_PUBLIC else Config.SIGNUP_CONTROLLED,
                passwordMin = config.passwordMin,
                serverTime = System.currentTimeMillis()
            )
        )
    }

    post("/auth/login") {
        call.noStore()
        val body = call.receive<AuthRequest>()
        val username = body.username.trim()
        val key = "login:${call.remoteHost()}:${username.lowercase()}"
        if (loginLimiter.hit(key)) {
            call.respond(HttpStatusCode.TooManyRequests, ErrorResponse("too many attempts, wait a minute"))
            return@post
        }
        val user = database.authenticate(username, body.password)
        if (user == null) {
            log.info("login failed for \"{}\" from {}", username.take(64), call.remoteHost())
            call.respond(HttpStatusCode.Unauthorized, ErrorResponse("invalid username or password"))
            return@post
        }
        if (user.disabled) {
            call.respond(HttpStatusCode.Forbidden, ErrorResponse("account disabled"))
            return@post
        }
        loginLimiter.reset(key)
        val created = database.createUserToken(user.id, body.label.ifBlank { "login" })
        if (created?.secret == null) {
            call.respond(HttpStatusCode.InternalServerError, ErrorResponse("could not create a token"))
            return@post
        }
        call.respond(
            AuthResponse(
                token = created.secret,
                userId = user.id,
                username = user.username,
                label = created.label,
                serverTime = System.currentTimeMillis()
            )
        )
    }

    post("/auth/register") {
        call.noStore()
        if (!database.signupOpen()) {
            call.respond(
                HttpStatusCode.Forbidden,
                ErrorResponse("signup is controlled: ask the administrator for an account")
            )
            return@post
        }
        val key = "signup:${call.remoteHost()}"
        if (signupLimiter.hit(key)) {
            call.respond(HttpStatusCode.TooManyRequests, ErrorResponse("too many attempts, wait a minute"))
            return@post
        }
        val body = call.receive<AuthRequest>()
        val username = body.username.trim()
        val problem = validateCredentials(username, body.password, config)
        if (problem != null) {
            call.respond(HttpStatusCode.BadRequest, ErrorResponse(problem))
            return@post
        }
        val user = database.createUser(username, body.password)
            ?: run {
                call.respond(HttpStatusCode.Conflict, ErrorResponse("username already taken"))
                return@post
            }
        val created = database.createUserToken(user.id, body.label.ifBlank { "cadastro" })
        if (created?.secret == null) {
            call.respond(HttpStatusCode.InternalServerError, ErrorResponse("could not create a token"))
            return@post
        }
        log.info("new account \"{}\" from {}", user.username, call.remoteHost())
        call.respond(
            AuthResponse(
                token = created.secret,
                userId = user.id,
                username = user.username,
                label = created.label,
                serverTime = System.currentTimeMillis()
            )
        )
    }

    post("/auth/logout") {
        call.noStore()
        val provided = call.bearerToken()
        if (!call.requireToken(database)) return@post
        val revoked = provided != null && database.revokeUserTokenByHash(sha256Hex(provided))
        call.respond(OkResponse(ok = revoked))
    }

    get("/me") {
        if (!call.requireToken(database)) return@get
        val user = database.userById(call.callerUserId())
        if (user == null) {
            call.respond(HttpStatusCode.Unauthorized, ErrorResponse("account not found"))
            return@get
        }
        call.respond(
            MeResponse(
                userId = user.id,
                username = user.username,
                role = user.role,
                streams = database.streamCount(user.id),
                tokens = database.tokenCount(user.id),
                signup = if (database.signupOpen()) Config.SIGNUP_PUBLIC else Config.SIGNUP_CONTROLLED,
                serverTime = System.currentTimeMillis()
            )
        )
    }
}

/** Username rules and password length, shared by signup and the admin screen. */
internal fun validateCredentials(username: String, password: String, config: Config): String? {
    if (!USERNAME_PATTERN.matches(username)) {
        return "username must be 2-32 characters: letters, digits, dot, dash or underscore"
    }
    if (password.length < config.passwordMin) {
        return "password must have at least ${config.passwordMin} characters"
    }
    return null
}

private fun ApplicationCall.noStore() {
    response.header(HttpHeaders.CacheControl, "no-store")
}

private fun ApplicationCall.remoteHost(): String = runCatching {
    request.origin.remoteHost
}.getOrDefault("")

private val USERNAME_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9._-]{1,31}")
