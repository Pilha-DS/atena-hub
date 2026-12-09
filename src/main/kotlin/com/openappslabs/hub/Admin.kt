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

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.plugins.origin
import io.ktor.server.request.header
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import org.slf4j.LoggerFactory
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

private val log = LoggerFactory.getLogger("AtenaHubAdmin")

/** Cookie name of the operator session; distinct from any client token. */
private const val SESSION_COOKIE = "atena_admin"
private const val SESSION_TTL_MS = 12L * 60 * 60 * 1000L

/** Guessing the operator password is the only way in, so it is throttled. */
private val adminLimiter = RateLimiter(maxAttempts = 8)

/**
 * The admin screen: server-rendered HTML, no JavaScript.
 *
 * Regular clients never see it — they keep authenticating with a token. The
 * login exists only for the person running the hub, and the credentials come
 * from `ADMIN_USER` / `ADMIN_PASSWORD`. Without both variables the route
 * answers 404, so the page cannot exist with an empty password.
 *
 * Two ways in, both against the same environment pair:
 *
 *  - the HTML form in `/admin/login`, which sets a signed, HttpOnly cookie
 *    (12 h, SameSite=Strict). This is what a browser uses, so nobody has to
 *    type the password into the browser's native dialog;
 *  - HTTP Basic, kept for `curl`, scripts and bookmarks that already work.
 *
 * What it answers, which is why it exists:
 *
 *  - which devices are syncing, when they did it last, and from where;
 *  - how much each one sent and received, per stream and in total;
 *  - which tokens are valid, and the button that creates and revokes them.
 */
fun Route.adminRoutes(
    config: Config,
    database: Database,
    storeService: StoreService,
    appStreamService: AppStreamService
) {

    get("/admin") {
        if (!config.adminEnabled) {
            call.respond(HttpStatusCode.NotFound, ErrorResponse("not found"))
            return@get
        }
        if (!call.adminAuthenticated(config)) {
            // No `WWW-Authenticate` on purpose: the page owns the login form,
            // so the browser must not open its native credential dialog.
            call.respondHtml(loginPage(config, error = null), HttpStatusCode.Unauthorized)
            return@get
        }
        call.respondHtml(renderDashboard(config, database, storeService, appStreamService))
    }

    get("/admin/login") {
        if (!config.adminEnabled) {
            call.respond(HttpStatusCode.NotFound, ErrorResponse("not found"))
            return@get
        }
        if (call.adminAuthenticated(config)) {
            call.respondRedirect("/admin")
            return@get
        }
        call.respondHtml(
            loginPage(config, error = null, justLeft = call.request.queryParameters["left"] == "1")
        )
    }

    post("/admin/login") {
        if (!config.adminEnabled) {
            call.respond(HttpStatusCode.NotFound, ErrorResponse("not found"))
            return@post
        }
        if (crossSite(call)) return@post
        val form = call.receiveParameters()
        val username = form["username"].orEmpty()
        val password = form["password"].orEmpty()
        val key = "admin-login:${call.remoteHost()}"
        if (adminLimiter.hit(key)) {
            call.respondHtml(
                loginPage(config, "Muitas tentativas. Espere um minuto e tente de novo."),
                HttpStatusCode.TooManyRequests
            )
            return@post
        }
        if (!config.credentialsMatch(username, password)) {
            log.info("admin login failed from {}", call.remoteHost())
            call.respondHtml(
                loginPage(config, "Usuário ou senha inválidos.", typedUser = username),
                HttpStatusCode.Unauthorized
            )
            return@post
        }
        adminLimiter.reset(key)
        val expiresAt = System.currentTimeMillis() + SESSION_TTL_MS
        call.setSessionCookie(config, expiresAt)
        log.info("admin login from {}", call.remoteHost())
        call.respondRedirect("/admin")
    }

    get("/admin/logout") {
        call.logout(config)
    }

    post("/admin/logout") {
        call.logout(config)
    }

    post("/admin/tokens") {
        if (!call.requireAdmin(config)) return@post
        // A form posted by another origin is refused: the browser would send
        // the cached credentials along with it.
        if (crossSite(call)) return@post
        val form = call.receiveParameters()
        val created = database.createToken(form["label"].orEmpty(), form["scope"].orEmpty())
        call.respondHtml(renderCreatedToken(created))
    }

    post("/admin/tokens/{id}/revoke") {
        if (!call.requireAdmin(config)) return@post
        if (crossSite(call)) return@post
        val id = call.parameters["id"]?.toLongOrNull()
        if (id == null) {
            call.respond(HttpStatusCode.BadRequest, ErrorResponse("invalid token id"))
            return@post
        }
        database.revokeToken(id)
        call.respondHtml(
            renderDashboard(config, database, storeService, appStreamService, notice = "Token revogado.")
        )
    }

    // --- accounts of the universal streams ------------------------------

    post("/admin/users") {
        if (!call.requireAdmin(config)) return@post
        if (crossSite(call)) return@post
        val form = call.receiveParameters()
        val username = form["username"].orEmpty().trim()
        val password = form["password"].orEmpty()
        val problem = validateCredentials(username, password, config)
        if (problem != null) {
            call.respondHtml(
                renderDashboard(
                    config, database, storeService, appStreamService,
                    notice = "Não criado: $problem", noticeError = true
                )
            )
            return@post
        }
        val created = database.createUser(username, password)
        call.respondHtml(
            renderDashboard(
                config, database, storeService, appStreamService,
                notice = if (created == null) {
                    "Não criado: usuário \"$username\" já existe ou é inválido."
                } else {
                    "Conta \"$username\" criada."
                },
                noticeError = created == null
            )
        )
    }

    post("/admin/users/{id}/disable") {
        if (!call.requireAdmin(config)) return@post
        if (crossSite(call)) return@post
        val id = call.parameters["id"]?.toLongOrNull() ?: return@post badId(call)
        val target = database.userById(id)
        if (target?.username == Database.OWNER_USERNAME) {
            call.respondHtml(
                renderDashboard(
                    config, database, storeService, appStreamService,
                    notice = "A conta \"owner\" não pode ser desativada.", noticeError = true
                )
            )
            return@post
        }
        database.setUserDisabled(id, disabled = !(target?.disabled ?: false))
        call.respondHtml(
            renderDashboard(
                config, database, storeService, appStreamService,
                notice = if (target?.disabled == true) "Conta reativada." else "Conta desativada."
            )
        )
    }

    post("/admin/users/{id}/password") {
        if (!call.requireAdmin(config)) return@post
        if (crossSite(call)) return@post
        val id = call.parameters["id"]?.toLongOrNull() ?: return@post badId(call)
        val password = call.receiveParameters()["password"].orEmpty()
        if (password.length < config.passwordMin) {
            call.respondHtml(
                renderDashboard(
                    config, database, storeService, appStreamService,
                    notice = "Senha curta: mínimo de ${config.passwordMin} caracteres.",
                    noticeError = true
                )
            )
            return@post
        }
        database.setUserPassword(id, password)
        // A password reset is also a "log out everywhere": old tokens keep
        // working only until the admin revokes them below, which the page shows.
        call.respondHtml(
            renderDashboard(
                config, database, storeService, appStreamService,
                notice = "Senha redefinida."
            )
        )
    }

    post("/admin/user-tokens") {
        if (!call.requireAdmin(config)) return@post
        if (crossSite(call)) return@post
        val form = call.receiveParameters()
        val userId = form["userId"]?.toLongOrNull()
            ?: return@post badId(call)
        val created = database.createUserToken(userId, form["label"].orEmpty())
        if (created == null) {
            call.respondHtml(
                renderDashboard(
                    config, database, storeService, appStreamService,
                    notice = "Conta não encontrada.", noticeError = true
                )
            )
            return@post
        }
        call.respondHtml(renderCreatedUserToken(created))
    }

    post("/admin/user-tokens/{id}/revoke") {
        if (!call.requireAdmin(config)) return@post
        if (crossSite(call)) return@post
        val id = call.parameters["id"]?.toLongOrNull() ?: return@post badId(call)
        database.revokeUserToken(id)
        call.respondHtml(
            renderDashboard(
                config, database, storeService, appStreamService,
                notice = "Token revogado."
            )
        )
    }
}

// ---------------------------------------------------------------------------
// Session
// ---------------------------------------------------------------------------

/**
 * Both entry points, one check. A browser brings the cookie; a script brings
 * `Authorization: Basic`. Anything else is not the operator.
 */
private fun ApplicationCall.adminAuthenticated(config: Config): Boolean {
    if (!config.adminEnabled) return false
    if (sessionValid(config, request.cookies[SESSION_COOKIE])) return true
    val header = request.headers[HttpHeaders.Authorization]
    val credentials = header?.takeIf { it.startsWith("Basic ", ignoreCase = true) }
        ?.let { decodeBasic(it.substring(6).trim()) }
    return credentials != null && config.credentialsMatch(credentials.first, credentials.second)
}

/**
 * Basic auth against the environment. Both fields are compared in constant
 * time with `MessageDigest.isEqual`, so a wrong password cannot be discovered
 * by timing.
 */
private suspend fun ApplicationCall.requireAdmin(config: Config): Boolean {
    if (adminAuthenticated(config)) return true
    if (!config.adminEnabled) {
        respond(HttpStatusCode.NotFound, ErrorResponse("not found"))
        return false
    }
    // Same answer for "no header" and "wrong password": the client learns
    // nothing about which half was wrong. The challenge is still sent so that
    // `curl -u` keeps working; browsers that reached the form never see it.
    response.header(HttpHeaders.WWWAuthenticate, "Basic realm=\"Atena Hub\", charset=\"UTF-8\"")
    respond(HttpStatusCode.Unauthorized, ErrorResponse("admin login required"))
    return false
}

/**
 * Drops the cookie session. When the browser authenticated with Basic instead,
 * answering 401 with a challenge is the only way to make it forget the
 * credentials it cached.
 */
private suspend fun ApplicationCall.logout(config: Config) {
    val usedBasic = request.headers[HttpHeaders.Authorization]
        ?.startsWith("Basic ", ignoreCase = true) == true
    response.header(HttpHeaders.SetCookie, clearSessionCookie(this))
    if (usedBasic) {
        response.header(HttpHeaders.WWWAuthenticate, "Basic realm=\"Atena Hub\", charset=\"UTF-8\"")
        respond(HttpStatusCode.Unauthorized, ErrorResponse("logged out"))
        return
    }
    respondRedirect("/admin/login?left=1")
}

/**
 * The cookie is written by hand instead of through Ktor's `Cookie` type: that
 * one adds its `$x-enc` marker, and these attributes are security-relevant
 * enough to stay readable in the response.
 */
private fun setSessionCookie(call: ApplicationCall, config: Config, expiresAt: Long): String =
    buildString {
        append(SESSION_COOKIE).append('=').append(sessionToken(config, expiresAt))
        append("; Path=/admin")
        append("; Max-Age=").append(SESSION_TTL_MS / 1000L)
        append("; HttpOnly")
        // The panel only posts from its own pages; a strict cookie is what
        // keeps a third-party page from riding the session.
        append("; SameSite=Strict")
        if (call.isHttps()) append("; Secure")
    }

private fun clearSessionCookie(call: ApplicationCall): String = buildString {
    append(SESSION_COOKIE).append('=')
    append("; Path=/admin; Max-Age=0; HttpOnly; SameSite=Strict")
    if (call.isHttps()) append("; Secure")
}

private fun ApplicationCall.setSessionCookie(config: Config, expiresAt: Long) {
    response.header(HttpHeaders.SetCookie, setSessionCookie(this, config, expiresAt))
}

/**
 * The signing key is derived from the configured pair, so changing
 * `ADMIN_USER`/`ADMIN_PASSWORD` invalidates every open session — which is what
 * an operator expects after rotating the password.
 */
private fun sessionKey(config: Config): ByteArray =
    sha256Hex("atena-admin-session\u0000${config.adminUser}\u0000${config.adminPassword}")
        .toByteArray(Charsets.US_ASCII)

private fun sessionToken(config: Config, expiresAt: Long): String {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(sessionKey(config), "HmacSHA256"))
    val signature = mac.doFinal(expiresAt.toString().toByteArray(Charsets.US_ASCII))
    return "v1.$expiresAt.${signature.joinToString("") { "%02x".format(it) }}"
}

private fun sessionValid(config: Config, value: String?): Boolean {
    if (value.isNullOrBlank()) return false
    val parts = value.split('.')
    if (parts.size != 3 || parts[0] != "v1") return false
    val expiresAt = parts[1].toLongOrNull() ?: return false
    if (expiresAt <= System.currentTimeMillis()) return false
    val expected = sessionToken(config, expiresAt)
    return MessageDigest.isEqual(expected.toByteArray(), value.toByteArray())
}

private fun Config.credentialsMatch(username: String, password: String): Boolean =
    MessageDigest.isEqual(adminUser.orEmpty().toByteArray(), username.toByteArray()) &&
        MessageDigest.isEqual(adminPassword.orEmpty().toByteArray(), password.toByteArray())

/** `Secure` only when the request is really https: a LAN hub is plain http. */
private fun ApplicationCall.isHttps(): Boolean {
    val scheme = request.headers["X-Forwarded-Proto"]?.substringBefore(',')?.trim()
        ?: runCatching { request.origin.scheme }.getOrNull().orEmpty()
    return scheme.equals("https", ignoreCase = true)
}

private fun decodeBasic(value: String): Pair<String, String>? = runCatching {
    val decoded = String(Base64.getDecoder().decode(value))
    val separator = decoded.indexOf(':')
    if (separator < 0) null else decoded.substring(0, separator) to decoded.substring(separator + 1)
}.getOrNull()

private suspend fun ApplicationCall.respondHtml(html: String, status: HttpStatusCode = HttpStatusCode.OK) {
    // The page lists tokens and device addresses: never let a proxy keep it.
    response.header(HttpHeaders.CacheControl, "no-store")
    respondText(html, ContentType.Text.Html, status)
}

private fun ApplicationCall.remoteHost(): String = runCatching {
    request.origin.remoteHost
}.getOrDefault("")

// ---------------------------------------------------------------------------
// Login page
// ---------------------------------------------------------------------------

private fun loginPage(
    config: Config,
    error: String?,
    typedUser: String = "",
    justLeft: Boolean = false
): String {
    val errorHtml = error?.let {
        """<p class="form-error" role="alert">${escapeHtml(it)}</p>"""
    }.orEmpty()
    val leftHtml = if (justLeft) {
        """<p class="notice" role="status">Você saiu do painel. Feche o navegador
        se estiver em uma máquina compartilhada.</p>"""
    } else {
        ""
    }

    return """
        <!doctype html>
        <html lang="pt-BR">
        <head>
          <meta charset="utf-8">
          <meta name="viewport" content="width=device-width, initial-scale=1">
          <meta name="color-scheme" content="dark">
          <meta name="robots" content="noindex">
          ${faviconLink()}
          <title>Entrar · Atena Hub Admin</title>
          <style>${atenaStyle()}</style>
        </head>
        <body>
          <header class="topbar">
            <div class="wrap topbar-inner">
              <a class="brand" href="/" aria-label="Atena Hub, início">
                ${brandMark()}
                <span class="brand-text">
                  <strong>Atena Hub</strong>
                  <span>painel do administrador</span>
                </span>
              </a>
              <div class="header-actions">
                <a class="btn btn-text btn-sm" href="/">Início</a>
              </div>
            </div>
          </header>

          <main class="login-wrap">
            <div class="login-card">
              <h1>Entrar no painel</h1>
              <p class="lead">Use o usuário e a senha do operador deste servidor.</p>
              $leftHtml
              $errorHtml
              <form method="post" action="/admin/login" class="form">
                <div class="field">
                  <label for="username">Usuário</label>
                  <input id="username" type="text" name="username" value="${escapeHtml(typedUser)}"
                         autocomplete="username" spellcheck="false" required autofocus>
                </div>
                <div class="field">
                  <label for="password">Senha</label>
                  <input id="password" type="password" name="password"
                         autocomplete="current-password" required>
                </div>
                <button type="submit" class="btn btn-primary btn-block">Entrar</button>
              </form>
              <p class="small muted">
                Não é uma conta do banco: a credencial vem de
                <code>ADMIN_USER</code> e <code>ADMIN_PASSWORD</code> no ambiente do
                servidor (o <code>.env</code> do <code>docker compose</code>).
                Alterar as duas encerra as sessões abertas.
              </p>
            </div>
          </main>

          <footer class="site-footer">
            <div class="wrap footer-inner">
              <span class="muted small">Atena Hub v${escapeHtml(BuildInfo.VERSION)} · GPL-3.0</span>
              <ul class="footer-links">
                <li><a href="/">Início</a></li>
                <li><a href="/health">Status</a></li>
              </ul>
            </div>
          </footer>
        </body>
        </html>
    """.trimIndent()
}

// ---------------------------------------------------------------------------
// Rendering
// ---------------------------------------------------------------------------

private class Dashboard(
    val notes: Int,
    val trashed: Int,
    val events: Int,
    val categories: Int,
    val records: Int,
    val blobs: Int,
    val blobBytes: Long,
    val streams: List<StoreStreamDto>,
    val devices: List<DeviceSummaryDto>,
    val activity: List<ActivityDto>,
    val tokens: List<TokenDto>,
    /** Atena Protocol v1: accounts, their tokens and their app streams. */
    val users: List<UserDto>,
    val userTokens: List<UserTokenDto>,
    val appStreams: List<AppStreamSummaryDto>
)

private fun renderDashboard(
    config: Config,
    database: Database,
    storeService: StoreService,
    appStreamService: AppStreamService,
    notice: String? = null,
    noticeError: Boolean = false
): String {
    val data = runCatching {
        database.read { connection ->
            Dashboard(
                notes = connection.query("SELECT COUNT(*) FROM notes WHERE is_trashed = 0") { it.getInt(1) } ?: 0,
                trashed = connection.query("SELECT COUNT(*) FROM notes WHERE is_trashed = 1") { it.getInt(1) } ?: 0,
                events = connection.query("SELECT COUNT(*) FROM agenda_events") { it.getInt(1) } ?: 0,
                categories = connection.query("SELECT COUNT(*) FROM categories") { it.getInt(1) } ?: 0,
                records = connection.query("SELECT COUNT(*) FROM records") { it.getInt(1) } ?: 0,
                blobs = connection.query("SELECT COUNT(*) FROM blobs WHERE deleted = 0") { it.getInt(1) } ?: 0,
                blobBytes = connection.query(
                    "SELECT COALESCE(SUM(size), 0) FROM blobs WHERE deleted = 0"
                ) { it.getLong(1) } ?: 0L,
                streams = storeService.streams(),
                devices = database.deviceSummaries(connection),
                activity = database.recentActivity(connection),
                tokens = listOf(database.masterTokenDto(connection)) + database.tokens(connection),
                users = database.users(connection),
                userTokens = database.userTokens(connection),
                appStreams = appStreamService.all()
            )
        }
    }.getOrElse { error ->
        return messagePage("Erro ao ler o banco", error.message ?: "erro desconhecido")
    }

    val deviceRows = data.devices.joinToString("") { device ->
        val name = escapeHtml(device.name.ifBlank { "sem nome" })
        val id = escapeHtml(device.id)
        val stream = streamBadge(device.lastStream)
        val created = if (device.rounds == 0) {
            """<span class="muted">nunca sincronizou</span>"""
        } else {
            "${relative(device.lastSync)} <span class=\"muted\">(${formatTime(device.lastSync)})</span>"
        }
        """
        <tr>
          <td><strong>$name</strong><br><span class="mono">$id</span></td>
          <td class="mono">${escapeHtml(device.ip)}</td>
          <td class="nowrap">$created</td>
          <td>$stream</td>
          <td class="num">${device.pushed}</td>
          <td class="num">${device.pulled}</td>
          <td class="num muted nowrap">${formatBytes(device.bytesIn)} ↑ · ${formatBytes(device.bytesOut)} ↓</td>
          <td class="muted">${escapeHtml(device.tokenLabel.ifBlank { "—" })}</td>
          <td class="num muted">${device.rounds}</td>
        </tr>
        """.trimIndent()
    }.ifEmpty {
        """<tr><td colspan="9" class="muted">Nenhum dispositivo sincronizou ainda.</td></tr>"""
    }

    val activityRows = data.activity.joinToString("") { entry ->
        val stream = streamBadge(entry.stream)
        val device = escapeHtml(entry.deviceName.ifBlank { entry.deviceId })
        """
        <tr>
          <td class="nowrap">${formatTime(entry.at)} <span class="muted">(${relative(entry.at)})</span></td>
          <td>$device</td>
          <td>$stream</td>
          <td class="num">${entry.pushed}</td>
          <td class="num">${entry.pulled}</td>
          <td class="num muted">${formatBytes(entry.bytesIn)}</td>
          <td class="num muted">${formatBytes(entry.bytesOut)}</td>
          <td class="mono">${escapeHtml(entry.ip)}</td>
          <td class="muted">${escapeHtml(entry.tokenLabel.ifBlank { "—" })}</td>
        </tr>
        """.trimIndent()
    }.ifEmpty {
        """<tr><td colspan="9" class="muted">Nada sincronizou ainda. Abra um app e mande um sync.</td></tr>"""
    }

    val tokenRows = data.tokens.joinToString("") { token ->
        val state = if (token.revoked) {
            """<span class="tag bad">revogado</span>"""
        } else {
            """<span class="tag ok">ativo</span>"""
        }
        val action = when {
            token.revoked -> ""
            token.id == 0L -> """<span class="muted small">token do boot</span>"""
            else -> """
                <form method="post" action="/admin/tokens/${token.id}/revoke" class="inline">
                  <button type="submit" class="danger">Revogar</button>
                </form>
            """.trimIndent()
        }
        val scope = if (token.scope.isBlank()) {
            """<span class="muted">todos</span>"""
        } else {
            """<span class="mono">${escapeHtml(token.scope)}</span>"""
        }
        """
        <tr>
          <td>${escapeHtml(token.label)}</td>
          <td class="mono">${escapeHtml(token.prefix)}</td>
          <td>$scope</td>
          <td class="muted nowrap">${formatTime(token.createdAt)}</td>
          <td>$state</td>
          <td>$action</td>
        </tr>
        """.trimIndent()
    }

    val streamRows = data.streams.joinToString("") { stream ->
        """
        <tr>
          <td class="mono">${escapeHtml(stream.namespace)}</td>
          <td class="mono">${escapeHtml(stream.collection)}</td>
          <td class="num">${stream.records}</td>
          <td class="num muted">${stream.deleted}</td>
          <td class="num muted">${formatBytes(stream.bytes)}</td>
          <td class="num muted">${stream.cursor}</td>
          <td class="muted nowrap">${relative(stream.lastWrite)}</td>
        </tr>
        """.trimIndent()
    }.ifEmpty {
        """<tr><td colspan="7" class="muted">Nenhum app usou o armazenamento universal ainda.</td></tr>"""
    }

    val noticeHtml = notice?.let {
        """<p class="notice${if (noticeError) " error" else ""}" role="status">${escapeHtml(it)}</p>"""
    } ?: ""

    val userOptions = data.users
        .filterNot { it.disabled }
        .joinToString("") { """<option value="${it.id}">${escapeHtml(it.username)}</option>""" }

    val userRows = data.users.joinToString("") { user ->
        val state = if (user.disabled) {
            """<span class="tag bad">desativada</span>"""
        } else {
            """<span class="tag ok">ativa</span>"""
        }
        val action = if (user.username == Database.OWNER_USERNAME) {
            """<span class="muted small">conta do boot</span>"""
        } else {
            """
            <form method="post" action="/admin/users/${user.id}/disable" class="inline">
              <button type="submit" class="${if (user.disabled) "" else "danger"}">${
                if (user.disabled) "Reativar" else "Desativar"
            }</button>
            </form>
            """.trimIndent()
        }
        val password = """
            <form method="post" action="/admin/users/${user.id}/password" class="create compact">
              <input type="password" name="password" placeholder="nova senha"
                     minlength="${config.passwordMin}" autocomplete="new-password" required>
              <button type="submit">Definir</button>
            </form>
        """.trimIndent()
        """
        <tr>
          <td><strong>${escapeHtml(user.username)}</strong><br><span class="mono">${escapeHtml(user.role)}</span></td>
          <td>$state</td>
          <td class="muted nowrap">${formatTime(user.createdAt)}</td>
          <td class="num">${user.streams}</td>
          <td class="num">${user.tokens}</td>
          <td>$action</td>
          <td>$password</td>
        </tr>
        """.trimIndent()
    }.ifEmpty {
        """<tr><td colspan="7" class="muted">Nenhuma conta.</td></tr>"""
    }

    val userTokenRows = data.userTokens.joinToString("") { token ->
        val state = if (token.revoked) {
            """<span class="tag bad">revogado</span>"""
        } else {
            """<span class="tag ok">ativo</span>"""
        }
        val action = if (token.revoked) "" else """
            <form method="post" action="/admin/user-tokens/${token.id}/revoke" class="inline">
              <button type="submit" class="danger">Revogar</button>
            </form>
        """.trimIndent()
        val lastUsed = if (token.lastUsedAt > 0) relative(token.lastUsedAt) else "—"
        """
        <tr>
          <td>${escapeHtml(token.username)}</td>
          <td>${escapeHtml(token.label)}</td>
          <td class="mono">${escapeHtml(token.prefix)}</td>
          <td class="muted nowrap">${formatTime(token.createdAt)}</td>
          <td class="muted nowrap">$lastUsed</td>
          <td>$state</td>
          <td>$action</td>
        </tr>
        """.trimIndent()
    }.ifEmpty {
        """<tr><td colspan="7" class="muted">Nenhum token de conta criado.</td></tr>"""
    }

    val appStreamRows = data.appStreams.joinToString("") { stream ->
        val state = if (stream.deleted) {
            """<span class="tag bad">removido</span>"""
        } else {
            """<span class="tag ok">ativo</span>"""
        }
        """
        <tr>
          <td class="mono">${escapeHtml(stream.appId)}</td>
          <td class="mono">${escapeHtml(stream.atenaId)}</td>
          <td class="mono muted">${escapeHtml(stream.contract)}</td>
          <td class="num">${stream.revision}</td>
          <td class="num muted">${formatBytes(stream.sizeBytes)}</td>
          <td class="muted nowrap">${relative(stream.updatedAt)}</td>
          <td>$state</td>
        </tr>
        """.trimIndent()
    }.ifEmpty {
        """<tr><td colspan="7" class="muted">Nenhum app usou o protocolo universal ainda.</td></tr>"""
    }

    val activeUserTokens = data.userTokens.count { !it.revoked }
    val activeTokens = data.tokens.count { !it.revoked }
    val activeStreams = data.appStreams.count { !it.deleted }
    val signupChip = if (config.signup == Config.SIGNUP_PUBLIC) {
        """<span class="chip ok">cadastro aberto</span>"""
    } else {
        """<span class="chip">cadastro controlado</span>"""
    }

    return """
        <!doctype html>
        <html lang="pt-BR">
        <head>
          <meta charset="utf-8">
          <meta name="viewport" content="width=device-width, initial-scale=1">
          <meta name="color-scheme" content="dark">
          <meta name="robots" content="noindex">
          ${faviconLink()}
          <title>Atena Hub · Admin</title>
          <style>${atenaStyle()}</style>
        </head>
        <body>
          <a class="skip" href="#conteudo">Pular para o conteúdo</a>

          <header class="topbar">
            <div class="wrap topbar-inner">
              <a class="brand" href="/" aria-label="Atena Hub, início">
                ${brandMark()}
                <span class="brand-text">
                  <strong>Atena Hub</strong>
                  <span>painel do administrador</span>
                </span>
              </a>
              <div class="topbar-title">
                <span class="chip hide-xxs">v${escapeHtml(BuildInfo.VERSION)}</span>
                <span class="chip hide-xs">dados de ${escapeHtml(renderedAt())}</span>
              </div>
              <div class="header-actions">
                <a class="btn btn-text btn-sm hide-sm" href="/">Início</a>
                <a class="btn btn-tonal btn-sm" href="/admin" title="Recarrega os números">Atualizar</a>
                <a class="btn btn-ghost btn-sm" href="/admin/logout">Sair</a>
              </div>
            </div>
          </header>

          <nav class="section-nav" aria-label="Seções do painel">
            <ul>
              <li><a href="#visao">Visão geral</a></li>
              <li><a href="#contas">Contas</a></li>
              <li><a href="#dispositivos">Dispositivos</a></li>
              <li><a href="#atividade">Atividade</a></li>
              <li><a href="#streams">Streams</a></li>
              <li><a href="#armazenamento">Armazenamento</a></li>
              <li><a href="#tokens">Tokens</a></li>
            </ul>
          </nav>

          <main id="conteudo" class="wrap admin-main">
            $noticeHtml

            <section class="panel" id="visao">
              <div class="panel-head">
                <div>
                  <h2 class="panel-title">Visão geral</h2>
                  <p class="panel-sub">Totais deste servidor. Os números são de
                  quando a página carregou; <strong>Atualizar</strong> recarrega.
                  Nenhum dado sai daqui.</p>
                </div>
                $signupChip
              </div>
              <div class="panel-body">
                <p class="group-label">Sincronização</p>
                <div class="kpi-grid">
                  <div class="kpi accent">
                    <span class="kpi-label">Contas</span>
                    <strong class="kpi-value">${data.users.size}</strong>
                    <span class="kpi-hint">${data.users.count { it.disabled }} desativada(s)</span>
                  </div>
                  <div class="kpi">
                    <span class="kpi-label">Dispositivos</span>
                    <strong class="kpi-value">${data.devices.size}</strong>
                    <span class="kpi-hint">que já sincronizaram</span>
                  </div>
                  <div class="kpi">
                    <span class="kpi-label">Streams de app</span>
                    <strong class="kpi-value">$activeStreams</strong>
                    <span class="kpi-hint">${data.appStreams.size - activeStreams} removido(s)</span>
                  </div>
                </div>

                <p class="group-label">Conteúdo</p>
                <div class="kpi-grid">
                  <div class="kpi">
                    <span class="kpi-label">Notas</span>
                    <strong class="kpi-value">${data.notes}</strong>
                    <span class="kpi-hint">${data.trashed} na lixeira</span>
                  </div>
                  <div class="kpi">
                    <span class="kpi-label">Eventos</span>
                    <strong class="kpi-value">${data.events}</strong>
                    <span class="kpi-hint">${data.categories} categorias</span>
                  </div>
                </div>

                <p class="group-label">Armazenamento universal</p>
                <div class="kpi-grid">
                  <div class="kpi">
                    <span class="kpi-label">Registros</span>
                    <strong class="kpi-value">${data.records}</strong>
                    <span class="kpi-hint">documentos no store</span>
                  </div>
                  <div class="kpi">
                    <span class="kpi-label">Arquivos</span>
                    <strong class="kpi-value">${data.blobs}</strong>
                    <span class="kpi-hint">${formatBytes(data.blobBytes)} em blobs</span>
                  </div>
                  <div class="kpi">
                    <span class="kpi-label">Tokens ativos</span>
                    <strong class="kpi-value">${activeTokens + activeUserTokens}</strong>
                    <span class="kpi-hint">$activeTokens de cliente · $activeUserTokens de conta</span>
                  </div>
                </div>
              </div>
            </section>

            <section class="panel" id="contas">
              <div class="panel-head">
                <div>
                  <h2 class="panel-title">Contas</h2>
                  <p class="panel-sub">Quem tem conta aqui. Cada aparelho usa um token
                  da própria conta; revogar um não derruba os outros.</p>
                </div>
                $signupChip
              </div>
              <div class="panel-body">
                <div class="table-wrap">
                  <table>
                    <thead>
                      <tr>
                        <th>Usuário</th><th>Estado</th><th>Criada</th>
                        <th class="num">Streams</th><th class="num">Tokens</th>
                        <th></th><th>Senha</th>
                      </tr>
                    </thead>
                    <tbody>
                      $userRows
                    </tbody>
                  </table>
                </div>
              </div>
              <div class="panel-foot">
                <p class="panel-sub">
                  ${if (config.signup == Config.SIGNUP_PUBLIC) {
                      "Cadastro aberto: qualquer pessoa cria a própria conta em /signup."
                  } else {
                      "Cadastro controlado: só aqui se cria conta. Para abrir, use ATENA_SIGNUP=public."
                  }}
                </p>
                <form method="post" action="/admin/users" class="create">
                  <div class="field">
                    <label for="new-username">Usuário</label>
                    <input id="new-username" type="text" name="username" maxlength="32"
                           placeholder="ex.: maria" autocomplete="off" required>
                  </div>
                  <div class="field">
                    <label for="new-password">Senha (mín. ${config.passwordMin})</label>
                    <input id="new-password" type="password" name="password"
                           minlength="${config.passwordMin}" placeholder="senha inicial"
                           autocomplete="new-password" required>
                  </div>
                  <button type="submit" class="primary">Criar conta</button>
                </form>
              </div>
            </section>

            <section class="panel" id="dispositivos">
              <div class="panel-head">
                <div>
                  <h2 class="panel-title">Dispositivos</h2>
                  <p class="panel-sub">Cada aparelho que já chamou o servidor, com o
                  último sync, o volume e o token que usou.</p>
                </div>
                <span class="chip">${data.devices.size} no total</span>
              </div>
              <div class="panel-body">
                <div class="table-wrap">
                  <table>
                    <thead>
                      <tr>
                        <th>Dispositivo</th><th>IP</th><th>Último sync</th><th>Stream</th>
                        <th class="num">Enviou</th><th class="num">Baixou</th><th class="num">Volume</th>
                        <th>Token</th><th class="num">Rodadas</th>
                      </tr>
                    </thead>
                    <tbody>
                      $deviceRows
                    </tbody>
                  </table>
                </div>
              </div>
            </section>

            <section class="panel" id="atividade">
              <div class="panel-head">
                <div>
                  <h2 class="panel-title">Atividade recente</h2>
                  <p class="panel-sub">As últimas rodadas de sincronização, mais nova
                  primeiro. É o que mostra se um aparelho está vivo.</p>
                </div>
              </div>
              <div class="panel-body">
                <div class="table-wrap">
                  <table>
                    <thead>
                      <tr>
                        <th>Quando</th><th>Dispositivo</th><th>Stream</th>
                        <th class="num">Enviou</th><th class="num">Baixou</th>
                        <th class="num">Recebeu</th><th class="num">Devolveu</th>
                        <th>IP</th><th>Token</th>
                      </tr>
                    </thead>
                    <tbody>
                      $activityRows
                    </tbody>
                  </table>
                </div>
              </div>
            </section>

            <section class="panel" id="streams">
              <div class="panel-head">
                <div>
                  <h2 class="panel-title">Streams de app</h2>
                  <p class="panel-sub">Atena Protocol v1: um snapshot opaco por
                  <code>app_id</code> + <code>atena_id</code>. O hub não interpreta o
                  conteúdo; o formato é do app, declarado em <code>contract</code>.</p>
                </div>
                <span class="chip">$activeStreams ativo(s)</span>
              </div>
              <div class="panel-body">
                <div class="table-wrap">
                  <table>
                    <thead>
                      <tr>
                        <th>app_id</th><th>atena_id</th><th>contract</th>
                        <th class="num">Revisão</th><th class="num">Tamanho</th>
                        <th>Atualizado</th><th>Estado</th>
                      </tr>
                    </thead>
                    <tbody>
                      $appStreamRows
                    </tbody>
                  </table>
                </div>
              </div>
            </section>

            <section class="panel" id="armazenamento">
              <div class="panel-head">
                <div>
                  <h2 class="panel-title">Armazenamento universal</h2>
                  <p class="panel-sub">Coleções que algum app já criou. Um app novo só
                  escolhe um namespace e uma coleção — não precisa de endpoint novo
                  no servidor.</p>
                </div>
                <span class="chip">${data.streams.size} coleção(ões)</span>
              </div>
              <div class="panel-body">
                <div class="table-wrap">
                  <table>
                    <thead>
                      <tr>
                        <th>Namespace</th><th>Coleção</th><th class="num">Registros</th>
                        <th class="num">Removidos</th><th class="num">Volume</th>
                        <th class="num">Cursor</th><th>Última escrita</th>
                      </tr>
                    </thead>
                    <tbody>
                      $streamRows
                    </tbody>
                  </table>
                </div>
              </div>
            </section>

            <section class="panel" id="tokens">
              <div class="panel-head">
                <div>
                  <h2 class="panel-title">Tokens</h2>
                  <p class="panel-sub">Um token por aparelho. O valor completo aparece
                  uma única vez, na criação; o servidor guarda apenas o hash. Se
                  perder, revogue e crie outro.</p>
                </div>
                <span class="chip">${activeTokens + activeUserTokens} ativo(s)</span>
              </div>

              <div class="panel-body">
                <p class="group-label">Tokens de conta (Protocolo v1)</p>
                <div class="table-wrap">
                  <table>
                    <thead>
                      <tr>
                        <th>Conta</th><th>Rótulo</th><th>Token</th><th>Criado</th>
                        <th>Último uso</th><th>Estado</th><th></th>
                      </tr>
                    </thead>
                    <tbody>
                      $userTokenRows
                    </tbody>
                  </table>
                </div>
              </div>

              <div class="panel-foot">
                <form method="post" action="/admin/user-tokens" class="create">
                  <div class="field">
                    <label for="token-user">Conta</label>
                    <select id="token-user" name="userId" required>$userOptions</select>
                  </div>
                  <div class="field">
                    <label for="token-label">Rótulo</label>
                    <input id="token-label" type="text" name="label" maxlength="64"
                           placeholder="ex.: celular" required>
                  </div>
                  <button type="submit" class="primary">Criar token de conta</button>
                </form>
              </div>

              <div class="panel-body panel-divider">
                <p class="group-label">Tokens de cliente (legado)</p>
                <div class="table-wrap">
                  <table>
                    <thead>
                      <tr>
                        <th>Rótulo</th><th>Token</th><th>Escopo</th><th>Criado</th>
                        <th>Estado</th><th></th>
                      </tr>
                    </thead>
                    <tbody>
                      $tokenRows
                    </tbody>
                  </table>
                </div>
              </div>

              <div class="panel-foot">
                <form method="post" action="/admin/tokens" class="create">
                  <div class="field">
                    <label for="client-label">Rótulo</label>
                    <input id="client-label" type="text" name="label" maxlength="64"
                           placeholder="ex.: celular do João" required>
                  </div>
                  <div class="field">
                    <label for="client-scope">Escopo (vazio = todos)</label>
                    <input id="client-scope" type="text" name="scope" maxlength="256"
                           placeholder="namespaces, ex.: midia,tarefas">
                  </div>
                  <button type="submit" class="primary">Criar token de cliente</button>
                </form>
              </div>
            </section>
          </main>

          <footer class="site-footer">
            <div class="wrap footer-inner">
              <div class="footer-brand">
                ${brandMark()}
                <div>
                  <strong>Atena Hub v${escapeHtml(BuildInfo.VERSION)}</strong>
                  <span>GPL-3.0 · Open Apps Labs</span>
                </div>
              </div>
              <ul class="footer-links">
                <li><a href="/">Início</a></li>
                <li><a href="/health">Status</a></li>
                <li><a href="/admin/logout">Sair</a></li>
              </ul>
            </div>
          </footer>
        </body>
        </html>
    """.trimIndent()
}

// ---------------------------------------------------------------------------
// Created token pages
// ---------------------------------------------------------------------------

/** After creating: the only moment the secret exists on screen. */
private fun renderCreatedToken(created: TokenDto): String = tokenPage(
    title = "Token de cliente criado",
    details = """Rótulo: <strong>${escapeHtml(created.label.ifBlank { "sem rótulo" })}</strong> ·
        escopo: <strong>${escapeHtml(created.scope.ifBlank { "todos os namespaces" })}</strong>""",
    secret = created.secret.orEmpty()
)

/** After creating: the only moment the secret exists on screen. */
private fun renderCreatedUserToken(created: UserTokenDto): String = tokenPage(
    title = "Token de conta criado",
    details = """Conta: <strong>${escapeHtml(created.username)}</strong> ·
        rótulo: <strong>${escapeHtml(created.label.ifBlank { "sem rótulo" })}</strong>""",
    secret = created.secret.orEmpty()
)

/**
 * The secret is shown once, on a page that exists only for that: it is large,
 * selectable and never cached.
 */
private fun tokenPage(title: String, details: String, secret: String): String = """
    <!doctype html>
    <html lang="pt-BR">
    <head>
      <meta charset="utf-8">
      <meta name="viewport" content="width=device-width, initial-scale=1">
      <meta name="color-scheme" content="dark">
      <meta name="robots" content="noindex">
      ${faviconLink()}
      <title>$title · Atena Hub</title>
      <style>${atenaStyle()}</style>
    </head>
    <body>
      <header class="topbar">
        <div class="wrap topbar-inner">
          <a class="brand" href="/" aria-label="Atena Hub, início">
            ${brandMark()}
            <span class="brand-text">
              <strong>Atena Hub</strong>
              <span>painel do administrador</span>
            </span>
          </a>
          <div class="header-actions">
            <a class="btn btn-text btn-sm" href="/admin">Voltar ao painel</a>
          </div>
        </div>
      </header>

      <main class="wrap narrow">
        <h1 class="page-title">$title</h1>
        <p class="lead">$details</p>
        <div class="secret" role="group" aria-label="Token de acesso">
          <code>${escapeHtml(secret)}</code>
        </div>
        <p class="warn"><strong>Copie agora.</strong> O servidor guarda só o hash, então
        este valor não aparece de novo. Se perder, revogue este token e crie outro.</p>
        <p class="muted small">No app: <em>Configurações → Sync</em>. Um token por
        aparelho — assim revogar um não desliga os outros.</p>
        <p><a class="btn btn-ghost" href="/admin">Voltar ao painel</a></p>
      </main>

      <footer class="site-footer">
        <div class="wrap footer-inner">
          <span class="muted small">Atena Hub v${escapeHtml(BuildInfo.VERSION)} · GPL-3.0</span>
          <ul class="footer-links">
            <li><a href="/">Início</a></li>
            <li><a href="/health">Status</a></li>
          </ul>
        </div>
      </footer>
    </body>
    </html>
""".trimIndent()

private fun messagePage(title: String, message: String): String = """
    <!doctype html>
    <html lang="pt-BR">
    <head>
      <meta charset="utf-8">
      <meta name="viewport" content="width=device-width, initial-scale=1">
      <meta name="color-scheme" content="dark">
      <meta name="robots" content="noindex">
      ${faviconLink()}
      <title>$title · Atena Hub</title>
      <style>${atenaStyle()}</style>
    </head>
    <body>
      <main class="wrap narrow">
        <h1 class="page-title">$title</h1>
        <p class="form-error">${escapeHtml(message)}</p>
        <p><a class="btn btn-ghost" href="/admin">Voltar ao painel</a></p>
      </main>
    </body>
    </html>
""".trimIndent()

// ---------------------------------------------------------------------------
// Small helpers
// ---------------------------------------------------------------------------

private suspend fun crossSite(call: ApplicationCall): Boolean {
    if (call.request.header("Sec-Fetch-Site") == "cross-site") {
        call.respond(HttpStatusCode.Forbidden, ErrorResponse("cross-site request refused"))
        return true
    }
    return false
}

private suspend fun badId(call: ApplicationCall) {
    call.respond(HttpStatusCode.BadRequest, ErrorResponse("invalid id"))
}

/** The stream sizes are labelled the same way everywhere on the page. */
private fun streamBadge(stream: String): String = when {
    stream == "notes" -> """<span class="tag">notas</span>"""
    stream == "agenda" -> """<span class="tag">agenda</span>"""
    stream == "agenda-timers" -> """<span class="tag">agenda-timers</span>"""
    stream.startsWith("store:") ->
        """<span class="tag">store</span> <span class="mono">${escapeHtml(stream.removePrefix("store:"))}</span>"""
    else -> """<span class="muted">—</span>"""
}

/** When this page was rendered; the panel no longer reloads itself. */
private fun renderedAt(): String = java.time.LocalTime.now()
    .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss"))

private fun formatTime(epoch: Long): String {
    if (epoch <= 0) return "—"
    return java.time.Instant.ofEpochMilli(epoch)
        .atZone(java.time.ZoneId.systemDefault())
        .format(java.time.format.DateTimeFormatter.ofPattern("dd/MM HH:mm"))
}

/** "há quanto tempo", which is what tells the admin a device is alive. */
private fun relative(epoch: Long): String {
    if (epoch <= 0) return "nunca"
    val diff = System.currentTimeMillis() - epoch
    return when {
        diff < 60_000L -> "agora"
        diff < 3_600_000L -> "há ${diff / 60_000L} min"
        diff < 86_400_000L -> "há ${diff / 3_600_000L} h"
        else -> "há ${diff / 86_400_000L} d"
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes <= 0L -> "—"
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> String.format("%.1f KB", bytes / 1024.0)
    else -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
}
