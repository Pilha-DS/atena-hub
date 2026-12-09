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

/**
 * The single stylesheet of the server.
 *
 * The tokens and the layout rules come from `documents/Atena-Layout-Cores.md`,
 * the source of truth for the ecosystem: amber on ink, one amber fill per
 * screen, cards of 10 px, fields and buttons of 8 px, 4 px spacing scale.
 *
 * Two shapes share these tokens:
 *
 *  - the public site, a single narrow column with one subject per page;
 *  - the signed-in shell, a sidebar with one destination per screen — the same
 *    rule the desktop apps follow, so "where am I" is answered by a lit item,
 *    never by a long scroll.
 *
 * Everything is inline: the hub may be the only host a device can reach, so a
 * CDN, a font file or a `.css` request is a page that breaks offline. No
 * JavaScript either — the forms are plain HTML.
 *
 * Names are semantic and match the document (`--ambar`, `--texto-suave`,
 * `.cartao`, `.campo`), so a new page is markup only.
 */
internal fun atenaStyle(): String = """
    :root {
      color-scheme: dark;

      /* 1.1 Base — never pure black outside OLED. */
      --fundo: #101218;
      --conteudo: #07080B;
      --superficie: #191C24;
      --superficie-alta: #21242D;
      --texto: #E8F0F1;
      --texto-suave: #8D9EA3;
      --linha: rgba(255, 255, 255, .15);
      --linha-forte: rgba(255, 255, 255, .22);

      /* 1.2 Amber, the Atena signature. */
      --ambar: #F0B429;
      --ambar-claro: #F5C86B;
      --ambar-profundo: #8A5A00;
      --ambar-suave: rgba(240, 180, 41, .14);
      --sobre-ambar: #101218;

      /* 1.3 Semantic; one meaning each. */
      --vermelho: #E35656;
      --vermelho-suave: rgba(227, 86, 86, .13);
      --amarelo: #D8D24A;
      --amarelo-suave: rgba(216, 210, 74, .12);
      --verde: #3DDC97;
      --verde-suave: rgba(61, 220, 151, .12);

      /* 3.2 Corner scale. */
      --r-cartao: 10px;
      --r-campo: 8px;
      --r-pilula: 999px;

      --barra-lateral: 236px;
    }

    *, *::before, *::after { box-sizing: border-box; }
    body {
      margin: 0;
      background: var(--fundo);
      color: var(--texto);
      font: 14px/1.55 system-ui, -apple-system, "Segoe UI", Roboto, "Noto Sans", sans-serif;
      -webkit-font-smoothing: antialiased;
    }
    h1, h2, h3, h4 { margin: 0; font-weight: 600; line-height: 1.28; letter-spacing: -0.01em; }
    h1 { font-size: 20px; }
    h2 { font-size: 15px; }
    h3 { font-size: 14px; }
    p { margin: 0 0 12px; }
    a { color: var(--ambar-claro); text-decoration: none; }
    a:hover { text-decoration: underline; text-underline-offset: 3px; }
    strong { font-weight: 600; }
    code, .mono {
      font-family: ui-monospace, SFMono-Regular, "SF Mono", Menlo, Consolas, monospace;
      font-size: .92em;
    }
    code {
      background: var(--superficie-alta);
      border: 1px solid var(--linha);
      border-radius: 4px;
      padding: 1px 5px;
    }
    .mono { color: var(--texto-suave); }
    svg { display: block; flex: none; }

    /* 2 — amber only on a hairline, a chip or the one primary action. */
    :focus-visible { outline: 1px solid var(--ambar); outline-offset: 2px; }

    /* ---------------------------------------------------------------------
       Shared bits
       --------------------------------------------------------------------- */
    .pular {
      position: absolute; left: -9999px; padding: 8px 12px;
      background: var(--ambar); color: var(--sobre-ambar);
      border-radius: var(--r-campo); font-weight: 600;
    }
    .pular:focus { left: 12px; top: 12px; z-index: 60; }
    .suave { color: var(--texto-suave); }
    .pequeno { font-size: 12px; }
    .rotulo {
      font-size: 11px; font-weight: 600; text-transform: uppercase;
      letter-spacing: .08em; color: var(--texto-suave);
    }
    .num { text-align: right; font-variant-numeric: tabular-nums; }
    .agora { white-space: nowrap; }
    .vazio { padding: 20px 4px; color: var(--texto-suave); font-size: 13px; }

    /* Brand mark: pure CSS, so there is no icon file to fetch or break. */
    .marca {
      width: 28px; height: 28px; flex: none; border-radius: var(--r-campo);
      background: linear-gradient(140deg, var(--ambar), var(--ambar-claro));
      position: relative;
    }
    .marca::after {
      content: ""; position: absolute; inset: 7px; border-radius: 2px;
      background: var(--fundo);
      clip-path: polygon(50% 0, 100% 100%, 0 100%);
    }

    /* 2 — buttons: one amber fill per screen. */
    .botao {
      display: inline-flex; align-items: center; justify-content: center; gap: 6px;
      min-height: 36px; padding: 0 14px;
      border: 1px solid transparent; border-radius: var(--r-campo);
      background: var(--superficie-alta); color: var(--texto);
      font: inherit; font-size: 13px; font-weight: 500;
      cursor: pointer; white-space: nowrap;
    }
    .botao:hover { text-decoration: none; background: #2A2E38; }
    .botao svg { width: 16px; height: 16px; }
    .botao.principal { background: var(--ambar); color: var(--sobre-ambar); font-weight: 600; }
    .botao.principal:hover { background: var(--ambar-claro); }
    .botao.fantasma { background: transparent; border-color: var(--linha-forte); color: var(--texto); }
    .botao.fantasma:hover { background: var(--superficie); }
    .botao.texto { background: transparent; color: var(--texto-suave); padding: 0 8px; }
    .botao.texto:hover { background: var(--superficie); color: var(--texto); }
    .botao.perigo { background: transparent; color: var(--vermelho); border-color: transparent; }
    .botao.perigo:hover { background: var(--vermelho-suave); }
    .botao.pequeno { min-height: 28px; padding: 0 10px; font-size: 12px; }
    .botao.largo { width: 100%; }
    button {
      font: inherit; font-size: 13px; cursor: pointer;
      min-height: 32px; padding: 0 12px;
      background: var(--superficie-alta); color: var(--texto);
      border: 1px solid var(--linha); border-radius: var(--r-campo);
    }
    button:hover { background: #2A2E38; }
    button.principal { background: var(--ambar); color: var(--sobre-ambar); border-color: transparent; font-weight: 600; }
    button.principal:hover { background: var(--ambar-claro); }
    button.perigo { background: transparent; color: var(--vermelho); border-color: transparent; }
    button.perigo:hover { background: var(--vermelho-suave); }

    /* Chips carry state; the fill is soft, never solid amber for a tag. */
    .selo {
      display: inline-flex; align-items: center; gap: 4px;
      padding: 1px 8px; border-radius: var(--r-pilula);
      font-size: 11px; font-weight: 600;
      background: var(--superficie-alta); color: var(--texto-suave);
      border: 1px solid var(--linha); white-space: nowrap;
    }
    .selo.ok { background: var(--verde-suave); color: var(--verde); border-color: transparent; }
    .selo.ruim { background: var(--vermelho-suave); color: var(--vermelho); border-color: transparent; }
    .selo.atencao { background: var(--amarelo-suave); color: var(--amarelo); border-color: transparent; }
    .selo.ambar { background: var(--ambar-suave); color: var(--ambar); border-color: transparent; }

    .aviso {
      margin: 0 0 16px; padding: 10px 14px;
      border-radius: var(--r-campo); border: 1px solid var(--linha);
      background: var(--superficie); color: var(--texto); font-size: 13px;
    }
    .aviso.ok { border-color: transparent; background: var(--verde-suave); color: var(--verde); }
    .aviso.erro { border-color: transparent; background: var(--vermelho-suave); color: var(--vermelho); }
    .aviso.atencao { border-color: transparent; background: var(--amarelo-suave); color: var(--amarelo); }

    /* ---------------------------------------------------------------------
       Public site: one subject per page, one narrow column.
       --------------------------------------------------------------------- */
    .site-topo {
      position: sticky; top: 0; z-index: 20;
      background: rgba(16, 18, 24, .92);
      backdrop-filter: blur(10px);
      border-bottom: 1px solid var(--linha);
    }
    .site-topo-inner {
      display: flex; align-items: center; gap: 16px;
      max-width: 1040px; margin: 0 auto; padding: 0 20px;
      min-height: 56px;
    }
    .marca-link { display: flex; align-items: center; gap: 10px; color: var(--texto); }
    .marca-link:hover { text-decoration: none; }
    .marca-texto { display: flex; flex-direction: column; line-height: 1.25; }
    .marca-texto strong { font-size: 14px; }
    .marca-texto span { font-size: 11px; color: var(--texto-suave); }
    .site-nav { display: flex; gap: 2px; margin-left: auto; }
    .site-nav a {
      padding: 6px 10px; border-radius: var(--r-campo);
      font-size: 13px; color: var(--texto-suave);
    }
    .site-nav a:hover { background: var(--superficie); color: var(--texto); text-decoration: none; }
    .site-nav a[aria-current="page"] { color: var(--ambar); background: var(--ambar-suave); }
    .site-acoes { display: flex; gap: 6px; align-items: center; margin-left: 8px; }

    .site-corpo { max-width: 1040px; margin: 0 auto; padding: 0 20px; }
    .site-corpo.estreito { max-width: 640px; }
    .site-secao { padding: 40px 0 48px; }
    .site-hero { padding: 56px 0 40px; }
    .site-hero h1, .site-secao > .site-corpo > h1 {
      font-size: clamp(24px, 4.4vw, 34px); font-weight: 650;
      letter-spacing: -0.025em; max-width: 24ch;
    }
    .site-secao .descricao { margin: 14px 0 0; max-width: 56ch; color: var(--texto-suave); font-size: 15px; }
    .site-hero .entrada { margin: 14px 0 0; max-width: 56ch; font-size: 15px; color: var(--texto-suave); }
    .site-hero .acoes, .acoes { display: flex; flex-wrap: wrap; gap: 8px; margin-top: 20px; }
    .site-cabecalho { margin-bottom: 20px; }
    .site-cabecalho h1 { font-size: 22px; }
    .site-cabecalho p { margin: 6px 0 0; color: var(--texto-suave); font-size: 13.5px; max-width: 58ch; }
    .voltar {
      display: inline-flex; align-items: center; gap: 6px;
      margin-bottom: 18px; font-size: 12px; color: var(--texto-suave);
    }
    .voltar:hover { color: var(--texto); text-decoration: none; }

    .sitio-linha {
      display: inline-flex; align-items: center; gap: 6px;
      padding: 3px 10px 3px 8px; margin: 0 0 18px;
      border: 1px solid var(--linha); border-radius: var(--r-pilula);
      background: var(--superficie); font-size: 12px; color: var(--texto-suave);
    }
    .ponto { width: 6px; height: 6px; border-radius: 50%; background: var(--verde); }
    .ponto.off { background: var(--texto-suave); }

    .grade { display: grid; gap: 12px; grid-template-columns: repeat(auto-fit, minmax(210px, 1fr)); }
    .cartao {
      background: var(--superficie); border: 1px solid var(--linha);
      border-radius: var(--r-cartao); padding: 16px;
    }
    .cartao h2, .cartao h3 { margin-bottom: 6px; }
    .cartao p { margin: 0; color: var(--texto-suave); font-size: 13px; }
    .cartao p + p { margin-top: 8px; }
    .cartao .selo { margin-top: 10px; }
    .cartao-icone { color: var(--ambar); margin-bottom: 10px; }
    .cartao-icone svg { width: 20px; height: 20px; }

    .lista-limpa { list-style: none; margin: 0; padding: 0; }
    .lista-limpa li {
      padding: 10px 0; border-bottom: 1px solid var(--linha);
      color: var(--texto-suave); font-size: 13px;
    }
    .lista-limpa li:last-child { border-bottom: 0; }
    .lista-limpa strong { color: var(--texto); }
    .passos { margin: 0; padding-left: 18px; color: var(--texto-suave); font-size: 13px; }
    .passos li { margin-bottom: 10px; }
    .passos li::marker { color: var(--ambar); font-weight: 700; }
    .passos strong { color: var(--texto); }
    .bloco-codigo {
      background: var(--conteudo); border: 1px solid var(--linha);
      border-radius: var(--r-campo); padding: 12px 14px;
      display: grid; gap: 6px;
    }
    .bloco-codigo .rotulo { font-size: 10px; }
    .bloco-codigo code {
      background: none; border: 0; padding: 0; white-space: pre-wrap;
      word-break: break-word; font-size: 12.5px; color: var(--texto);
    }
    .bloco-codigo code + .rotulo { margin-top: 6px; }

    .site-rodape {
      border-top: 1px solid var(--linha);
      margin-top: 24px; padding: 20px 0 28px;
    }
    .site-rodape-inner {
      max-width: 1040px; margin: 0 auto; padding: 0 20px;
      display: flex; flex-wrap: wrap; gap: 12px;
      align-items: center; justify-content: space-between;
      color: var(--texto-suave); font-size: 12px;
    }
    .site-rodape nav { display: flex; flex-wrap: wrap; gap: 14px; }
    .site-rodape a { color: var(--texto-suave); }
    .site-rodape a:hover { color: var(--ambar); }

    /* ---------------------------------------------------------------------
       Signed-in shell: sidebar with one destination per screen.
       --------------------------------------------------------------------- */
    .shell { display: grid; grid-template-columns: var(--barra-lateral) minmax(0, 1fr); min-height: 100vh; }
    .barra-lateral {
      display: flex; flex-direction: column; gap: 4px;
      background: var(--conteudo);
      border-right: 1px solid var(--linha);
      padding: 16px 12px;
      position: sticky; top: 0; height: 100vh; overflow-y: auto;
    }
    .barra-lateral .marca-link { padding: 4px 6px 0; }
    .nav-lateral { display: flex; flex-direction: column; gap: 2px; margin-top: 20px; }
    .nav-grupo {
      margin: 14px 6px 6px; font-size: 10px; font-weight: 600;
      text-transform: uppercase; letter-spacing: .09em; color: var(--texto-suave);
    }
    .nav-item {
      display: flex; align-items: center; gap: 10px;
      min-height: 36px; padding: 0 10px;
      border-radius: var(--r-campo);
      color: var(--texto-suave); font-size: 13px; font-weight: 500;
      border-left: 2px solid transparent;
    }
    .nav-item svg { width: 17px; height: 17px; }
    .nav-item:hover { background: var(--superficie); color: var(--texto); text-decoration: none; }
    .nav-item[aria-current="page"] {
      background: var(--ambar-suave); color: var(--ambar);
      border-left-color: var(--ambar); font-weight: 600;
    }
    .nav-item .contagem {
      margin-left: auto; font-size: 11px; color: var(--texto-suave);
      font-variant-numeric: tabular-nums;
    }
    .nav-item[aria-current="page"] .contagem { color: var(--ambar); }
    .lateral-rodape { margin-top: auto; padding-top: 16px; }
    .lateral-usuario {
      display: flex; flex-direction: column; gap: 1px;
      padding: 10px; border-radius: var(--r-campo);
      background: var(--superficie); margin-bottom: 6px;
    }
    .lateral-usuario strong { font-size: 13px; }
    .lateral-usuario span { font-size: 11px; color: var(--texto-suave); }

    .conteudo-principal { min-width: 0; background: var(--fundo); }
    .pagina { max-width: 920px; margin: 0 auto; padding: 28px 24px 56px; }
    .pagina-cabecalho {
      display: flex; flex-wrap: wrap; gap: 12px 20px;
      align-items: flex-start; justify-content: space-between;
      margin-bottom: 20px;
    }
    .pagina-cabecalho > div { min-width: 0; }
    .pagina-cabecalho h1 { font-size: 20px; }
    .pagina-cabecalho .descricao {
      margin: 5px 0 0; color: var(--texto-suave); font-size: 13px; max-width: 62ch;
    }
    .pagina-acoes { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; }

    /* On a phone the sidebar becomes the top bar: same destinations, one row. */
    .barra-topo-movel { display: none; }

    /* ---------------------------------------------------------------------
       Blocks inside a screen: a card per subject, never a wall of data.
       --------------------------------------------------------------------- */
    .bloco {
      background: var(--superficie);
      border: 1px solid var(--linha);
      border-radius: var(--r-cartao);
      margin-bottom: 16px;
      overflow: hidden;
    }
    .bloco-cabecalho {
      display: flex; flex-wrap: wrap; gap: 8px 16px;
      align-items: baseline; justify-content: space-between;
      padding: 14px 16px 0;
    }
    .bloco-cabecalho h2 { font-size: 14px; }
    .bloco-cabecalho p { margin: 4px 0 0; color: var(--texto-suave); font-size: 12.5px; max-width: 64ch; }
    .bloco-corpo { padding: 12px 16px 16px; }
    .bloco-corpo > :last-child { margin-bottom: 0; }
    .bloco-rodape {
      padding: 14px 16px;
      border-top: 1px solid var(--linha);
      background: var(--conteudo);
    }
    .bloco-rodape > :last-child { margin-bottom: 0; }

    /* Numbers: label above, value below — scannable, no chart needed. */
    .numeros {
      display: grid; gap: 1px; grid-template-columns: repeat(auto-fit, minmax(140px, 1fr));
      background: var(--linha); border: 1px solid var(--linha);
      border-radius: var(--r-cartao); overflow: hidden;
    }
    .numero {
      background: var(--superficie);
      padding: 14px 16px;
      display: flex; flex-direction: column; gap: 2px;
    }
    .numero .valor { font-size: 22px; font-weight: 600; letter-spacing: -0.02em; font-variant-numeric: tabular-nums; }
    .numero .nota { font-size: 11.5px; color: var(--texto-suave); }
    .numero.destaque .valor { color: var(--ambar); }
    .duas-colunas { display: grid; gap: 16px; grid-template-columns: repeat(auto-fit, minmax(260px, 1fr)); }

    /* Tables: dense but inside the card, so the page never scrolls sideways. */
    .tabela-rolagem { overflow-x: auto; }
    table { width: 100%; border-collapse: collapse; font-size: 13px; font-variant-numeric: tabular-nums; }
    .tabela-rolagem table { min-width: 640px; }
    thead th {
      position: sticky; top: 0; z-index: 1;
      background: var(--superficie-alta);
      padding: 8px 12px; text-align: left;
      font-size: 10.5px; font-weight: 600; text-transform: uppercase; letter-spacing: .07em;
      color: var(--texto-suave); border-bottom: 1px solid var(--linha); white-space: nowrap;
    }
    tbody td { padding: 10px 12px; text-align: left; vertical-align: top; border-bottom: 1px solid var(--linha); }
    tbody tr:last-child td { border-bottom: 0; }
    tbody tr:hover td { background: var(--superficie-alta); }
    td .mono, td .suave { font-size: 12px; }

    /* Fields: 8 px corners, amber only on focus (1 px). */
    .formulario { display: grid; gap: 14px; }
    .formulario.em-linha { grid-template-columns: repeat(auto-fit, minmax(180px, 1fr)); align-items: end; }
    .campo { display: grid; gap: 5px; min-width: 0; }
    .campo > label, .campo > span { font-size: 12px; font-weight: 500; color: var(--texto-suave); }
    .campo > label em { font-style: normal; font-weight: 400; }
    .campo small { font-size: 11.5px; color: var(--texto-suave); line-height: 1.4; }
    input[type=text], input[type=password], input[type=search], select {
      width: 100%; min-height: 36px; padding: 6px 10px;
      background: var(--conteudo); color: var(--texto);
      border: 1px solid var(--linha-forte); border-radius: var(--r-campo);
      font: inherit; font-size: 13px;
    }
    input::placeholder { color: var(--texto-suave); }
    input:focus, select:focus { border-color: var(--ambar); outline: none; }
    select {
      appearance: none; padding-right: 28px;
      background-image: linear-gradient(45deg, transparent 50%, var(--texto-suave) 50%),
                        linear-gradient(135deg, var(--texto-suave) 50%, transparent 50%);
      background-position: calc(100% - 15px) 16px, calc(100% - 10px) 16px;
      background-size: 5px 5px, 5px 5px; background-repeat: no-repeat;
    }
    form.inline { display: inline; margin: 0; }
    .form-rodape { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; margin-top: 4px; }
    .formulario.compacto { display: flex; flex-wrap: wrap; gap: 6px; align-items: center; }
    .formulario.compacto input { min-height: 28px; padding: 3px 8px; font-size: 12px; min-width: 120px; }
    .formulario.compacto button { min-height: 28px; font-size: 12px; padding: 0 9px; }

    .segredo {
      margin: 14px 0; padding: 14px;
      background: var(--conteudo);
      border: 1px solid var(--linha-forte);
      border-left: 2px solid var(--ambar);
      border-radius: var(--r-campo);
      overflow-x: auto; user-select: all;
    }
    .segredo code { background: none; border: 0; padding: 0; font-size: 13.5px; word-break: break-all; color: var(--texto); }

    /* Sign-in card: one subject, nothing else on the screen. */
    .entrada-tela { min-height: calc(100vh - 56px); display: grid; place-items: center; padding: 40px 20px; }
    .entrada-cartao {
      width: 100%; max-width: 380px;
      background: var(--superficie); border: 1px solid var(--linha);
      border-radius: var(--r-cartao); padding: 24px;
    }
    .entrada-cartao h1 { font-size: 19px; margin-bottom: 4px; }
    .entrada-cartao .descricao { color: var(--texto-suave); font-size: 13px; margin-bottom: 18px; }
    .entrada-cartao .nota { margin: 16px 0 0; font-size: 11.5px; color: var(--texto-suave); }

    @media (max-width: 880px) {
      .site-nav { display: none; }
      .shell { grid-template-columns: 1fr; }
      .barra-lateral { display: none; }
      .barra-topo-movel {
        display: block; position: sticky; top: 0; z-index: 20;
        background: var(--conteudo); border-bottom: 1px solid var(--linha);
      }
      .barra-topo-linha { display: flex; align-items: center; gap: 10px; padding: 10px 16px; }
      .barra-topo-linha .marca-texto span { display: none; }
      .barra-topo-linha .pagina-acoes { margin-left: auto; }
      .nav-movel {
        display: flex; gap: 6px; overflow-x: auto; scrollbar-width: none;
        padding: 0 16px 10px;
      }
      .nav-movel::-webkit-scrollbar { display: none; }
      .nav-movel a {
        display: inline-flex; align-items: center; gap: 6px;
        padding: 6px 11px; border-radius: var(--r-pilula);
        border: 1px solid var(--linha); font-size: 12.5px;
        color: var(--texto-suave); white-space: nowrap;
      }
      .nav-movel a:hover { text-decoration: none; color: var(--texto); }
      .nav-movel a[aria-current="page"] {
        background: var(--ambar-suave); color: var(--ambar); border-color: transparent;
      }
      .nav-movel svg { width: 14px; height: 14px; }
      .pagina { padding: 20px 16px 40px; }
    }
    @media (max-width: 560px) {
      .site-topo-inner { min-height: 52px; gap: 10px; padding: 0 14px; }
      .marca-texto span { display: none; }
      .oculta-celular { display: none; }
      .site-corpo { padding: 0 14px; }
      .site-secao { padding: 28px 0 32px; }
      .site-hero { padding: 36px 0 28px; }
      .site-hero .entrada { font-size: 14px; }
      .site-rodape-inner { padding: 0 14px; }
      .pagina-cabecalho { gap: 10px; }
      .numeros { grid-template-columns: repeat(2, minmax(0, 1fr)); }
      .numero .valor { font-size: 19px; }
    }
    @media (prefers-reduced-motion: reduce) {
      * { transition: none !important; scroll-behavior: auto !important; }
    }
""".trimIndent()

/** The mark is pure CSS: no icon file, no request, no broken image. */
internal fun brandMark(): String = """<span class="marca" aria-hidden="true"></span>"""

/** A tab icon so the browser does not request a missing `/favicon.ico`. */
internal fun faviconLink(): String {
    val svg = "<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 32 32'>" +
        "<rect width='32' height='32' rx='6' fill='%23F0B429'/>" +
        "<path d='M16 7l10 18H6z' fill='%23101218'/></svg>"
    return """<link rel="icon" href="data:image/svg+xml,$svg">"""
}

/**
 * Inline stroke icons — the page must work with no external request.
 *
 * The names are the destinations, not the drawings: `dispositivo`, `conta`,
 * `chave`. Unknown names return a neutral circle rather than an empty gap.
 */
internal fun icon(name: String, size: Int = 17): String {
    val path = when (name) {
        "inicio" -> """<path d="M3 10.5 10 4l7 6.5V17a1 1 0 0 1-1 1h-4v-5H8v5H4a1 1 0 0 1-1-1z"/>"""
        "painel" -> """<path d="M3 3h6v7H3zM11 3h6v4h-6zM11 9h6v8h-6zM3 12h6v5H3z"/>"""
        "conta" -> """<circle cx="10" cy="7" r="3"/><path d="M4 17c0-3 2.7-5 6-5s6 2 6 5"/>"""
        "contas" -> """<circle cx="7.5" cy="7" r="2.6"/><path d="M2.5 16c0-2.6 2.2-4.3 5-4.3s5 1.7 5 4.3"/><path d="M13 5.2a2.6 2.6 0 0 1 0 5M14.5 16c0-2 .6-3.3 3-3.8"/>"""
        "dispositivo" -> """<rect x="2.5" y="4" width="11" height="8" rx="1"/><path d="M6.5 15h4M8.5 12v3"/><rect x="14" y="8" width="4" height="8" rx="1"/>"""
        "atividade" -> """<path d="M2 10h4l2-5 3 10 2-5h5"/>"""
        "streams" -> """<path d="M3 5h14M3 10h14M3 15h9"/>"""
        "armazenamento" -> """<ellipse cx="10" cy="5" rx="6.5" ry="2.5"/><path d="M3.5 5v10c0 1.4 2.9 2.5 6.5 2.5s6.5-1.1 6.5-2.5V5"/><path d="M3.5 10c0 1.4 2.9 2.5 6.5 2.5s6.5-1.1 6.5-2.5"/>"""
        "chave" -> """<circle cx="6.5" cy="10" r="3.5"/><path d="M10 10h7M14 10v3M16.5 10v2.5"/>"""
        "app" -> """<rect x="3" y="3" width="6" height="6" rx="1"/><rect x="11" y="3" width="6" height="6" rx="1"/><rect x="3" y="11" width="6" height="6" rx="1"/><rect x="11" y="11" width="6" height="6" rx="1"/>"""
        "sair" -> """<path d="M8 3H4v14h4M12 10H8M12 10l-2.5-2.5M12 10l-2.5 2.5"/>"""
        "atualizar" -> """<path d="M16 10a6 6 0 1 1-1.8-4.3"/><path d="M16 3v4h-4"/>"""
        "mais" -> """<path d="M10 4v12M4 10h12"/>"""
        "voltar" -> """<path d="M12 5l-5 5 5 5"/>"""
        "abrir" -> """<path d="M8 4h8v8"/><path d="M16 4L7 13"/><path d="M14 12v4H4V6h4"/>"""
        "escudo" -> """<path d="M10 2.5 16 5v5c0 4-2.6 6.6-6 7.5-3.4-.9-6-3.5-6-7.5V5z"/>"""
        "local" -> """<path d="M10 18s5-5.4 5-9a5 5 0 1 0-10 0c0 3.6 5 9 5 9z"/><circle cx="10" cy="9" r="1.8"/>"""
        "sincronizar" -> """<circle cx="10" cy="10" r="6.5"/><path d="M10 6v4l2.6 1.6"/>"""
        "entrada" -> """<path d="M11 3H6a1 1 0 0 0-1 1v12a1 1 0 0 0 1 1h5"/><path d="M13 10h5M15.5 7.5 18 10l-2.5 2.5"/>"""
        else -> """<circle cx="10" cy="10" r="6"/>"""
    }
    return """<svg viewBox="0 0 20 20" width="$size" height="$size" fill="none" """ +
        """stroke="currentColor" stroke-width="1.5" stroke-linecap="round" """ +
        """stroke-linejoin="round" aria-hidden="true">$path</svg>"""
}
