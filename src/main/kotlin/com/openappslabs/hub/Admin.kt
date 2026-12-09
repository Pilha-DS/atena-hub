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
 * The operator console: server-rendered HTML, no JavaScript.
 *
 * Regular clients never see it — they keep authenticating with a token. The
 * login exists only for the person running the hub, and the credentials come
 * from `ADMIN_USER` / `ADMIN_PASSWORD`. Without both variables the routes
 * answer 404, so the page cannot exist with an empty password.
 *
 * One destination per screen, the same rule as the rest of the ecosystem:
 *
 *   /admin                  totals only; the entry point
 *   /admin/contas           accounts, and the form that creates one
 *   /admin/dispositivos     every appliance that called the server
 *   /admin/atividade        the last sync rounds
 *   /admin/streams          app snapshots, with their owner
 *   /admin/armazenamento    universal collections
 *   /admin/tokens           account tokens
 *   /admin/tokens-clientes  legacy device tokens
 *
 * Every POST redirects to the GET of its subject, so reloading a page never
 * re-sends a form; the outcome travels as a notice code in the query string.
 */
fun Route.adminRoutes(
    config: Config,
    database: Database,
    storeService: StoreService,
    appStreamService: AppStreamService
) {
    val nav = adminNav()

    fun screen(
        active: String,
        title: String,
        lead: String? = null,
        actions: String = "",
        notice: String? = null,
        content: String
    ): String = appPage(
        nav = nav,
        active = active,
        user = config.adminUser.orEmpty().ifBlank { "admin" },
        subtitle = "administrador",
        title = title,
        lead = lead,
        actions = actions,
        notice = notice,
        logout = "/admin/logout",
        content = content
    )

    fun notice(call: ApplicationCall): String = noticeBlock(call.request.queryParameters["aviso"])

    // --- login ------------------------------------------------------------

    get("/admin") {
        if (!config.adminEnabled) return@get notFound(call)
        if (!call.adminAuthenticated(config)) {
            // No `WWW-Authenticate` on purpose: the page owns the login form,
            // so the browser must not open its native credential dialog.
            call.respondHtml(adminLoginPage(config, error = null), HttpStatusCode.Unauthorized)
            return@get
        }
        call.respondHtml(
            screen(
                active = "/admin",
                title = "Visão geral",
                lead = "Os totais deste servidor. Cada número tem uma tela própria " +
                    "no menu, com o detalhe por trás dele.",
                content = overviewScreen(database)
            )
        )
    }

    get("/admin/login") {
        if (!config.adminEnabled) return@get notFound(call)
        if (call.adminAuthenticated(config)) {
            call.respondRedirect("/admin")
            return@get
        }
        call.respondHtml(
            adminLoginPage(
                config,
                error = null,
                justLeft = call.request.queryParameters["left"] == "1"
            )
        )
    }

    post("/admin/login") {
        if (!config.adminEnabled) return@post notFound(call)
        if (crossSite(call)) return@post
        val form = call.receiveParameters()
        val username = form["username"].orEmpty()
        val password = form["password"].orEmpty()
        val key = "admin-login:${call.clientHost()}"
        if (adminLimiter.hit(key)) {
            call.respondHtml(
                adminLoginPage(
                    config,
                    "Muitas tentativas. Espere um minuto e tente de novo.",
                    typedUser = username
                ),
                HttpStatusCode.TooManyRequests
            )
            return@post
        }
        if (!config.credentialsMatch(username, password)) {
            log.info("admin login failed from {}", call.clientHost())
            call.respondHtml(
                adminLoginPage(config, "Usuário ou senha inválidos.", typedUser = username),
                HttpStatusCode.Unauthorized
            )
            return@post
        }
        adminLimiter.reset(key)
        call.response.header(
            HttpHeaders.SetCookie,
            setSessionCookie(call, config, System.currentTimeMillis() + SESSION_TTL_MS)
        )
        log.info("admin login from {}", call.clientHost())
        call.respondRedirect("/admin")
    }

    get("/admin/logout") {
        call.logout(config)
    }

    post("/admin/logout") {
        call.logout(config)
    }

    // --- accounts ---------------------------------------------------------

    get("/admin/contas") {
        if (!config.adminEnabled) return@get notFound(call)
        if (!call.requireAdmin(config)) return@get
        val data = runCatching {
            database.read { connection -> database.users(connection) }
        }.getOrElse { error -> return@get call.respondHtml(databaseErrorPage(error)) }

        val rows = data.joinToString("") { user ->
            val state = if (user.disabled) badge("desativada", "ruim") else badge("ativa", "ok")
            val action = if (user.username == Database.OWNER_USERNAME) {
                """<span class="suave pequeno">conta do boot</span>"""
            } else {
                """
                <form method="post" action="/admin/contas/${user.id}/desativar" class="inline">
                  <button type="submit" class="${if (user.disabled) "" else "perigo"}">${
                    if (user.disabled) "Reativar" else "Desativar"
                }</button>
                </form>
                """.trimIndent()
            }
            val password = """
                <form method="post" action="/admin/contas/${user.id}/senha" class="formulario compacto">
                  <input type="password" name="password" placeholder="nova senha"
                         minlength="${config.passwordMin}" autocomplete="new-password" required>
                  <button type="submit">Definir</button>
                </form>
            """.trimIndent()
            """
            <tr>
              <td><strong>${escapeHtml(user.username)}</strong><br>
                  <span class="mono">${escapeHtml(user.role)}</span></td>
              <td>$state</td>
              <td class="suave agora">${formatTime(user.createdAt)}</td>
              <td class="num">${user.streams}</td>
              <td class="num">${user.tokens}</td>
              <td>$action</td>
              <td>$password</td>
            </tr>
            """.trimIndent()
        }

        val signupNote = if (database.signupOpen()) {
            "Cadastro aberto: qualquer pessoa cria a própria conta em /signup."
        } else {
            "Cadastro controlado: só aqui se cria conta. O interruptor fica em Cadastro."
        }

        call.respondHtml(
            screen(
                active = "/admin/contas",
                title = "Contas",
                lead = "Quem tem conta aqui. Cada aparelho usa um token da própria conta; " +
                    "revogar um não derruba os outros.",
                notice = notice(call),
                content = block(
                    title = "Todas as contas",
                    subtitle = "${data.size} conta(s) · $signupNote",
                    body = if (rows.isBlank()) {
                        """<p class="vazio">Nenhuma conta ainda.</p>"""
                    } else {
                        """
                        <div class="tabela-rolagem">
                          <table>
                            <thead><tr>
                              <th>Usuário</th><th>Estado</th><th>Criada</th>
                              <th class="num">Streams</th><th class="num">Tokens</th>
                              <th></th><th>Senha</th>
                            </tr></thead>
                            <tbody>$rows</tbody>
                          </table>
                        </div>
                        """.trimIndent()
                    },
                    footer = """
                        <form method="post" action="/admin/contas" class="formulario em-linha">
                          <div class="campo">
                            <label for="novo-usuario">Usuário</label>
                            <input id="novo-usuario" type="text" name="username" maxlength="32"
                                   placeholder="ex.: maria" autocomplete="off" required>
                          </div>
                          <div class="campo">
                            <label for="nova-senha">Senha (mín. ${config.passwordMin})</label>
                            <input id="nova-senha" type="password" name="password"
                                   minlength="${config.passwordMin}" placeholder="senha inicial"
                                   autocomplete="new-password" required>
                          </div>
                          <button type="submit" class="principal">Criar conta</button>
                        </form>
                    """.trimIndent()
                )
            )
        )
    }

    post("/admin/contas") {
        if (!call.requireAdmin(config)) return@post
        if (crossSite(call)) return@post
        val form = call.receiveParameters()
        val username = form["username"].orEmpty().trim()
        val password = form["password"].orEmpty()
        val problem = validateCredentials(username, password, config)
        if (problem != null) {
            val code = if (problem.startsWith("password must")) {
                "conta-senha-curta"
            } else {
                "conta-invalida"
            }
            call.respondRedirect("/admin/contas?aviso=$code")
            return@post
        }
        val created = database.createUser(username, password)
        val code = if (created == null) "conta-invalida" else "conta-criada"
        call.respondRedirect("/admin/contas?aviso=$code")
    }

    post("/admin/contas/{id}/desativar") {
        if (!call.requireAdmin(config)) return@post
        if (crossSite(call)) return@post
        val id = call.parameters["id"]?.toLongOrNull()
            ?: return@post call.respondRedirect("/admin/contas?aviso=erro-id")
        val target = database.userById(id)
        if (target?.username == Database.OWNER_USERNAME) {
            call.respondRedirect("/admin/contas?aviso=conta-owner")
            return@post
        }
        database.setUserDisabled(id, disabled = !(target?.disabled ?: false))
        val code = if (target?.disabled == true) "conta-reativada" else "conta-desativada"
        call.respondRedirect("/admin/contas?aviso=$code")
    }

    post("/admin/contas/{id}/senha") {
        if (!call.requireAdmin(config)) return@post
        if (crossSite(call)) return@post
        val id = call.parameters["id"]?.toLongOrNull()
            ?: return@post call.respondRedirect("/admin/contas?aviso=erro-id")
        val password = call.receiveParameters()["password"].orEmpty()
        if (password.length < config.passwordMin) {
            call.respondRedirect("/admin/contas?aviso=erro-senha-curta")
            return@post
        }
        database.setUserPassword(id, password)
        call.respondRedirect("/admin/contas?aviso=senha-redefinida")
    }

    // --- signup gate ------------------------------------------------------

    /**
     * One subject: may anyone create an account right now?
     *
     * The switch is stored in the database and takes effect on the next
     * request, so opening signup for a friend and closing it afterwards does
     * not need a restart or an environment change. `ATENA_SIGNUP` only seeds
     * the first boot.
     */
    get("/admin/cadastro") {
        if (!config.adminEnabled) return@get notFound(call)
        if (!call.requireAdmin(config)) return@get
        val open = database.signupOpen()

        val state = if (open) badge("aberto", "ok") else badge("fechado", "atencao")
        val action = if (open) {
            """
            <form method="post" action="/admin/cadastro/fechar">
              <button type="submit" class="perigo">Fechar o cadastro</button>
            </form>
            """.trimIndent()
        } else {
            """
            <form method="post" action="/admin/cadastro/abrir">
              <button type="submit" class="principal">Abrir o cadastro</button>
            </form>
            """.trimIndent()
        }
        val effect = if (open) {
            """Qualquer pessoa que alcançar este servidor cria conta em
            <a href="/signup">/signup</a> e recebe um token na hora. Feche quando o
            convidado terminar."""
        } else {
            """Só esta tela cria conta. Quem abrir <a href="/signup">/signup</a> vê o
            aviso de cadastro fechado, e <code>POST /api/v1/auth/register</code>
            responde 403."""
        }

        call.respondHtml(
            screen(
                active = "/admin/cadastro",
                title = "Cadastro",
                lead = "O cadastro público pode ser aberto e fechado aqui, na hora.",
                notice = notice(call),
                content = block(
                    title = "Cadastro público",
                    subtitle = "Vale imediatamente, sem reiniciar o servidor.",
                    badge = state,
                    body = """
                        <p class="descricao">$effect</p>
                        <div class="acoes">$action</div>
                    """.trimIndent(),
                    footer = """
                        <p class="pequeno suave">`ATENA_SIGNUP` só define o valor do
                        primeiro boot. Depois disso, a decisão é a daqui e fica gravada no
                        banco: reiniciar o container não muda o estado. Contas criadas
                        pelo administrador em <a href="/admin/contas">Contas</a> funcionam
                        com o cadastro fechado.</p>
                    """.trimIndent()
                )
            )
        )
    }

    post("/admin/cadastro/abrir") {
        if (!call.requireAdmin(config)) return@post
        if (crossSite(call)) return@post
        database.setSignupOpen(true)
        log.info("public signup opened by the operator")
        call.respondRedirect("/admin/cadastro?aviso=cadastro-aberto")
    }

    post("/admin/cadastro/fechar") {
        if (!call.requireAdmin(config)) return@post
        if (crossSite(call)) return@post
        database.setSignupOpen(false)
        log.info("public signup closed by the operator")
        call.respondRedirect("/admin/cadastro?aviso=cadastro-fechado")
    }

    // --- devices ----------------------------------------------------------

    get("/admin/dispositivos") {
        if (!config.adminEnabled) return@get notFound(call)
        if (!call.requireAdmin(config)) return@get
        val devices = runCatching {
            database.read { connection -> database.deviceSummaries(connection) }
        }.getOrElse { error -> return@get call.respondHtml(databaseErrorPage(error)) }

        val rows = devices.joinToString("") { device ->
            val lastSync = if (device.rounds == 0) {
                """<span class="suave">nunca sincronizou</span>"""
            } else {
                """${relative(device.lastSync)} <span class="suave">(${formatTime(device.lastSync)})</span>"""
            }
            """
            <tr>
              <td><strong>${escapeHtml(device.name.ifBlank { "sem nome" })}</strong><br>
                  <span class="mono">${escapeHtml(device.id)}</span></td>
              <td class="mono">${escapeHtml(device.ip)}</td>
              <td class="agora">$lastSync</td>
              <td>${streamBadge(device.lastStream)}</td>
              <td class="num">${device.pushed}</td>
              <td class="num">${device.pulled}</td>
              <td class="num suave agora">${formatBytes(device.bytesIn)} ↑ · ${formatBytes(device.bytesOut)} ↓</td>
              <td class="suave">${escapeHtml(device.tokenLabel.ifBlank { "—" })}</td>
              <td class="num suave">${device.rounds}</td>
            </tr>
            """.trimIndent()
        }

        call.respondHtml(
            screen(
                active = "/admin/dispositivos",
                title = "Dispositivos",
                lead = "Cada aparelho que já chamou o servidor, com o último sync, o volume " +
                    "e o token que usou.",
                content = block(
                    title = "Aparelhos",
                    subtitle = "${devices.size} aparelho(s) conhecido(s).",
                    badge = badge("${devices.count { it.rounds > 0 }} sincronizando", "ambar"),
                    body = if (rows.isBlank()) {
                        """<p class="vazio">Nenhum dispositivo sincronizou ainda.</p>"""
                    } else {
                        """
                        <div class="tabela-rolagem">
                          <table>
                            <thead><tr>
                              <th>Dispositivo</th><th>IP</th><th>Último sync</th><th>Stream</th>
                              <th class="num">Enviou</th><th class="num">Baixou</th>
                              <th class="num">Volume</th><th>Token</th><th class="num">Rodadas</th>
                            </tr></thead>
                            <tbody>$rows</tbody>
                          </table>
                        </div>
                        """.trimIndent()
                    }
                )
            )
        )
    }

    // --- activity ---------------------------------------------------------

    get("/admin/atividade") {
        if (!config.adminEnabled) return@get notFound(call)
        if (!call.requireAdmin(config)) return@get
        val activity = runCatching {
            database.read { connection -> database.recentActivity(connection) }
        }.getOrElse { error -> return@get call.respondHtml(databaseErrorPage(error)) }

        val rows = activity.joinToString("") { entry ->
            """
            <tr>
              <td class="agora">${formatTime(entry.at)} <span class="suave">(${relative(entry.at)})</span></td>
              <td>${escapeHtml(entry.deviceName.ifBlank { entry.deviceId })}</td>
              <td>${streamBadge(entry.stream)}</td>
              <td class="num">${entry.pushed}</td>
              <td class="num">${entry.pulled}</td>
              <td class="num suave">${formatBytes(entry.bytesIn)}</td>
              <td class="num suave">${formatBytes(entry.bytesOut)}</td>
              <td class="mono">${escapeHtml(entry.ip)}</td>
              <td class="suave">${escapeHtml(entry.tokenLabel.ifBlank { "—" })}</td>
            </tr>
            """.trimIndent()
        }

        call.respondHtml(
            screen(
                active = "/admin/atividade",
                title = "Atividade",
                lead = "As últimas rodadas de sincronização, mais nova primeiro. É o que " +
                    "mostra se um aparelho está vivo.",
                content = block(
                    title = "Rodadas recentes",
                    subtitle = "${activity.size} entrada(s).",
                    body = if (rows.isBlank()) {
                        """<p class="vazio">Nada sincronizou ainda. Abra um app e mande um sync.</p>"""
                    } else {
                        """
                        <div class="tabela-rolagem">
                          <table>
                            <thead><tr>
                              <th>Quando</th><th>Dispositivo</th><th>Stream</th>
                              <th class="num">Enviou</th><th class="num">Baixou</th>
                              <th class="num">Recebeu</th><th class="num">Devolveu</th>
                              <th>IP</th><th>Token</th>
                            </tr></thead>
                            <tbody>$rows</tbody>
                          </table>
                        </div>
                        """.trimIndent()
                    }
                )
            )
        )
    }

    // --- app streams ------------------------------------------------------

    get("/admin/streams") {
        if (!config.adminEnabled) return@get notFound(call)
        if (!call.requireAdmin(config)) return@get
        val streams = runCatching { ownedStreams(database) }
            .getOrElse { error -> return@get call.respondHtml(databaseErrorPage(error)) }

        val rows = streams.joinToString("") { stream ->
            val state = if (stream.deleted) badge("removido", "ruim") else badge("ativo", "ok")
            """
            <tr>
              <td><strong>${escapeHtml(stream.username)}</strong></td>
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

        call.respondHtml(
            screen(
                active = "/admin/streams",
                title = "Streams de app",
                lead = "Atena Protocol v1: um snapshot opaco por app e identificador. O hub " +
                    "não interpreta o conteúdo; o formato é do app, declarado em contract.",
                content = block(
                    title = "Snapshots",
                    subtitle = "${streams.count { !it.deleted }} ativo(s) de ${streams.size}.",
                    body = if (rows.isBlank()) {
                        """<p class="vazio">Nenhum app usou o protocolo universal ainda.</p>"""
                    } else {
                        """
                        <div class="tabela-rolagem">
                          <table>
                            <thead><tr>
                              <th>Conta</th><th>app_id</th><th>atena_id</th><th>contract</th>
                              <th class="num">Revisão</th><th class="num">Tamanho</th>
                              <th>Atualizado</th><th>Estado</th>
                            </tr></thead>
                            <tbody>$rows</tbody>
                          </table>
                        </div>
                        """.trimIndent()
                    }
                )
            )
        )
    }

    // --- universal store --------------------------------------------------

    get("/admin/armazenamento") {
        if (!config.adminEnabled) return@get notFound(call)
        if (!call.requireAdmin(config)) return@get
        val streams = runCatching { storeService.streams() }
            .getOrElse { error -> return@get call.respondHtml(databaseErrorPage(error)) }

        val rows = streams.joinToString("") { stream ->
            """
            <tr>
              <td class="mono">${escapeHtml(stream.namespace)}</td>
              <td class="mono">${escapeHtml(stream.collection)}</td>
              <td class="num">${stream.records}</td>
              <td class="num suave">${stream.deleted}</td>
              <td class="num suave">${formatBytes(stream.bytes)}</td>
              <td class="num suave">${stream.cursor}</td>
              <td class="suave agora">${relative(stream.lastWrite)}</td>
            </tr>
            """.trimIndent()
        }

        call.respondHtml(
            screen(
                active = "/admin/armazenamento",
                title = "Armazenamento",
                lead = "Coleções que algum app já criou. Um app novo só escolhe um namespace " +
                    "e uma coleção — não precisa de endpoint novo no servidor.",
                content = block(
                    title = "Coleções",
                    subtitle = "${streams.size} coleção(ões) · " +
                        "${formatBytes(streams.sumOf { it.bytes })} no total.",
                    body = if (rows.isBlank()) {
                        """<p class="vazio">Nenhum app usou o armazenamento universal ainda.</p>"""
                    } else {
                        """
                        <div class="tabela-rolagem">
                          <table>
                            <thead><tr>
                              <th>Namespace</th><th>Coleção</th><th class="num">Registros</th>
                              <th class="num">Removidos</th><th class="num">Volume</th>
                              <th class="num">Cursor</th><th>Última escrita</th>
                            </tr></thead>
                            <tbody>$rows</tbody>
                          </table>
                        </div>
                        """.trimIndent()
                    }
                )
            )
        )
    }

    // --- account tokens ---------------------------------------------------

    get("/admin/tokens") {
        if (!config.adminEnabled) return@get notFound(call)
        if (!call.requireAdmin(config)) return@get
        val data = runCatching {
            database.read { connection ->
                database.users(connection) to database.userTokens(connection)
            }
        }.getOrElse { error -> return@get call.respondHtml(databaseErrorPage(error)) }
        val (users, tokens) = data

        val rows = tokens.joinToString("") { token ->
            val state = if (token.revoked) badge("revogado", "ruim") else badge("ativo", "ok")
            val action = if (token.revoked) "" else """
                <form method="post" action="/admin/tokens/${token.id}/revogar" class="inline">
                  <button type="submit" class="perigo">Revogar</button>
                </form>
            """.trimIndent()
            val lastUsed = if (token.lastUsedAt > 0) relative(token.lastUsedAt) else "—"
            """
            <tr>
              <td>${escapeHtml(token.username)}</td>
              <td>${escapeHtml(token.label)}</td>
              <td class="mono">${escapeHtml(token.prefix)}</td>
              <td class="suave agora">${formatTime(token.createdAt)}</td>
              <td class="suave agora">$lastUsed</td>
              <td>$state</td>
              <td>$action</td>
            </tr>
            """.trimIndent()
        }

        val options = users.filterNot { it.disabled }.joinToString("") {
            """<option value="${it.id}">${escapeHtml(it.username)}</option>"""
        }

        call.respondHtml(
            screen(
                active = "/admin/tokens",
                title = "Tokens de conta",
                lead = "Um token por aparelho, ligado a uma conta do Protocolo v1. O valor " +
                    "completo aparece uma única vez, na criação.",
                notice = notice(call),
                content = block(
                    title = "Tokens emitidos",
                    subtitle = "${tokens.count { !it.revoked }} ativo(s) de ${tokens.size}.",
                    body = if (rows.isBlank()) {
                        """<p class="vazio">Nenhum token de conta criado.</p>"""
                    } else {
                        """
                        <div class="tabela-rolagem">
                          <table>
                            <thead><tr>
                              <th>Conta</th><th>Aparelho</th><th>Token</th><th>Criado</th>
                              <th>Último uso</th><th>Estado</th><th></th>
                            </tr></thead>
                            <tbody>$rows</tbody>
                          </table>
                        </div>
                        """.trimIndent()
                    },
                    footer = """
                        <form method="post" action="/admin/tokens" class="formulario em-linha">
                          <div class="campo">
                            <label for="token-conta">Conta</label>
                            <select id="token-conta" name="userId" required>$options</select>
                          </div>
                          <div class="campo">
                            <label for="token-rotulo">Nome do aparelho</label>
                            <input id="token-rotulo" type="text" name="label" maxlength="64"
                                   placeholder="ex.: celular" required>
                          </div>
                          <button type="submit" class="principal">Criar token</button>
                        </form>
                    """.trimIndent()
                )
            )
        )
    }

    post("/admin/tokens") {
        if (!call.requireAdmin(config)) return@post
        if (crossSite(call)) return@post
        val form = call.receiveParameters()
        val userId = form["userId"]?.toLongOrNull()
            ?: return@post call.respondRedirect("/admin/tokens?aviso=erro-id")
        val created = database.createUserToken(userId, form["label"].orEmpty())
        if (created == null) {
            call.respondRedirect("/admin/tokens?aviso=erro-conta-ausente")
            return@post
        }
        call.respondHtml(
            screen(
                active = "/admin/tokens",
                title = "Token criado",
                lead = "O único momento em que este valor aparece.",
                content = block(
                    title = "Cole no app",
                    subtitle = "Conta <strong>${escapeHtml(created.username)}</strong> · " +
                        "aparelho <strong>${escapeHtml(created.label)}</strong>",
                    body = """
                        <div class="segredo" role="group" aria-label="Token de acesso">
                          <code>${escapeHtml(created.secret.orEmpty())}</code>
                        </div>
                        <p class="aviso atencao">O servidor guarda só o hash: este valor não
                        aparece de novo. Se perder, revogue este token e crie outro.</p>
                        <p><a class="botao fantasma" href="/admin/tokens">Voltar aos tokens</a></p>
                    """.trimIndent()
                )
            )
        )
    }

    post("/admin/tokens/{id}/revogar") {
        if (!call.requireAdmin(config)) return@post
        if (crossSite(call)) return@post
        val id = call.parameters["id"]?.toLongOrNull()
            ?: return@post call.respondRedirect("/admin/tokens?aviso=erro-id")
        database.revokeUserToken(id)
        call.respondRedirect("/admin/tokens?aviso=token-revogado")
    }

    // --- legacy client tokens ---------------------------------------------

    get("/admin/tokens-clientes") {
        if (!config.adminEnabled) return@get notFound(call)
        if (!call.requireAdmin(config)) return@get
        val tokens = runCatching {
            database.read { connection ->
                listOf(database.masterTokenDto(connection)) + database.tokens(connection)
            }
        }.getOrElse { error -> return@get call.respondHtml(databaseErrorPage(error)) }

        val rows = tokens.joinToString("") { token ->
            val state = if (token.revoked) badge("revogado", "ruim") else badge("ativo", "ok")
            val action = when {
                token.revoked -> ""
                token.id == 0L -> """<span class="suave pequeno">token do boot</span>"""
                else -> """
                    <form method="post" action="/admin/tokens-clientes/${token.id}/revogar" class="inline">
                      <button type="submit" class="perigo">Revogar</button>
                    </form>
                """.trimIndent()
            }
            val scope = if (token.scope.isBlank()) {
                """<span class="suave">todos</span>"""
            } else {
                """<span class="mono">${escapeHtml(token.scope)}</span>"""
            }
            """
            <tr>
              <td><strong>${escapeHtml(token.label)}</strong></td>
              <td class="mono">${escapeHtml(token.prefix)}</td>
              <td>$scope</td>
              <td class="suave agora">${formatTime(token.createdAt)}</td>
              <td>$state</td>
              <td>$action</td>
            </tr>
            """.trimIndent()
        }

        call.respondHtml(
            screen(
                active = "/admin/tokens-clientes",
                title = "Tokens de cliente",
                lead = "O caminho legado (/api/v1/sync, agenda, store, blobs) não tem conta: " +
                    "cada cliente recebe um token de dispositivo.",
                notice = notice(call),
                content = block(
                    title = "Tokens de dispositivo",
                    subtitle = "${tokens.count { !it.revoked }} ativo(s) de ${tokens.size}.",
                    body = """
                        <div class="tabela-rolagem">
                          <table>
                            <thead><tr>
                              <th>Rótulo</th><th>Token</th><th>Escopo</th><th>Criado</th>
                              <th>Estado</th><th></th>
                            </tr></thead>
                            <tbody>$rows</tbody>
                          </table>
                        </div>
                    """.trimIndent(),
                    footer = """
                        <form method="post" action="/admin/tokens-clientes" class="formulario em-linha">
                          <div class="campo">
                            <label for="cliente-rotulo">Rótulo</label>
                            <input id="cliente-rotulo" type="text" name="label" maxlength="64"
                                   placeholder="ex.: celular do João" required>
                          </div>
                          <div class="campo">
                            <label for="cliente-escopo">Escopo <em>(vazio = todos)</em></label>
                            <input id="cliente-escopo" type="text" name="scope" maxlength="256"
                                   placeholder="namespaces, ex.: midia,tarefas">
                          </div>
                          <button type="submit" class="principal">Criar token</button>
                        </form>
                    """.trimIndent()
                )
            )
        )
    }

    post("/admin/tokens-clientes") {
        if (!call.requireAdmin(config)) return@post
        if (crossSite(call)) return@post
        val form = call.receiveParameters()
        val created = database.createToken(form["label"].orEmpty(), form["scope"].orEmpty())
        call.respondHtml(
            screen(
                active = "/admin/tokens-clientes",
                title = "Token de cliente criado",
                lead = "O único momento em que este valor aparece.",
                content = block(
                    title = "Cole no app",
                    subtitle = "Rótulo <strong>${escapeHtml(created.label.ifBlank { "sem rótulo" })}</strong> · " +
                        "escopo <strong>${escapeHtml(created.scope.ifBlank { "todos os namespaces" })}</strong>",
                    body = """
                        <div class="segredo" role="group" aria-label="Token de acesso">
                          <code>${escapeHtml(created.secret.orEmpty())}</code>
                        </div>
                        <p class="aviso atencao">O servidor guarda o valor deste token. Se perder,
                        revogue e crie outro.</p>
                        <p><a class="botao fantasma" href="/admin/tokens-clientes">Voltar aos tokens</a></p>
                    """.trimIndent()
                )
            )
        )
    }

    post("/admin/tokens-clientes/{id}/revogar") {
        if (!call.requireAdmin(config)) return@post
        if (crossSite(call)) return@post
        val id = call.parameters["id"]?.toLongOrNull()
            ?: return@post call.respondRedirect("/admin/tokens-clientes?aviso=erro-id")
        database.revokeToken(id)
        call.respondRedirect("/admin/tokens-clientes?aviso=token-revogado")
    }
}

private fun adminNav(): List<NavGroup> = listOf(
    NavGroup(
        entries = listOf(
            NavEntry("Visão geral", "/admin", "painel"),
            NavEntry("Contas", "/admin/contas", "contas"),
            NavEntry("Dispositivos", "/admin/dispositivos", "dispositivo"),
            NavEntry("Atividade", "/admin/atividade", "atividade")
        )
    ),
    NavGroup(
        title = "Dados",
        entries = listOf(
            NavEntry("Streams", "/admin/streams", "streams"),
            NavEntry("Armazenamento", "/admin/armazenamento", "armazenamento")
        )
    ),
    NavGroup(
        title = "Acesso",
        entries = listOf(
            NavEntry("Cadastro", "/admin/cadastro", "entrada"),
            NavEntry("Tokens", "/admin/tokens", "chave"),
            NavEntry("Tokens de cliente", "/admin/tokens-clientes", "app")
        )
    )
)

// ---------------------------------------------------------------------------
// Overview: only numbers; each one has a screen with the detail
// ---------------------------------------------------------------------------

private class OverviewData(
    val accounts: Int,
    val disabled: Int,
    val devices: Int,
    val activeStreams: Int,
    val activeUserTokens: Int,
    val activeClientTokens: Int,
    val notes: Int,
    val trashed: Int,
    val events: Int,
    val categories: Int,
    val records: Int,
    val blobs: Int,
    val blobBytes: Long,
    val collections: Int
)

private fun overviewScreen(database: Database): String {
    val data = runCatching {
        database.read { connection ->
            OverviewData(
                accounts = connection.query("SELECT COUNT(*) FROM users") { it.getInt(1) } ?: 0,
                disabled = connection.query("SELECT COUNT(*) FROM users WHERE disabled = 1") {
                    it.getInt(1)
                } ?: 0,
                devices = connection.query("SELECT COUNT(*) FROM devices") { it.getInt(1) } ?: 0,
                activeStreams = connection.query(
                    "SELECT COUNT(*) FROM app_streams WHERE deleted = 0"
                ) { it.getInt(1) } ?: 0,
                activeUserTokens = connection.query(
                    "SELECT COUNT(*) FROM user_tokens WHERE revoked = 0"
                ) { it.getInt(1) } ?: 0,
                activeClientTokens = connection.query(
                    "SELECT COUNT(*) FROM tokens WHERE revoked = 0"
                ) { it.getInt(1) } ?: 0,
                notes = connection.query("SELECT COUNT(*) FROM notes WHERE is_trashed = 0") {
                    it.getInt(1)
                } ?: 0,
                trashed = connection.query("SELECT COUNT(*) FROM notes WHERE is_trashed = 1") {
                    it.getInt(1)
                } ?: 0,
                events = connection.query("SELECT COUNT(*) FROM agenda_events") { it.getInt(1) } ?: 0,
                categories = connection.query("SELECT COUNT(*) FROM categories") { it.getInt(1) } ?: 0,
                records = connection.query("SELECT COUNT(*) FROM records") { it.getInt(1) } ?: 0,
                blobs = connection.query("SELECT COUNT(*) FROM blobs WHERE deleted = 0") {
                    it.getInt(1)
                } ?: 0,
                blobBytes = connection.query(
                    "SELECT COALESCE(SUM(size), 0) FROM blobs WHERE deleted = 0"
                ) { it.getLong(1) } ?: 0L,
                collections = connection.query(
                    "SELECT COUNT(*) FROM (SELECT DISTINCT namespace, collection FROM records)"
                ) { it.getInt(1) } ?: 0
            )
        }
    }.getOrElse { error ->
        return """<p class="aviso erro">Erro ao ler o banco: ${escapeHtml(
            error.message ?: "erro desconhecido"
        )}</p>"""
    }

    return numbers(
        listOf(
            Triple("Contas", data.accounts.toString(), "${data.disabled} desativada(s)"),
            Triple("Dispositivos", data.devices.toString(), "já chamaram o servidor"),
            Triple("Streams de app", data.activeStreams.toString(), "snapshots ativos"),
            Triple(
                "Tokens ativos",
                (data.activeUserTokens + data.activeClientTokens).toString(),
                "${data.activeUserTokens} de conta · ${data.activeClientTokens} de cliente"
            )
        )
    ) +
        block(
            title = "Conteúdo das ferramentas",
            subtitle = "Notas e agenda do caminho legado.",
            body = numbers(
                listOf(
                    Triple("Notas", data.notes.toString(), "${data.trashed} na lixeira"),
                    Triple("Eventos", data.events.toString(), "na agenda"),
                    Triple("Categorias", data.categories.toString(), "na agenda")
                )
            )
        ) +
        block(
            title = "Armazenamento universal",
            subtitle = "Coleções e arquivos que os apps criaram.",
            body = numbers(
                listOf(
                    Triple("Coleções", data.collections.toString(), "namespace + coleção"),
                    Triple("Registros", data.records.toString(), "documentos"),
                    Triple("Arquivos", data.blobs.toString(), formatBytes(data.blobBytes))
                )
            )
        )
}

// ---------------------------------------------------------------------------
// Session
// ---------------------------------------------------------------------------

private suspend fun notFound(call: ApplicationCall) {
    call.respond(HttpStatusCode.NotFound, ErrorResponse("not found"))
}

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
    // nothing about which half was wrong. The challenge is sent so `curl -u`
    // keeps working; a browser that reached the form never sees it.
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
        // The console only posts from its own pages; a strict cookie is what
        // keeps a third-party page from riding the session.
        append("; SameSite=Strict")
        if (call.isHttps()) append("; Secure")
    }

private fun clearSessionCookie(call: ApplicationCall): String = buildString {
    append(SESSION_COOKIE).append('=')
    append("; Path=/admin; Max-Age=0; HttpOnly; SameSite=Strict")
    if (call.isHttps()) append("; Secure")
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

private fun decodeBasic(value: String): Pair<String, String>? = runCatching {
    val decoded = String(Base64.getDecoder().decode(value))
    val separator = decoded.indexOf(':')
    if (separator < 0) null else decoded.substring(0, separator) to decoded.substring(separator + 1)
}.getOrNull()

// ---------------------------------------------------------------------------
// Login and error pages
// ---------------------------------------------------------------------------

private fun adminLoginPage(
    config: Config,
    error: String?,
    typedUser: String = "",
    justLeft: Boolean = false
): String {
    val errorHtml = error?.let {
        """<p class="aviso erro" role="alert">${escapeHtml(it)}</p>"""
    }.orEmpty()
    val leftHtml = if (justLeft) {
        """<p class="aviso" role="status">Você saiu do painel. Feche o navegador se
        estiver em uma máquina compartilhada.</p>"""
    } else {
        ""
    }
    return htmlPage(
        title = "Entrar · Atena Hub Admin",
        body = """
            ${siteHeader(config, null, signupOpen = false, showAdmin = false, primaryCta = false)}
            <main id="conteudo" class="entrada-tela">
              <div class="entrada-cartao">
                <h1>Painel do administrador</h1>
                <p class="descricao">Use a credencial do operador deste servidor.</p>
                $leftHtml
                $errorHtml
                <form method="post" action="/admin/login" class="formulario">
                  <div class="campo">
                    <label for="username">Usuário</label>
                    <input id="username" type="text" name="username"
                           value="${escapeHtml(typedUser)}" autocomplete="username"
                           spellcheck="false" required autofocus>
                  </div>
                  <div class="campo">
                    <label for="password">Senha</label>
                    <input id="password" type="password" name="password"
                           autocomplete="current-password" required>
                  </div>
                  <button type="submit" class="botao principal largo">Entrar</button>
                </form>
                <p class="nota">Não é uma conta do banco: a credencial vem de
                <code>ADMIN_USER</code> e <code>ADMIN_PASSWORD</code> no ambiente do
                servidor. Mudar as duas encerra as sessões abertas.</p>
              </div>
            </main>
            ${siteFooter(config)}
        """.trimIndent()
    )
}

private fun databaseErrorPage(error: Throwable): String = htmlPage(
    title = "Erro no banco · Atena Hub Admin",
    body = """
        <main id="conteudo" class="entrada-tela">
          <div class="entrada-cartao">
            <h1>Erro ao ler o banco</h1>
            <p class="aviso erro">${escapeHtml(error.message ?: "erro desconhecido")}</p>
            <p><a class="botao fantasma" href="/admin">Voltar ao painel</a></p>
          </div>
        </main>
    """.trimIndent()
)

/**
 * `appStreamService.all()` has no owner because a client never needs one. The
 * operator does: an app stream belongs to an account, and that is the first
 * thing they look for when a sync goes wrong.
 */
private class OwnedStream(
    val username: String,
    val appId: String,
    val atenaId: String,
    val contract: String,
    val revision: Long,
    val sizeBytes: Long,
    val updatedAt: Long,
    val deleted: Boolean
)

private fun ownedStreams(database: Database): List<OwnedStream> =
    database.read { connection ->
        connection.queryList(
            """
            SELECT u.username, s.app_id, s.atena_id, s.contract, s.revision, s.size,
                   s.updated_at, s.deleted
            FROM app_streams s
            JOIN users u ON u.id = s.user_id
            ORDER BY s.updated_at DESC
            LIMIT 200
            """.trimIndent()
        ) {
            OwnedStream(
                username = it.getString(1),
                appId = it.getString(2),
                atenaId = it.getString(3),
                contract = it.getString(4),
                revision = it.getLong(5),
                sizeBytes = it.getLong(6),
                updatedAt = it.getLong(7),
                deleted = it.getInt(8) != 0
            )
        }
    }
