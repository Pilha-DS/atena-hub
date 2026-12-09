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

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.request.receiveParameters
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("AtenaHubHome")

/**
 * The public site: one page per subject.
 *
 * The landing page used to carry every subject at once — how it works, the
 * tools, the connection steps, the protocol, the project. Now each of those is
 * its own page with its own title, which is the same "one destination per
 * screen" rule the desktop apps follow. The home keeps only what a visitor
 * needs to decide whether to continue.
 *
 * Server-rendered HTML, no JavaScript, no external asset: the server may be the
 * only thing a device can reach, so a CDN is not an option.
 *
 * The public pages show aggregates only: counts, never a device name, an
 * address or a token.
 */
fun Route.homeRoutes(config: Config, database: Database) {

    get("/") {
        call.respondHtml(homePage(config, database))
    }

    get("/como-funciona") {
        call.respondHtml(howItWorksPage(config, database.signupOpen()))
    }

    get("/ferramentas") {
        call.respondHtml(toolsPage(config, database.signupOpen()))
    }

    get("/conectar") {
        call.respondHtml(connectPage(config, database.signupOpen()))
    }

    get("/protocolo") {
        call.respondHtml(protocolPage(config, database.signupOpen()))
    }

    get("/sobre") {
        call.respondHtml(aboutPage(config, database.signupOpen()))
    }

    /**
     * Account form. The JSON route (`POST /api/v1/auth/register`) stays the
     * contract for clients; this is the same flow for a person with a browser,
     * sharing the same mode check and the same throttle.
     */
    get("/signup") {
        if (!database.signupOpen()) {
            call.respondHtml(signupClosedPage(config), HttpStatusCode.Forbidden)
            return@get
        }
        call.respondHtml(signupFormPage(config, null, emptyMap()), HttpStatusCode.OK)
    }

    post("/signup") {
        if (!database.signupOpen()) {
            call.respondHtml(signupClosedPage(config), HttpStatusCode.Forbidden)
            return@post
        }
        val form = call.receiveParameters()
        val username = form["username"].orEmpty().trim()
        val password = form["password"].orEmpty()
        val label = form["label"].orEmpty().trim().take(64)
        val typed = mapOf("username" to username, "label" to label)

        val key = "signup:${call.clientHost()}"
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

        log.info("new account \"{}\" from {}", user.username, call.clientHost())
        call.respondHtml(signupDonePage(config, user.username, created.secret), HttpStatusCode.OK)
    }
}

/** The validator speaks English for the JSON clients; the page speaks pt-BR. */
private fun signupProblemInPortuguese(problem: String, config: Config): String =
    when {
        problem.startsWith("username must") ->
            "O usuário precisa ter de 2 a 32 caracteres: letras, números, ponto, hífen ou sublinhado."
        problem.startsWith("password must") ->
            "A senha precisa ter pelo menos ${config.passwordMin} caracteres."
        else -> problem
    }

/** Where apps find this hub; the public URL wins when the admin set it. */
private fun serverUrl(config: Config): String =
    config.publicUrl?.trimEnd('/') ?: "http://<esta-máquina>:${config.port}"

// ---------------------------------------------------------------------------
// Home
// ---------------------------------------------------------------------------

private class HubTotals(
    val notes: Int = 0,
    val streams: Int = 0,
    val devices: Int = 0,
    val accounts: Int = 0
)

/**
 * The landing page: what this server is, and two ways to continue. Everything
 * else lives on its own page, linked from here and from the header.
 */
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

    val actions = buildString {
        append("""<a class="botao principal" href="/conectar">Configurar um app</a>""")
        append("""<a class="botao fantasma" href="/como-funciona">Como funciona</a>""")
    }

    val content = """
        <section class="site-secao">
          <div class="site-corpo">
            <p class="sitio-linha"><span class="ponto" aria-hidden="true"></span>
              no ar · v${escapeHtml(BuildInfo.VERSION)} · ${totals.devices} aparelho(s)</p>
            <h1>Seus dados em todos os aparelhos.<br>Sem nuvem de terceiros.</h1>
            <p class="descricao">Este servidor é o ponto de encontro das ferramentas
            Atena. As notas e os eventos vivem primeiro no aparelho; o hub só ajuda a
            convergir — e, na mesma rede, nem é necessário.</p>
            <div class="acoes">$actions</div>
          </div>
        </section>

        <section class="site-secao">
          <div class="site-corpo">
            <div class="grade">
              ${featureCard("local", "Local-first de verdade",
                  "A nota nasce no banco do aparelho. Sem servidor, o app continua abrindo e gravando.")}
              ${featureCard("sincronizar", "Convergência sem conflito",
                  "Um snapshot por app e por conta; vence o mais recente, com desempate estável.")}
              ${featureCard("escudo", "Rede local primeiro",
                  "Os aparelhos falam direto na LAN. O hub é a ponte para quando não há caminho local.")}
            </div>
            <div class="acoes">
              <a class="botao texto pequeno" href="/ferramentas">
                <span>Ver as ferramentas</span>${icon("abrir", 14)}
              </a>
            </div>
          </div>
        </section>
    """.trimIndent()

    return publicPage(config, null, "Início", content, signupOpen = database.signupOpen(), primaryCta = false)
}

private fun featureCard(iconName: String, title: String, text: String): String = """
    <article class="cartao">
      <div class="cartao-icone">${icon(iconName, 20)}</div>
      <h2>${escapeHtml(title)}</h2>
      <p>${escapeHtml(text)}</p>
    </article>
""".trimIndent()

// ---------------------------------------------------------------------------
// One page per subject
// ---------------------------------------------------------------------------

private fun howItWorksPage(config: Config, signupOpen: Boolean): String {
    val content = """
        <section class="site-secao">
          <div class="site-corpo estreito">
            <a class="voltar" href="/">${icon("voltar", 14)}<span>Início</span></a>
            <header class="site-cabecalho">
              <h1>Como funciona</h1>
              <p>Três ideias. Nenhuma depende de JavaScript no navegador ou de um
              serviço de fora.</p>
            </header>
            <ul class="lista-limpa">
              <li>
                <strong>Local-first de verdade</strong><br>
                A nota nasce e vive no banco do aparelho. Se o servidor estiver
                desligado, o app continua funcionando — nada fica esperando a nuvem
                para abrir.
              </li>
              <li>
                <strong>Convergência sem conflito</strong><br>
                Cada stream é um snapshot opaco com relógio próprio. Vence o mais
                recente e, no empate, o identificador do aparelho — a mesma regra em
                todo lugar, então duas réplicas nunca ficam se corrigindo para sempre.
              </li>
              <li>
                <strong>Rede local primeiro</strong><br>
                Na mesma rede, os aparelhos falam direto (ou pelo hotspot privado). O
                hub é a ponte para quando não há caminho local, nunca o caminho mais
                rápido por padrão.
              </li>
              <li>
                <strong>Exclusão com lápide</strong><br>
                Apagar também é um fato que precisa convergir. A remoção viaja como
                uma lápide datada, não como ausência de dado.
              </li>
            </ul>
            <div class="acoes">
              <a class="botao fantasma" href="/protocolo">Ver o protocolo</a>
              <a class="botao texto" href="/conectar">Conectar um app</a>
            </div>
          </div>
        </section>
    """.trimIndent()
    return publicPage(config, "como-funciona", "Como funciona", content, signupOpen)
}

private fun toolsPage(config: Config, signupOpen: Boolean): String {
    val cards = Tools.all.joinToString("") { tool ->
        """
        <article class="cartao">
          <div class="cartao-icone">${icon("app", 20)}</div>
          <h2>${escapeHtml(tool.name)}</h2>
          <p>${escapeHtml(tool.description)}</p>
          ${badge(tool.id)} ${badge("v${tool.version}")}
        </article>
        """.trimIndent()
    }
    val content = """
        <section class="site-secao">
          <div class="site-corpo">
            <a class="voltar" href="/">${icon("voltar", 14)}<span>Início</span></a>
            <header class="site-cabecalho">
              <h1>Ferramentas</h1>
              <p>Cada uma tem banco e interface próprios; o hub só guarda a réplica
              de quem pede.</p>
            </header>
            <div class="grade">$cards</div>
          </div>
        </section>
    """.trimIndent()
    return publicPage(config, "ferramentas", "Ferramentas", content, signupOpen)
}

private fun connectPage(config: Config, signupOpen: Boolean): String {
    val signupNote = if (signupOpen) {
        """<p class="aviso">O cadastro está aberto: qualquer pessoa cria a própria conta
        e recebe um token na hora em <a href="/signup">/signup</a>.</p>"""
    } else {
        """<p class="aviso">O cadastro está fechado. As contas são criadas pelo
        administrador${if (config.adminEnabled) " em <a href=\"/admin\">/admin</a>" else ""}.</p>"""
    }
    val content = """
        <section class="site-secao">
          <div class="site-corpo estreito">
            <a class="voltar" href="/">${icon("voltar", 14)}<span>Início</span></a>
            <header class="site-cabecalho">
              <h1>Conectar um app</h1>
              <p>No app, abra <em>Configurações → Sync</em> e informe os dois valores
              abaixo.</p>
            </header>

            <ol class="passos">
              <li><strong>Endereço</strong> — o servidor e a porta onde este hub responde.</li>
              <li><strong>Token</strong> — um por aparelho. Revogar um não afeta os outros.</li>
              <li><strong>Pronto</strong> — o app decide sozinho quando falar com o
              servidor e quando usar a rede local.</li>
            </ol>

            <div class="bloco-codigo">
              <span class="rotulo">Servidor</span>
              <code>${escapeHtml(serverUrl(config))}</code>
              <span class="rotulo">Token</span>
              <code>${if (signupOpen) {
                  "crie um em /conta/tokens depois de entrar"
              } else {
                  "entregue pelo administrador do hub"
              }}</code>
            </div>

            $signupNote

            <div class="acoes">
              <a class="botao fantasma" href="/entrar">Entrar na minha conta</a>
              <a class="botao texto" href="/ferramentas">Ver as ferramentas</a>
            </div>
          </div>
        </section>
    """.trimIndent()
    return publicPage(config, "conectar", "Conectar um app", content, signupOpen)
}

private fun protocolPage(config: Config, signupOpen: Boolean): String {
    val content = """
        <section class="site-secao">
          <div class="site-corpo estreito">
            <a class="voltar" href="/">${icon("voltar", 14)}<span>Início</span></a>
            <header class="site-cabecalho">
              <h1>Protocolo aberto</h1>
              <p>Um app novo não precisa de endpoint novo: o snapshot é opaco para o
              hub. O contrato completo está em <code>PROTOCOL.md</code>.</p>
            </header>

            <div class="bloco-codigo">
              <span class="rotulo">Atena Protocol v1</span>
              <code>GET  /api/v1/apps                      lista os streams da conta</code>
              <code>GET  /api/v1/apps/{app_id}/{atena_id}  snapshot atual (ETag/304)</code>
              <code>POST /api/v1/apps/{app_id}/{atena_id}  envia o snapshot</code>
              <code>PUT  /api/v1/apps/{app_id}/{atena_id}/blobs/{nome}  envia arquivo</code>
            </div>

            <p class="pequeno suave">Também disponíveis: <code>/health</code> para
            monitoramento, <code>/api/v1/presence</code> e <code>/api/v1/relay</code>
            para os aparelhos se encontrarem fora da LAN.</p>

            <div class="acoes">
              <a class="botao fantasma" href="https://github.com/Pilha-DS/Atena-Connections/blob/main/PROTOCOL.md">
                ${icon("abrir", 14)}<span>Ler o contrato completo</span>
              </a>
            </div>
          </div>
        </section>
    """.trimIndent()
    return publicPage(config, "protocolo", "Protocolo", content, signupOpen)
}

private fun aboutPage(config: Config, signupOpen: Boolean): String {
    val links = buildString {
        append("""<li><a href="https://github.com/Pilha-DS/atena-hub">Código do hub</a></li>""")
        append("""<li><a href="/protocolo">Protocolo v1</a></li>""")
        append("""<li><a href="/health">Estado do servidor</a></li>""")
    }
    val content = """
        <section class="site-secao">
          <div class="site-corpo estreito">
            <a class="voltar" href="/">${icon("voltar", 14)}<span>Início</span></a>
            <header class="site-cabecalho">
              <h1>Sobre o projeto</h1>
            </header>
            <p class="descricao">O Atena é um conjunto de aplicativos locais — notas,
            agenda, documentos — que compartilham o mesmo protocolo de sincronização.
            Cada um tem interface própria e continua útil sozinho; quando há mais de um
            aparelho, eles convergem por contrato, não por integração.</p>
            <p class="descricao">Este hub é software livre, sob a GPL-3.0, sem telemetria
            e sem dependência de serviços de terceiros. Notas criptografadas trafegam e
            ficam guardadas apenas como ciphertext.</p>
            <ul class="lista-limpa">$links</ul>
          </div>
        </section>
    """.trimIndent()
    return publicPage(config, "sobre", "Sobre", content, signupOpen)
}

// ---------------------------------------------------------------------------
// Signup pages (one subject each)
// ---------------------------------------------------------------------------

private fun signupFormPage(config: Config, error: String?, typed: Map<String, String>): String {
    val errorHtml = error?.let {
        """<p class="aviso erro" role="alert">${escapeHtml(it)}</p>"""
    }.orEmpty()
    val username = escapeHtml(typed["username"].orEmpty())
    val label = escapeHtml(typed["label"].orEmpty())

    val body = """
        ${siteHeader(config, null, signupOpen = false, primaryCta = false)}
        <main id="conteudo" class="entrada-tela">
          <div class="entrada-cartao">
            <h1>Criar conta</h1>
            <p class="descricao">A conta é sua neste servidor. O token que ela gera é o
            que cada aparelho usa para sincronizar.</p>
            $errorHtml
            <form method="post" action="/signup" class="formulario">
              <div class="campo">
                <label for="username">Usuário</label>
                <input id="username" type="text" name="username" value="$username" maxlength="32"
                       autocomplete="username" spellcheck="false" aria-describedby="username-hint"
                       required>
                <small id="username-hint">2 a 32 caracteres: letras, números, ponto, hífen ou sublinhado.</small>
              </div>
              <div class="campo">
                <label for="password">Senha</label>
                <input id="password" type="password" name="password" minlength="${config.passwordMin}"
                       autocomplete="new-password" aria-describedby="password-hint" required>
                <small id="password-hint">Mínimo de ${config.passwordMin} caracteres. O servidor
                guarda um hash PBKDF2, nunca a senha.</small>
              </div>
              <div class="campo">
                <label for="label">Nome do aparelho <em>(opcional)</em></label>
                <input id="label" type="text" name="label" value="$label" maxlength="64"
                       placeholder="notebook, celular…" aria-describedby="label-hint">
                <small id="label-hint">Aparece na lista de tokens, para você saber qual revogar.</small>
              </div>
              <button type="submit" class="botao principal largo">Criar conta</button>
            </form>
            <p class="nota">Já tem conta? <a href="/entrar">Entrar</a>.</p>
          </div>
        </main>
        ${siteFooter(config)}
    """.trimIndent()
    return htmlPage(title = "Criar conta · Atena Hub", body = body)
}

private fun signupDonePage(config: Config, username: String, secret: String): String {
    val body = """
        ${siteHeader(config, null, signupOpen = false, primaryCta = false)}
        <main id="conteudo" class="entrada-tela">
          <div class="entrada-cartao">
            <h1>Conta criada</h1>
            <p class="descricao">Bem-vindo, <strong>${escapeHtml(username)}</strong>.
            Guarde o token abaixo: ele é a chave deste aparelho.</p>
            <div class="segredo" role="group" aria-label="Token de acesso">
              <code>${escapeHtml(secret)}</code>
            </div>
            <p class="aviso atencao">O servidor guarda só o hash, então este valor não
            aparece de novo. Se perder, crie outro em <a href="/entrar">sua conta</a>.</p>
            <div class="bloco-codigo">
              <span class="rotulo">Servidor</span>
              <code>${escapeHtml(serverUrl(config))}</code>
              <span class="rotulo">Token</span>
              <code>o valor acima</code>
            </div>
            <div class="acoes">
              <a class="botao principal" href="/entrar">Entrar na minha conta</a>
            </div>
            <p class="nota">No app: <em>Configurações → Sync</em>. Um token por aparelho —
            revogar um não desliga os outros.</p>
          </div>
        </main>
        ${siteFooter(config)}
    """.trimIndent()
    return htmlPage(title = "Conta criada · Atena Hub", body = body)
}

private fun signupClosedPage(config: Config): String {
    val adminLink = if (config.adminEnabled) {
        """ Quem administra este hub liga o cadastro em
        <a href="/admin/cadastro">/admin/cadastro</a> ou cria a conta em
        <a href="/admin/contas">/admin/contas</a>."""
    } else {
        ""
    }
    val content = """
        <section class="site-secao">
          <div class="site-corpo estreito">
            <a class="voltar" href="/">${icon("voltar", 14)}<span>Início</span></a>
            <header class="site-cabecalho">
              <h1>Cadastro fechado</h1>
              <p>Este servidor não aceita cadastro público agora. Quem cria as contas
              é o administrador.</p>
            </header>
            <p class="pequeno suave">O cadastro público é um interruptor do
            administrador, não uma configuração do servidor: ele abre e fecha na
            hora.$adminLink</p>
            <div class="acoes">
              <a class="botao fantasma" href="/entrar">Já tenho conta</a>
            </div>
          </div>
        </section>
    """.trimIndent()
    return publicPage(config, null, "Cadastro fechado", content, signupOpen = false)
}
