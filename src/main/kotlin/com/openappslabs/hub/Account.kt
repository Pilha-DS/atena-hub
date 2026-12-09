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
import io.ktor.server.request.header
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** The account area: who owns the tokens, and what each one can see. */
private const val ACCOUNT_COOKIE = "atena_conta"
private const val ACCOUNT_TTL_MS = 30L * 24 * 60 * 60 * 1000

/**
 * Guessing a password is the only way in, so the form is throttled per IP.
 * The JSON client (`POST /api/v1/auth/login`) has its own limiter.
 */
private val accountLimiter = RateLimiter(maxAttempts = 10)

/**
 * The person behind the tokens, with a browser.
 *
 * The JSON API stays the contract for the apps; this is the same account seen
 * by its owner, one subject per screen:
 *
 *   /conta             totals, and where to go next
 *   /conta/aparelhos   which appliances said hello recently (presence)
 *   /conta/tokens      the tokens, with create and revoke
 *   /conta/apps        the snapshots this account stores
 *
 * The session is a signed cookie whose key is derived from the stored password
 * hash: resetting the password (by the admin) logs every browser out, and no
 * extra secret has to live in the database.
 */
fun Route.accountRoutes(
    config: Config,
    database: Database,
    appStreamService: AppStreamService
) {

    get("/entrar") {
        val user = call.currentAccount(database)
        if (user != null) {
            call.respondRedirect("/conta")
            return@get
        }
        call.respondHtml(
            loginPage(
                config,
                error = null,
                typedUser = "",
                depois = safeReturn(call),
                signupAvailable = database.signupOpen()
            )
        )
    }

    post("/entrar") {
        if (crossSite(call)) return@post
        val form = call.receiveParameters()
        val username = form["username"].orEmpty().trim()
        val password = form["password"].orEmpty()
        val depois = safeReturn(call, form["depois"].orEmpty())

        val key = "conta-login:${call.clientHost()}"
        if (accountLimiter.hit(key)) {
            call.respondHtml(
                loginPage(
                    config, "Muitas tentativas. Espere um minuto e tente de novo.",
                    username, depois, database.signupOpen()
                ),
                HttpStatusCode.TooManyRequests
            )
            return@post
        }
        val user = database.authenticate(username, password)
        if (user == null) {
            call.respondHtml(
                loginPage(
                    config, "Usuário ou senha inválidos.", username, depois,
                    database.signupOpen()
                ),
                HttpStatusCode.Unauthorized
            )
            return@post
        }
        accountLimiter.reset(key)
        val hash = database.passwordHashOf(user.id)
        if (hash == null) {
            call.respondRedirect("/entrar")
            return@post
        }
        val expiresAt = System.currentTimeMillis() + ACCOUNT_TTL_MS
        call.response.header(
            HttpHeaders.SetCookie,
            buildString {
                append(ACCOUNT_COOKIE).append('=')
                append(accountToken(user.id, expiresAt, hash))
                append("; Path=/; Max-Age=").append(ACCOUNT_TTL_MS / 1000L)
                append("; HttpOnly; SameSite=Strict")
                if (call.isHttps()) append("; Secure")
            }
        )
        call.respondRedirect(depois)
    }

    get("/sair") {
        call.response.header(
            HttpHeaders.SetCookie,
            ACCOUNT_COOKIE + "=; Path=/; Max-Age=0; HttpOnly; SameSite=Strict"
        )
        call.respondRedirect("/")
    }

    // --- the screens --------------------------------------------------------

    get("/conta") {
        val user = call.requireAccount(database) ?: return@get
        val presence = database.presence(user.id, System.currentTimeMillis())
        val tokens = database.read { connection -> database.userTokensFor(connection, user.id) }
        val apps = appStreamService.list(user.id)
        val activeApps = apps.filterNot { it.deleted }

        val body = numbers(
            listOf(
                Triple("Aparelhos agora", presence.size.toString(), "disseram olá há pouco"),
                Triple("Tokens ativos", tokens.count { !it.revoked }.toString(), "${tokens.size} no total"),
                Triple("Apps", activeApps.size.toString(), "${apps.size - activeApps.size} removidos"),
                Triple(
                    "Armazenado",
                    formatBytes(activeApps.sumOf { it.sizeBytes }),
                    "apenas snapshots"
                )
            )
        ) + block(
            title = "Sua conta",
            subtitle = "O que este servidor sabe sobre você.",
            body = """
                <div class="duas-colunas">
                  <div>
                    <p class="rotulo">Usuário</p>
                    <p><strong>${escapeHtml(user.username)}</strong></p>
                    <p class="rotulo">Perfil</p>
                    <p>${escapeHtml(user.role)} · desde ${formatTime(user.createdAt)}</p>
                  </div>
                  <div>
                    <p class="rotulo">Próximo passo</p>
                    <p class="pequeno suave">Escolha um assunto no menu: aparelhos,
                    tokens ou apps. Cada tela cuida de uma coisa só.</p>
                    <a class="botao fantasma pequeno" href="/conta/tokens">
                      ${icon("chave", 14)}<span>Ver meus tokens</span>
                    </a>
                  </div>
                </div>
            """.trimIndent()
        )

        call.respondHtml(
            appPage(
                nav = accountNav(),
                active = "/conta",
                user = user.username,
                subtitle = "minha conta",
                title = "Resumo",
                lead = "Os números da sua conta neste servidor.",
                content = body
            )
        )
    }

    get("/conta/aparelhos") {
        val user = call.requireAccount(database) ?: return@get
        val presence = database.presence(user.id, System.currentTimeMillis())
        val rows = presence.joinToString("") { row ->
            val where = when {
                row.lanHost.isNotBlank() -> "${row.lanHost}:${row.lanPort}"
                row.endpoint.isNotBlank() -> row.endpoint
                else -> "—"
            }
            """
            <tr>
              <td><strong>${escapeHtml(row.deviceName.ifBlank { "sem nome" })}</strong><br>
                  <span class="mono">${escapeHtml(row.deviceId)}</span></td>
              <td class="mono">${escapeHtml(where)}</td>
              <td>${relative(row.lastSeenAt)} <span class="suave">(${formatTime(row.lastSeenAt)})</span></td>
              <td>${badge(row.apRole.ifBlank { "—" })}</td>
            </tr>
            """.trimIndent()
        }
        val table = if (rows.isBlank()) {
            """<p class="vazio">Nenhum aparelho apareceu ainda. Abra o app e mande um sync.</p>"""
        } else {
            """
            <div class="tabela-rolagem">
              <table>
                <thead><tr><th>Aparelho</th><th>Endereço local</th><th>Visto</th><th>Papel</th></tr></thead>
                <tbody>$rows</tbody>
              </table>
            </div>
            """.trimIndent()
        }

        call.respondHtml(
            appPage(
                nav = accountNav(),
                active = "/conta/aparelhos",
                user = user.username,
                subtitle = "minha conta",
                title = "Aparelhos",
                lead = "Quem falou com o servidor nos últimos minutos. A presença expira " +
                    "sozinha: um aparelho desligado desaparece daqui.",
                content = block(
                    title = "Presentes agora",
                    subtitle = "${presence.size} aparelho(s) com endereço conhecido.",
                    body = table
                )
            )
        )
    }

    get("/conta/tokens") {
        val user = call.requireAccount(database) ?: return@get
        val tokens = database.read { connection -> database.userTokensFor(connection, user.id) }
        val rows = tokens.joinToString("") { token ->
            val state = if (token.revoked) badge("revogado", "ruim") else badge("ativo", "ok")
            val action = if (token.revoked) "" else """
                <form method="post" action="/conta/tokens/${token.id}/revogar" class="inline">
                  <button type="submit" class="perigo">Revogar</button>
                </form>
            """.trimIndent()
            val lastUsed = if (token.lastUsedAt > 0) relative(token.lastUsedAt) else "—"
            """
            <tr>
              <td><strong>${escapeHtml(token.label)}</strong></td>
              <td class="mono">${escapeHtml(token.prefix)}</td>
              <td class="suave agora">${formatTime(token.createdAt)}</td>
              <td class="suave agora">$lastUsed</td>
              <td>$state</td>
              <td>$action</td>
            </tr>
            """.trimIndent()
        }
        val table = if (rows.isBlank()) {
            """<p class="vazio">Nenhum token ainda. Crie um abaixo, um por aparelho.</p>"""
        } else {
            """
            <div class="tabela-rolagem">
              <table>
                <thead><tr>
                  <th>Aparelho</th><th>Token</th><th>Criado</th><th>Último uso</th>
                  <th>Estado</th><th></th>
                </tr></thead>
                <tbody>$rows</tbody>
              </table>
            </div>
            """.trimIndent()
        }

        val body = block(
            title = "Seus tokens",
            subtitle = "Um por aparelho. Revogar um não desliga os outros.",
            body = table,
            footer = """
                <form method="post" action="/conta/tokens" class="formulario em-linha">
                  <div class="campo">
                    <label for="nome-aparelho">Nome do aparelho</label>
                    <input id="nome-aparelho" type="text" name="label" maxlength="64"
                           placeholder="celular, notebook…" required>
                  </div>
                  <button type="submit" class="principal">Criar token</button>
                </form>
            """.trimIndent()
        )

        call.respondHtml(
            appPage(
                nav = accountNav(),
                active = "/conta/tokens",
                user = user.username,
                subtitle = "minha conta",
                title = "Tokens",
                lead = "O que cada aparelho usa para sincronizar. O valor completo aparece " +
                    "uma única vez, na criação.",
                notice = noticeBlock(call.request.queryParameters["aviso"]),
                content = body
            )
        )
    }

    post("/conta/tokens") {
        val user = call.requireAccount(database) ?: return@post
        if (crossSite(call)) return@post
        val label = call.receiveParameters()["label"].orEmpty()
        val created = database.createUserToken(user.id, label)
        if (created?.secret == null) {
            call.respondRedirect("/conta/tokens?aviso=erro-id")
            return@post
        }
        call.respondHtml(
            appPage(
                nav = accountNav(),
                active = "/conta/tokens",
                user = user.username,
                subtitle = "minha conta",
                title = "Token criado",
                lead = "O único momento em que este valor aparece.",
                content = block(
                    title = "Cole no app",
                    subtitle = "Em Configurações → Sync, junto com o endereço do hub.",
                    body = """
                        <div class="segredo" role="group" aria-label="Token de acesso">
                          <code>${escapeHtml(created.secret)}</code>
                        </div>
                        <p class="aviso atencao">O servidor guarda só o hash: este valor não
                        aparece de novo. Se perder, revogue este token e crie outro.</p>
                        <p><a class="botao fantasma" href="/conta/tokens">Voltar aos tokens</a></p>
                    """.trimIndent()
                )
            )
        )
    }

    post("/conta/tokens/{id}/revogar") {
        val user = call.requireAccount(database) ?: return@post
        if (crossSite(call)) return@post
        val id = call.parameters["id"]?.toLongOrNull()
            ?: return@post call.respondRedirect("/conta/tokens?aviso=erro-id")
        if (database.userTokenOwner(id) != user.id) {
            call.respondRedirect("/conta/tokens?aviso=erro-token-alheio")
            return@post
        }
        database.revokeUserToken(id)
        call.respondRedirect("/conta/tokens?aviso=token-revogado")
    }

    get("/conta/apps") {
        val user = call.requireAccount(database) ?: return@get
        val apps = appStreamService.list(user.id)
        val rows = apps.joinToString("") { stream ->
            val state = if (stream.deleted) badge("removido", "ruim") else badge("ativo", "ok")
            """
            <tr>
              <td class="mono">${escapeHtml(stream.appId)}</td>
              <td class="mono">${escapeHtml(stream.atenaId)}</td>
              <td class="mono suave">${escapeHtml(stream.contract)}</td>
              <td class="num">${stream.revision}</td>
              <td class="num suave">${formatBytes(stream.sizeBytes)}</td>
              <td class="suave agora">${relative(stream.updatedAt)}</td>
              <td>$state</td>
            </tr>
            """.trimIndent()
        }
        val table = if (rows.isBlank()) {
            """<p class="vazio">Nenhum app gravou nada ainda. O primeiro sync de um app aparece aqui.</p>"""
        } else {
            """
            <div class="tabela-rolagem">
              <table>
                <thead><tr>
                  <th>app_id</th><th>atena_id</th><th>contract</th>
                  <th class="num">Revisão</th><th class="num">Tamanho</th>
                  <th>Atualizado</th><th>Estado</th>
                </tr></thead>
                <tbody>$rows</tbody>
              </table>
            </div>
            """.trimIndent()
        }

        call.respondHtml(
            appPage(
                nav = accountNav(),
                active = "/conta/apps",
                user = user.username,
                subtitle = "minha conta",
                title = "Apps",
                lead = "Um snapshot opaco por app e identificador. O hub não lê o conteúdo; " +
                    "o formato é definido pelo app.",
                content = block(
                    title = "Snapshots da conta",
                    subtitle = "${apps.count { !it.deleted }} ativo(s) · " +
                        "${formatBytes(apps.filterNot { it.deleted }.sumOf { it.sizeBytes })}",
                    body = table
                )
            )
        )
    }
}

private fun accountNav(): List<NavGroup> = listOf(
    NavGroup(
        entries = listOf(
            NavEntry("Resumo", "/conta", "painel"),
            NavEntry("Aparelhos", "/conta/aparelhos", "dispositivo"),
            NavEntry("Tokens", "/conta/tokens", "chave"),
            NavEntry("Apps", "/conta/apps", "streams")
        )
    )
)

// ---------------------------------------------------------------------------
// Session
// ---------------------------------------------------------------------------

/**
 * The account behind the cookie, or `null`. A disabled account and a bad
 * signature answer the same way: the browser is sent to the form.
 */
private fun ApplicationCall.currentAccount(database: Database): UserDto? {
    val raw = request.cookies[ACCOUNT_COOKIE] ?: return null
    val parts = raw.split('.')
    if (parts.size != 4 || parts[0] != "v1") return null
    val userId = parts[1].toLongOrNull() ?: return null
    val expiresAt = parts[2].toLongOrNull() ?: return null
    if (expiresAt <= System.currentTimeMillis()) return null
    val user = database.userById(userId) ?: return null
    if (user.disabled) return null
    val hash = database.passwordHashOf(user.id) ?: return null
    val expected = accountToken(user.id, expiresAt, hash)
    return if (MessageDigest.isEqual(expected.toByteArray(), raw.toByteArray())) user else null
}

/** Answers a redirect to the form, so a page never renders half of itself. */
private suspend fun ApplicationCall.requireAccount(database: Database): UserDto? {
    val user = currentAccount(database)
    if (user == null) {
        respondRedirect("/entrar?depois=${java.net.URLEncoder.encode(
            (request.local.uri).take(128), Charsets.UTF_8
        )}")
    }
    return user
}

/**
 * `v1.<userId>.<expiresAt>.<hmac>`; the key is the account's stored hash, so
 * a password reset invalidates every session without a second secret.
 */
private fun accountToken(userId: Long, expiresAt: Long, passwordHash: String): String {
    val key = sha256Hex("atena-conta-sessao\u0000$passwordHash").toByteArray(Charsets.US_ASCII)
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(key, "HmacSHA256"))
    val payload = "$userId.$expiresAt".toByteArray(Charsets.US_ASCII)
    val signature = mac.doFinal(payload).joinToString("") { "%02x".format(it) }
    return "v1.$userId.$expiresAt.$signature"
}

/** Only an internal account path is accepted as a return target. */
private fun safeReturn(call: ApplicationCall, value: String? = null): String {
    val target = value ?: call.request.queryParameters["depois"].orEmpty()
    return if (target.startsWith("/conta")) target else "/conta"
}

// ---------------------------------------------------------------------------
// Login page
// ---------------------------------------------------------------------------

private fun loginPage(
    config: Config,
    error: String?,
    typedUser: String,
    depois: String,
    signupAvailable: Boolean
): String {
    val errorHtml = error?.let {
        """<p class="aviso erro" role="alert">${escapeHtml(it)}</p>"""
    }.orEmpty()
    val signupNote = if (signupAvailable) {
        """<p class="nota">Não tem conta? <a href="/signup">Crie uma aqui</a>.</p>"""
    } else {
        """<p class="nota">Não tem conta? Peça ao administrador deste servidor.</p>"""
    }
    return htmlPage(
        title = "Entrar · Atena Hub",
        body = """
            ${siteHeader(config, null, signupAvailable, primaryCta = false)}
            <main id="conteudo" class="entrada-tela">
              <div class="entrada-cartao">
                <h1>Entrar</h1>
                <p class="descricao">Sua conta neste servidor. O token continua sendo
                o que os apps usam; aqui você cuida deles.</p>
                $errorHtml
                <form method="post" action="/entrar" class="formulario">
                  <input type="hidden" name="depois" value="${escapeHtml(depois)}">
                  <div class="campo">
                    <label for="username">Usuário</label>
                    <input id="username" type="text" name="username"
                           value="${escapeHtml(typedUser)}" maxlength="32"
                           autocomplete="username" spellcheck="false" required autofocus>
                  </div>
                  <div class="campo">
                    <label for="password">Senha</label>
                    <input id="password" type="password" name="password"
                           autocomplete="current-password" required>
                  </div>
                  <button type="submit" class="botao principal largo">Entrar</button>
                </form>
                $signupNote
              </div>
            </main>
            ${siteFooter(config)}
        """.trimIndent()
    )
}
