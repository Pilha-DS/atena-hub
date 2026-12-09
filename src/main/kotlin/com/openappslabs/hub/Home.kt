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
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("AtenaHubHome")

/**
 * The public pages of the hub: the landing page and, when `ATENA_SIGNUP` is
 * `public`, the account form.
 *
 * Same rules as the admin screen: server-rendered HTML, no JavaScript and no
 * external asset — the server may be the only thing a device can reach, so a
 * CDN is not an option.
 *
 * The landing page is the only page that is not behind a token or a login, so
 * it shows aggregates only: counts, never a device name, an address or a token.
 */
fun Route.homeRoutes(config: Config, database: Database) {

    get("/") {
        call.respondHtml(homePage(config, database))
    }

    /**
     * Account form. The JSON route (`POST /api/v1/auth/register`) stays the
     * contract for clients; this is the same flow for a person with a browser,
     * sharing the same mode check and the same throttle.
     */
    get("/signup") {
        if (!signupOpen(config)) {
            call.respondHtml(signupClosedPage(config), HttpStatusCode.Forbidden)
            return@get
        }
        call.respondHtml(signupFormPage(config, null, emptyMap()), HttpStatusCode.OK)
    }

    post("/signup") {
        if (!signupOpen(config)) {
            call.respondHtml(signupClosedPage(config), HttpStatusCode.Forbidden)
            return@post
        }
        val form = call.receiveParameters()
        val username = form["username"].orEmpty().trim()
        val password = form["password"].orEmpty()
        val label = form["label"].orEmpty().trim().take(64)
        val typed = mapOf("username" to username, "label" to label)

        val key = "signup:${call.remoteHost()}"
        if (signupLimiter.hit(key)) {
            call.respondHtml(
                signupFormPage(config, "Muitas tentativas. Espere um minuto e tente de novo.", typed),
                HttpStatusCode.TooManyRequests
            )
            return@post
        }

        val problem = validateCredentials(username, password, config)
        if (problem != null) {
            call.respondHtml(
                signupFormPage(config, signupProblemInPortuguese(problem, config), typed),
                HttpStatusCode.BadRequest
            )
            return@post
        }

        val user = database.createUser(username, password)
        if (user == null) {
            call.respondHtml(
                signupFormPage(config, "Esse usuário já existe. Escolha outro.", typed),
                HttpStatusCode.Conflict
            )
            return@post
        }

        val created = database.createUserToken(user.id, label.ifBlank { "cadastro" })
        if (created?.secret == null) {
            log.warn("account \"{}\" created but the token could not be issued", user.username)
            call.respondHtml(
                signupFormPage(
                    config,
                    "A conta foi criada, mas o token falhou. Fale com o administrador.",
                    typed
                ),
                HttpStatusCode.InternalServerError
            )
            return@post
        }

        log.info("new account \"{}\" from {}", user.username, call.remoteHost())
        call.respondHtml(signupDonePage(config, user.username, created.secret), HttpStatusCode.OK)
    }
}

private fun signupOpen(config: Config): Boolean = config.signup == Config.SIGNUP_PUBLIC

/** The validator speaks English for the JSON clients; the page speaks pt-BR. */
private fun signupProblemInPortuguese(problem: String, config: Config): String =
    when {
        problem.startsWith("username must") ->
            "O usuário precisa ter de 2 a 32 caracteres: letras, números, ponto, hífen ou sublinhado."
        problem.startsWith("password must") ->
            "A senha precisa ter pelo menos ${config.passwordMin} caracteres."
        else -> problem
    }

// ---------------------------------------------------------------------------
// Landing page
// ---------------------------------------------------------------------------

private class HubTotals(
    val notes: Int = 0,
    val streams: Int = 0,
    val devices: Int = 0,
    val accounts: Int = 0
)

private fun homePage(config: Config, database: Database): String {
    val totals = runCatching {
        database.read { connection ->
            HubTotals(
                notes = connection.query("SELECT COUNT(*) FROM notes") { it.getInt(1) } ?: 0,
                streams = connection.query(
                    "SELECT COUNT(*) FROM app_streams WHERE deleted = 0"
                ) { it.getInt(1) } ?: 0,
                devices = database.devices(connection).size,
                accounts = connection.query("SELECT COUNT(*) FROM users") { it.getInt(1) } ?: 0
            )
        }
    }.getOrElse { HubTotals() }

    val serverUrl = config.publicUrl?.trimEnd('/')
        ?: "http://<esta-máquina>:${config.port}"
    val signupPublic = signupOpen(config)

    // Header actions: what this deployment actually offers. A button that
    // cannot work is worse than no button.
    val headerActions = buildString {
        if (signupPublic) {
            append("""<a class="btn btn-primary btn-sm" href="/signup">Criar conta</a>""")
        }
        if (config.adminEnabled) {
            append("""<a class="btn btn-ghost btn-sm hide-sm" href="/admin">Painel</a>""")
        }
    }

    val heroActions = buildString {
        if (signupPublic) {
            append("""<a class="btn btn-primary" href="/signup">Criar conta</a>""")
        } else {
            append("""<a class="btn btn-primary" href="#conectar">Configurar um app</a>""")
        }
        if (config.adminEnabled) {
            append("""<a class="btn btn-ghost" href="/admin">Painel do administrador</a>""")
        } else {
            append("""<a class="btn btn-ghost" href="#protocolo">Ver o protocolo</a>""")
        }
    }

    val toolCards = Tools.all.joinToString("") { tool ->
        val initial = tool.name.take(1).uppercase()
        """
        <article class="tool">
          <div class="tool-head">
            <span class="tool-badge" aria-hidden="true">${escapeHtml(initial)}</span>
            <div>
              <h3>${escapeHtml(tool.name)}</h3>
              <code class="tag">${escapeHtml(tool.id)}</code>
            </div>
            <span class="tag tag-version">v${escapeHtml(tool.version)}</span>
          </div>
          <p>${escapeHtml(tool.description)}</p>
        </article>
        """
    }

    val signupNote = if (signupPublic) {
        """<p class="note">O cadastro está <strong>aberto</strong>: qualquer pessoa cria
        a própria conta e recebe um token na hora.</p>"""
    } else {
        """<p class="note">O cadastro está <strong>fechado</strong> (${
            escapeHtml(config.signup)
        }). As contas são criadas pelo administrador${
            if (config.adminEnabled) """ em <a href="/admin">/admin</a>""" else ""
        }.</p>"""
    }

    return """
        <!doctype html>
        <html lang="pt-BR">
        <head>
          <meta charset="utf-8">
          <meta name="viewport" content="width=device-width, initial-scale=1">
          <meta name="description" content="Atena Hub: sincronização universal e
            local-first para as ferramentas do ecossistema Atena.">
          <meta name="color-scheme" content="dark">
          ${faviconLink()}
          <title>Atena Hub · sincronização local-first</title>
          <style>${atenaStyle()}</style>
        </head>
        <body>
          <a class="skip" href="#conteudo">Pular para o conteúdo</a>

          <header class="site-header">
            <div class="wrap header-inner">
              <a class="brand" href="/" aria-label="Atena Hub, início">
                ${brandMark()}
                <span class="brand-text">
                  <strong>Atena Hub</strong>
                  <span>sincronização local-first</span>
                </span>
              </a>
              <nav class="nav" aria-label="Seções">
                <a href="#como-funciona">Como funciona</a>
                <a href="#ferramentas">Ferramentas</a>
                <a href="#conectar">Conectar</a>
                <a href="#protocolo">Protocolo</a>
              </nav>
              <div class="header-actions">$headerActions</div>
            </div>
          </header>

          <main id="conteudo">
            <section class="hero">
              <div class="wrap">
                <p class="eyebrow"><span class="dot" aria-hidden="true"></span>
                  no ar · v${escapeHtml(BuildInfo.VERSION)}</p>
                <h1>Seus dados em todos os aparelhos.<br>
                  <span class="grad">Sem nuvem de terceiros.</span></h1>
                <p class="lead">Este servidor é o ponto de encontro das ferramentas
                Atena. As notas e os eventos vivem primeiro no aparelho; o hub só
                ajuda a convergir, e quando os aparelhos estão na mesma rede ele
                nem é necessário.</p>
                <div class="cta">$heroActions</div>
                <dl class="stats">
                  <div><dt>Notas</dt><dd>${totals.notes}</dd></div>
                  <div><dt>Streams</dt><dd>${totals.streams}</dd></div>
                  <div><dt>Dispositivos</dt><dd>${totals.devices}</dd></div>
                  <div><dt>Contas</dt><dd>${totals.accounts}</dd></div>
                </dl>
              </div>
            </section>

            <section id="como-funciona" class="section">
              <div class="wrap">
                <div class="section-head">
                  <h2>Como funciona</h2>
                  <p class="muted">Três ideias, nenhuma delas depende de JavaScript
                  no navegador ou de um serviço de fora.</p>
                </div>
                <div class="cards">
                  <article class="card">
                    <span class="card-icon" aria-hidden="true">⌂</span>
                    <h3>Local-first de verdade</h3>
                    <p>A nota nasce e vive no banco do aparelho. Se o servidor
                    estiver desligado, o app continua funcionando — nada fica
                    esperando a nuvem para abrir.</p>
                  </article>
                  <article class="card">
                    <span class="card-icon" aria-hidden="true">⇄</span>
                    <h3>Convergência sem conflito</h3>
                    <p>Cada stream é um snapshot opaco com relógio próprio. Vence o
                    mais recente e, no empate, o identificador do aparelho — a mesma
                    regra em todo lugar, então duas réplicas nunca ficam se
                    corrigindo para sempre.</p>
                  </article>
                  <article class="card">
                    <span class="card-icon" aria-hidden="true">◎</span>
                    <h3>Rede local primeiro</h3>
                    <p>Na mesma rede, os aparelhos falam direto (ou pelo hotspot
                    privado). O hub é a ponte para quando não há caminho local,
                    nunca o caminho mais rápido por padrão.</p>
                  </article>
                </div>
              </div>
            </section>

            <section id="ferramentas" class="section">
              <div class="wrap">
                <div class="section-head">
                  <h2>Ferramentas</h2>
                  <p class="muted">Cada uma tem banco e interface próprios; o hub só
                  guarda a réplica de quem pede.</p>
                </div>
                <div class="tools">$toolCards</div>
              </div>
            </section>

            <section id="conectar" class="section">
              <div class="wrap">
                <div class="section-head">
                  <h2>Conectar um aplicativo</h2>
                  <p class="muted">No app, abra <em>Configurações → Sync</em>.</p>
                </div>
                <div class="split">
                  <ol class="steps">
                    <li><strong>Endereço</strong> — o servidor e a porta onde este hub
                    responde.</li>
                    <li><strong>Token</strong> — um por aparelho. Revogar um não afeta
                    os outros.</li>
                    <li><strong>Pronto</strong> — o app decide sozinho quando falar
                    com o servidor e quando usar a rede local.</li>
                  </ol>
                  <div class="code">
                    <span class="code-label">Servidor</span>
                    <code>${escapeHtml(serverUrl)}</code>
                    <span class="code-label">Token</span>
                    <code class="secret-hint">impresso no log na inicialização · novos em /admin</code>
                  </div>
                </div>
                $signupNote
              </div>
            </section>

            <section id="protocolo" class="section">
              <div class="wrap">
                <div class="section-head">
                  <h2>Protocolo aberto</h2>
                  <p class="muted">Um app novo não precisa de endpoint novo: o
                  snapshot é opaco para o hub. O contrato completo está em
                  <code>PROTOCOL.md</code>.</p>
                </div>
                <div class="code code-block">
                  <span class="code-label">Atena Protocol v1</span>
                  <code>GET  /api/v1/apps                      lista os streams da conta</code>
                  <code>GET  /api/v1/apps/{app_id}/{atena_id}  snapshot atual (ETag/304)</code>
                  <code>POST /api/v1/apps/{app_id}/{atena_id}  envia o snapshot</code>
                  <code>PUT  /api/v1/apps/{app_id}/{atena_id}/blobs/{nome}  envia arquivo</code>
                </div>
                <p class="muted small">Também disponíveis: <code>/health</code> para
                monitoramento, <code>/api/v1/presence</code> e
                <code>/api/v1/relay</code> para os aparelhos se encontrarem fora da
                LAN.</p>
              </div>
            </section>

            <section id="sobre" class="section">
              <div class="wrap">
                <div class="section-head">
                  <h2>Sobre o projeto</h2>
                </div>
                <div class="about">
                  <p>O Atena é um conjunto de aplicativos locais — notas, agenda,
                  documentos — que compartilham o mesmo protocolo de sincronização.
                  Cada um tem interface própria e continua útil sozinho; quando há
                  mais de um aparelho, eles convergem por contrato, não por
                  integração.</p>
                  <p>Este hub é software livre, sob a GPL-3.0, sem telemetria e sem
                  dependência de serviços de terceiros. Notas criptografadas
                  trafegam e ficam guardadas apenas como ciphertext.</p>
                  <ul class="links">
                    <li><a href="https://github.com/Pilha-DS/atena-hub">Código do hub</a></li>
                    <li><a href="https://github.com/Pilha-DS/Atena-Connections/blob/main/PROTOCOL.md">Protocolo v1</a></li>
                    <li><a href="/health">Estado do servidor</a></li>
                  </ul>
                </div>
              </div>
            </section>
          </main>

          <footer class="site-footer">
            <div class="wrap footer-inner">
              <div class="footer-brand">
                ${brandMark()}
                <div>
                  <strong>Atena Hub</strong>
                  <span>v${escapeHtml(BuildInfo.VERSION)} · GPL-3.0 · Open Apps Labs</span>
                </div>
              </div>
              <ul class="footer-links">
                ${if (config.adminEnabled) """<li><a href="/admin">Painel</a></li>""" else ""}
                ${if (signupPublic) """<li><a href="/signup">Criar conta</a></li>""" else ""}
                <li><a href="/health">Status</a></li>
                <li><a href="#conteudo">Voltar ao topo</a></li>
              </ul>
            </div>
          </footer>
        </body>
        </html>
    """.trimIndent()
}

// ---------------------------------------------------------------------------
// Signup pages
// ---------------------------------------------------------------------------

private fun signupFormPage(config: Config, error: String?, typed: Map<String, String>): String {
    val errorHtml = error?.let {
        """<p class="form-error" role="alert">${escapeHtml(it)}</p>"""
    }.orEmpty()
    val username = escapeHtml(typed["username"].orEmpty())
    val label = escapeHtml(typed["label"].orEmpty())

    return """
        <!doctype html>
        <html lang="pt-BR">
        <head>
          <meta charset="utf-8">
          <meta name="viewport" content="width=device-width, initial-scale=1">
          <meta name="color-scheme" content="dark">
          ${faviconLink()}
          <title>Criar conta · Atena Hub</title>
          <style>${atenaStyle()}</style>
        </head>
        <body>
          ${simpleHeader()}
          <main id="conteudo" class="wrap narrow">
            <h1 class="page-title">Criar conta</h1>
            <p class="lead">A conta é sua neste servidor. O token que ela gera é o
            que cada aparelho usa para sincronizar.</p>
            $errorHtml
            <form method="post" action="/signup" class="form">
              <div class="field">
                <label for="username">Usuário</label>
                <input id="username" type="text" name="username" value="$username" maxlength="32"
                       autocomplete="username" spellcheck="false" aria-describedby="username-hint"
                       required>
                <small id="username-hint">2 a 32 caracteres: letras, números, ponto, hífen ou sublinhado.</small>
              </div>
              <div class="field">
                <label for="password">Senha</label>
                <input id="password" type="password" name="password" minlength="${config.passwordMin}"
                       autocomplete="new-password" aria-describedby="password-hint" required>
                <small id="password-hint">Mínimo de ${config.passwordMin} caracteres. O servidor
                guarda um hash PBKDF2, nunca a senha.</small>
              </div>
              <div class="field">
                <label for="label">Nome do aparelho <em>(opcional)</em></label>
                <input id="label" type="text" name="label" value="$label" maxlength="64"
                       placeholder="notebook, celular…" aria-describedby="label-hint">
                <small id="label-hint">Aparece na lista de tokens, para você saber qual revogar.</small>
              </div>
              <button type="submit" class="btn btn-primary btn-block">Criar conta</button>
            </form>
            <p class="muted small">Já tem conta? Peça o token nos
            <em>Configurações → Sync</em> do app, ou faça login por
            <code>POST /api/v1/auth/login</code>.</p>
          </main>
          ${simpleFooter()}
        </body>
        </html>
    """.trimIndent()
}

private fun signupDonePage(config: Config, username: String, secret: String): String = """
    <!doctype html>
    <html lang="pt-BR">
    <head>
      <meta charset="utf-8">
      <meta name="viewport" content="width=device-width, initial-scale=1">
      <meta name="color-scheme" content="dark">
      ${faviconLink()}
      <title>Conta criada · Atena Hub</title>
      <style>${atenaStyle()}</style>
    </head>
    <body>
      ${simpleHeader()}
      <main id="conteudo" class="wrap narrow">
        <h1 class="page-title">Conta criada</h1>
        <p class="lead">Bem-vindo, <strong>${escapeHtml(username)}</strong>. Este é o
        seu token de aparelho:</p>
        <div class="secret" role="group" aria-label="Token de acesso">
          <code>${escapeHtml(secret)}</code>
        </div>
        <p class="form-error" role="alert">
          Guarde agora: o servidor só guarda o hash, então o token não pode ser
          mostrado de novo. Se perder, crie outro em <code>/admin</code>.
        </p>
        <h2 class="small-title">Onde colar</h2>
        <div class="code">
          <span class="code-label">Servidor</span>
          <code>${escapeHtml(config.publicUrl?.trimEnd('/') ?: "http://<esta-máquina>:${config.port}")}</code>
          <span class="code-label">Token</span>
          <code class="secret-hint">o valor acima</code>
        </div>
        <p class="muted small">No app: <em>Configurações → Sync</em>. Repita com um
        token novo para cada aparelho — assim revogar um não desliga os outros.</p>
        <p><a class="btn btn-ghost" href="/">Voltar ao início</a></p>
      </main>
      ${simpleFooter()}
    </body>
    </html>
""".trimIndent()

private fun signupClosedPage(config: Config): String = """
    <!doctype html>
    <html lang="pt-BR">
    <head>
      <meta charset="utf-8">
      <meta name="viewport" content="width=device-width, initial-scale=1">
      <meta name="color-scheme" content="dark">
      ${faviconLink()}
      <title>Cadastro fechado · Atena Hub</title>
      <style>${atenaStyle()}</style>
    </head>
    <body>
      ${simpleHeader()}
      <main id="conteudo" class="wrap narrow">
        <h1 class="page-title">Cadastro fechado</h1>
        <p class="lead">Este servidor não aceita cadastro público. Quem cria as
        contas é o administrador.</p>
        <p class="muted">Se você administra este hub, ligue o cadastro aberto com
        <code>ATENA_SIGNUP=public</code> e reinicie o container.${
            if (config.adminEnabled) """ Ou crie a conta agora em <a href="/admin">/admin</a>.""" else ""
        }</p>
        <p><a class="btn btn-ghost" href="/">Voltar ao início</a></p>
      </main>
      ${simpleFooter()}
    </body>
    </html>
""".trimIndent()

// ---------------------------------------------------------------------------
// Shared pieces
// ---------------------------------------------------------------------------

private fun simpleHeader(): String = """
    <header class="site-header">
      <div class="wrap header-inner">
        <a class="brand" href="/" aria-label="Atena Hub, início">
          ${brandMark()}
          <span class="brand-text">
            <strong>Atena Hub</strong>
            <span>sincronização local-first</span>
          </span>
        </a>
        <div class="header-actions">
          <a class="btn btn-ghost btn-sm" href="/">Início</a>
        </div>
      </div>
    </header>
""".trimIndent()

private fun simpleFooter(): String = """
    <footer class="site-footer">
      <div class="wrap footer-inner">
        <span class="muted small">Atena Hub v${escapeHtml(BuildInfo.VERSION)} · GPL-3.0</span>
        <ul class="footer-links">
          <li><a href="/health">Status</a></li>
          <li><a href="/">Início</a></li>
        </ul>
      </div>
    </footer>
""".trimIndent()

private suspend fun ApplicationCall.respondHtml(html: String, status: HttpStatusCode = HttpStatusCode.OK) {
    // The signup flow renders a token; a proxy must never keep that.
    response.header(HttpHeaders.CacheControl, "no-store")
    respondText(html, ContentType.Text.Html, status)
}

private fun ApplicationCall.remoteHost(): String = runCatching {
    request.origin.remoteHost
}.getOrDefault("")
