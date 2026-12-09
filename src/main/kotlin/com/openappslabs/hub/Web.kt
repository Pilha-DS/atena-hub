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
import io.ktor.server.plugins.origin
import io.ktor.server.response.header
import io.ktor.server.response.respondText

/**
 * The HTML skeleton and the pieces every page repeats.
 *
 * Two layouts, one stylesheet ([atenaStyle]):
 *
 *  - [publicPage]: the site, one subject per page, one narrow column.
 *  - [appPage]: the signed-in shell, a sidebar with one destination per screen.
 *
 * A screen is built from [block] (one card, one subject) and [numbers] (a few
 * totals). If a page needs a second subject, it becomes a second screen — that
 * is the rule the ecosystem follows, and the reason the sidebar exists.
 */

internal data class NavEntry(
    val label: String,
    val href: String,
    val icon: String,
    /** Right-aligned count, for destinations where the number is the point. */
    val count: Int? = null
)

internal data class NavGroup(val title: String? = null, val entries: List<NavEntry>)

/** A whole page: head, one stylesheet, no external request. */
internal fun htmlPage(
    title: String,
    body: String,
    description: String? = null
): String = """
    <!doctype html>
    <html lang="pt-BR">
    <head>
      <meta charset="utf-8">
      <meta name="viewport" content="width=device-width, initial-scale=1">
      <meta name="color-scheme" content="dark">
      <meta name="robots" content="noindex">
      ${description?.let { """<meta name="description" content="${escapeHtml(it)}">""" }.orEmpty()}
      ${faviconLink()}
      <title>${escapeHtml(title)}</title>
      <style>${atenaStyle()}</style>
    </head>
    <body>
      <a class="pular" href="#conteudo">Pular para o conteúdo</a>
      $body
    </body>
    </html>
""".trimIndent()

// ---------------------------------------------------------------------------
// Public site
// ---------------------------------------------------------------------------

/** Public destinations, in reading order. `id` is what `aria-current` matches. */
private val siteNav = listOf(
    "como-funciona" to "Como funciona",
    "ferramentas" to "Ferramentas",
    "conectar" to "Conectar",
    "protocolo" to "Protocolo",
    "sobre" to "Sobre"
)

internal fun siteHeader(
    config: Config,
    active: String?,
    signupOpen: Boolean,
    showAdmin: Boolean = true,
    primaryCta: Boolean = true
): String {
    val nav = siteNav.joinToString("") { (id, label) ->
        val current = if (id == active) """ aria-current="page"""" else ""
        """<a href="/$id"$current>$label</a>"""
    }
    val actions = buildString {
        if (showAdmin && config.adminEnabled) {
            append("""<a class="botao texto pequeno oculta-celular" href="/admin">Painel</a>""")
        }
        append("""<a class="botao fantasma pequeno" href="/entrar">Entrar</a>""")
        if (signupOpen) {
            // One amber fill per screen: when the page itself has a primary
            // action, the header keeps this as an outline.
            val style = if (primaryCta) "principal" else "fantasma"
            append("""<a class="botao $style pequeno" href="/signup">Criar conta</a>""")
        }
    }
    return """
        <header class="site-topo">
          <div class="site-topo-inner">
            <a class="marca-link" href="/" aria-label="Atena Hub, início">
              ${brandMark()}
              <span class="marca-texto">
                <strong>Atena Hub</strong>
                <span>sincronização local-first</span>
              </span>
            </a>
            <nav class="site-nav" aria-label="Seções do site">$nav</nav>
            <div class="site-acoes">$actions</div>
          </div>
        </header>
    """.trimIndent()
}

internal fun siteFooter(config: Config): String = """
    <footer class="site-rodape">
      <div class="site-rodape-inner">
        <span>Atena Hub v${escapeHtml(BuildInfo.VERSION)} · GPL-3.0 · Open Apps Labs</span>
        <nav aria-label="Rodapé">
          ${if (config.adminEnabled) """<a href="/admin">Painel</a>""" else ""}
          <a href="/entrar">Entrar</a>
          <a href="/protocolo">Protocolo</a>
          <a href="/health">Status</a>
        </nav>
      </div>
    </footer>
""".trimIndent()

/**
 * A public page: header, one narrow column, footer.
 *
 * [content] is the whole body of the subject — never a stack of unrelated
 * sections; the header explains the page and the footer closes it.
 */
internal fun publicPage(
    config: Config,
    active: String?,
    title: String,
    content: String,
    signupOpen: Boolean,
    primaryCta: Boolean = true
): String = htmlPage(
    title = "$title · Atena Hub",
    description = "Atena Hub: sincronização universal e local-first para as " +
        "ferramentas do ecossistema Atena.",
    body = """
        ${siteHeader(config, active, signupOpen, primaryCta = primaryCta)}
        <main id="conteudo">
          $content
        </main>
        ${siteFooter(config)}
    """.trimIndent()
)

// ---------------------------------------------------------------------------
// Signed-in shell
// ---------------------------------------------------------------------------

/** One sidebar item; `active` turns it into the lit destination. */
private fun sidebarItem(entry: NavEntry, active: String): String {
    val current = if (entry.href == active) """ aria-current="page"""" else ""
    val count = entry.count?.let { """<span class="contagem">$it</span>""" }.orEmpty()
    return """<a class="nav-item" href="${entry.href}"$current>${icon(entry.icon)
        }<span>${escapeHtml(entry.label)}</span>$count</a>"""
}

private fun sidebar(
    nav: List<NavGroup>,
    active: String,
    user: String,
    subtitle: String,
    logout: String
): String {
    val items = nav.joinToString("") { group ->
        val title = group.title?.let { """<p class="nav-grupo">${escapeHtml(it)}</p>""" }.orEmpty()
        title + group.entries.joinToString("") { sidebarItem(it, active) }
    }
    return """
        <aside class="barra-lateral">
          <a class="marca-link" href="/" aria-label="Atena Hub, início">
            ${brandMark()}
            <span class="marca-texto">
              <strong>Atena Hub</strong>
              <span>${escapeHtml(subtitle)}</span>
            </span>
          </a>
          <nav class="nav-lateral" aria-label="Seções">$items</nav>
          <div class="lateral-rodape">
            <div class="lateral-usuario">
              <strong>${escapeHtml(user)}</strong>
              <span>${escapeHtml(subtitle)}</span>
            </div>
            <a class="nav-item" href="$logout">${icon("sair")}<span>Sair</span></a>
          </div>
        </aside>
    """.trimIndent()
}

/** The same destinations in one row, for a phone. */
private fun mobileBar(
    nav: List<NavGroup>,
    active: String,
    actions: String,
    user: String
): String {
    val entries = nav.flatMap { it.entries }
    val items = entries.joinToString("") { entry ->
        val current = if (entry.href == active) """ aria-current="page"""" else ""
        """<a href="${entry.href}"$current>${icon(entry.icon, 14)
            }<span>${escapeHtml(entry.label)}</span></a>"""
    }
    return """
        <div class="barra-topo-movel">
          <div class="barra-topo-linha">
            <a class="marca-link" href="/" aria-label="Atena Hub, início">
              ${brandMark()}
              <span class="marca-texto"><strong>Atena Hub</strong><span>${escapeHtml(user)}</span></span>
            </a>
            <div class="pagina-acoes">$actions</div>
          </div>
          <nav class="nav-movel" aria-label="Seções">$items</nav>
        </div>
    """.trimIndent()
}

/**
 * A screen of the signed-in area.
 *
 * [content] is one subject. The header carries the page name, a one-line
 * explanation and at most a couple of actions; everything else is below it,
 * inside [block]s.
 */
internal fun appPage(
    nav: List<NavGroup>,
    active: String,
    user: String,
    subtitle: String,
    title: String,
    lead: String? = null,
    actions: String = "",
    notice: String? = null,
    logout: String = "/sair",
    content: String
): String = htmlPage(
    title = "$title · Atena Hub",
    body = """
        <div class="shell">
          ${sidebar(nav, active, user, subtitle, logout)}
          <div class="conteudo-principal">
            ${mobileBar(nav, active, actions, user)}
            <main id="conteudo" class="pagina">
              <header class="pagina-cabecalho">
                <div>
                  <h1>${escapeHtml(title)}</h1>
                  ${lead?.let { """<p class="descricao">$it</p>""" }.orEmpty()}
                </div>
                <div class="pagina-acoes">$actions</div>
              </header>
              ${notice.orEmpty()}
              $content
            </main>
          </div>
        </div>
    """.trimIndent()
)

/** A card with one subject: title, one-line explanation, body, optional footer. */
internal fun block(
    title: String,
    subtitle: String? = null,
    body: String,
    footer: String? = null,
    badge: String? = null
): String {
    val sub = subtitle?.let { """<p>$it</p>""" }.orEmpty()
    val foot = footer?.let { """<div class="bloco-rodape">$it</div>""" }.orEmpty()
    return """
        <section class="bloco">
          <div class="bloco-cabecalho">
            <div><h2>${escapeHtml(title)}</h2>$sub</div>
            ${badge.orEmpty()}
          </div>
          <div class="bloco-corpo">$body</div>
          $foot
        </section>
    """.trimIndent()
}

/** Three to six totals; more than that belongs on its own screen. */
internal fun numbers(items: List<Triple<String, String, String?>>): String {
    val cells = items.joinToString("") { (label, value, hint) ->
        val note = hint?.let { """<span class="nota">${escapeHtml(it)}</span>""" }.orEmpty()
        """
        <div class="numero">
          <span class="rotulo">${escapeHtml(label)}</span>
          <strong class="valor">${escapeHtml(value)}</strong>
          $note
        </div>
        """.trimIndent()
    }
    return """<div class="numeros">$cells</div>"""
}

/** Two subjects side by side on a wide screen, one below the other on a phone. */
internal fun twoColumns(left: String, right: String): String =
    """<div class="duas-colunas">$left$right</div>"""

internal fun badge(text: String, kind: String = ""): String {
    val cls = if (kind.isBlank()) "selo" else "selo $kind"
    return """<span class="$cls">${escapeHtml(text)}</span>"""
}

internal fun noticeBlock(code: String?, detail: String? = null): String {
    if (code.isNullOrBlank()) return ""
    val text = noticeText(code, detail) ?: return ""
    val kind = when {
        code.startsWith("erro") -> "erro"
        code.startsWith("atencao") -> "atencao"
        else -> "ok"
    }
    return """<p class="aviso $kind" role="status">${escapeHtml(text)}</p>"""
}

/**
 * Notice codes travel in the query string, not in the body: the page after a
 * POST is a plain GET, so reloading it never re-sends the form.
 */
private fun noticeText(code: String, detail: String?): String? = when (code) {
    "conta-criada" -> "Conta criada."
    "conta-invalida" -> "Não criado: usuário inválido ou já existente."
    "conta-senha-curta" -> "Senha curta demais."
    "conta-desativada" -> "Conta desativada."
    "conta-reativada" -> "Conta reativada."
    "conta-owner" -> "A conta de boot não pode ser desativada."
    "senha-redefinida" -> "Senha redefinida. Os tokens antigos continuam válidos até serem revogados."
    "token-revogado" -> "Token revogado."
    "token-criado" -> "Token criado. Copie o valor antes de sair desta tela."
    "cadastro-aberto" -> "Cadastro público aberto. Feche quando o convidado terminar."
    "cadastro-fechado" -> "Cadastro público fechado."
    "erro-conta-ausente" -> "Conta não encontrada."
    "erro-id" -> "Pedido inválido."
    "erro-token-alheio" -> "Esse token não é seu."
    "erro-senha-curta" -> "A senha precisa de mais caracteres."
    else -> null
}

/** The stream sizes are labelled the same way everywhere in the hub. */
internal fun streamBadge(stream: String): String = when {
    stream == "notes" -> badge("notas")
    stream == "agenda" -> badge("agenda")
    stream == "agenda-timers" -> badge("agenda-timers")
    stream.startsWith("store:") ->
        badge("store") + """ <span class="mono">${escapeHtml(stream.removePrefix("store:"))}</span>"""
    stream.isBlank() -> """<span class="suave">—</span>"""
    else -> badge(stream.take(28))
}

internal fun formatTime(epoch: Long): String {
    if (epoch <= 0) return "—"
    return java.time.Instant.ofEpochMilli(epoch)
        .atZone(java.time.ZoneId.systemDefault())
        .format(java.time.format.DateTimeFormatter.ofPattern("dd/MM HH:mm"))
}

/** "há quanto tempo", which is what tells whether a device is alive. */
internal fun relative(epoch: Long): String {
    if (epoch <= 0) return "nunca"
    val diff = System.currentTimeMillis() - epoch
    return when {
        diff < 60_000L -> "agora"
        diff < 3_600_000L -> "há ${diff / 60_000L} min"
        diff < 86_400_000L -> "há ${diff / 3_600_000L} h"
        else -> "há ${diff / 86_400_000L} d"
    }
}

internal fun formatBytes(bytes: Long): String = when {
    bytes <= 0L -> "—"
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> String.format("%.1f KB", bytes / 1024.0)
    else -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
}

/** When this page was rendered; nothing reloads itself. */
internal fun renderedAt(): String = java.time.LocalTime.now()
    .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))

/** Every HTML answer is private: the pages list tokens and addresses. */
internal suspend fun ApplicationCall.respondHtml(html: String, status: HttpStatusCode = HttpStatusCode.OK) {
    response.header(HttpHeaders.CacheControl, "no-store")
    respondText(html, ContentType.Text.Html, status)
}

internal fun ApplicationCall.clientHost(): String = runCatching {
    request.origin.remoteHost
}.getOrDefault("")

/** `Secure` only when the request is really https: a LAN hub is plain http. */
internal fun ApplicationCall.isHttps(): Boolean {
    val scheme = request.headers["X-Forwarded-Proto"]?.substringBefore(',')?.trim()
        ?: runCatching { request.origin.scheme }.getOrNull().orEmpty()
    return scheme.equals("https", ignoreCase = true)
}

/**
 * Refuses a mutation that a browser marks as coming from another site.
 *
 * The cookie is `SameSite=Strict`, so this is the second lock: a form posted
 * from a blog the operator is reading must not create an account. A client
 * with no `Sec-Fetch-Site` (curl, an old browser) is allowed — the header is
 * the defence, not a requirement.
 */
internal suspend fun crossSite(call: ApplicationCall): Boolean {
    val site = call.request.headers["Sec-Fetch-Site"]
    if (!site.equals("cross-site", ignoreCase = true)) return false
    call.respondText(
        text = "cross-site request refused",
        status = HttpStatusCode.Forbidden
    )
    return true
}
