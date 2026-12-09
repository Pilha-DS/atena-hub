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
 * The web pages are the only part of the hub that is not an app, so they follow
 * the ecosystem palette instead of inventing one: the same Material 3 dark
 * scheme the Android and Compose apps use (`Theme/Color.kt`), amber on ink.
 *
 * Everything is inline for one reason: the hub may be the only host a device
 * can reach, so a CDN, a font file or a `.css` request is a page that breaks
 * offline. No JavaScript either — the forms are plain HTML.
 *
 * Names are semantic (`--on-surface-variant`, `.panel`, `.chip`) and follow MD3,
 * so a new page is markup only.
 */
internal fun atenaStyle(): String = """
    :root {
      color-scheme: dark;

      /* Material 3 color roles — Atena amber on ink (see Jotter's Color.kt). */
      --primary: #F0B429;
      --on-primary: #101218;
      --primary-container: #5C3F00;
      --on-primary-container: #FFDF9E;
      --secondary: #E0C68A;
      --on-secondary: #101218;
      --secondary-container: #40331A;
      --on-secondary-container: #F5E3C0;
      --tertiary: #D8B36A;
      --background: #101218;
      --on-background: #E8F0F1;
      --surface: #101218;
      --on-surface: #E8F0F1;
      --surface-variant: #191C24;
      --on-surface-variant: #8D9EA3;
      --outline: #4D5A5F;
      --outline-variant: #262A31;
      --error: #EB7680;
      --on-error-container: #FFDADB;
      --error-container: #4A1F22;
      --surface-lowest: #07080B;
      --surface-low: #14161C;
      --surface-container: #191C24;
      --surface-high: #1F222A;
      --surface-highest: #262A31;

      /* Shape scale */
      --shape-xs: 6px;
      --shape-s: 10px;
      --shape-m: 14px;
      --shape-l: 18px;
      --shape-xl: 26px;

      /* Landing page aliases, so it reads as one system with the panel. */
      --bg: var(--background);
      --bg-soft: var(--surface-low);
      --card: var(--surface-container);
      --card-hi: var(--surface-high);
      --line: var(--outline-variant);
      --line-hi: #39404B;
      --text: var(--on-surface);
      --muted: var(--on-surface-variant);
      --dim: #7C878C;
      --gold: var(--primary);
      --gold-2: #C98F14;
      --radius: var(--shape-m);
      --wrap: 1080px;
    }

    *, *::before, *::after { box-sizing: border-box; }
    html { scroll-behavior: smooth; scroll-padding-top: 138px; }
    body {
      margin: 0;
      background: var(--background);
      color: var(--on-surface);
      font: 16px/1.6 system-ui, -apple-system, "Segoe UI", Roboto, "Helvetica Neue", sans-serif;
      -webkit-font-smoothing: antialiased;
      text-rendering: optimizeLegibility;
    }
    h1, h2, h3, h4 { line-height: 1.22; letter-spacing: -0.018em; margin: 0; font-weight: 650; }
    h1 { font-size: 1.45rem; }
    h2 { font-size: 1.35rem; }
    h3 { font-size: 1rem; }
    p { margin: 0 0 12px; }
    a { color: var(--primary); text-decoration: none; }
    a:hover { text-decoration: underline; text-underline-offset: 3px; }
    a:focus-visible, button:focus-visible, input:focus-visible, select:focus-visible {
      outline: 2px solid var(--primary);
      outline-offset: 2px;
      border-radius: var(--shape-xs);
    }
    strong { font-weight: 650; }
    code, .mono {
      font-family: ui-monospace, SFMono-Regular, "SF Mono", Menlo, Consolas, monospace;
      font-size: .86em;
    }
    code {
      background: var(--surface-highest);
      border: 1px solid var(--outline-variant);
      border-radius: var(--shape-xs);
      padding: 1px 6px;
    }
    .mono { background: none; border: 0; padding: 0; color: var(--on-surface-variant); }
    img, svg { max-width: 100%; }

    .wrap { width: 100%; max-width: var(--wrap); margin: 0 auto; padding: 0 24px; position: relative; z-index: 1; }
    .wrap.narrow { max-width: 620px; padding-top: 56px; padding-bottom: 72px; }
    .muted { color: var(--muted); }
    .small { font-size: .855rem; }
    .num { text-align: right; font-variant-numeric: tabular-nums; }
    .nowrap { white-space: nowrap; }
    .skip { position: absolute; left: -9999px; background: var(--primary); color: var(--on-primary);
            padding: 8px 14px; border-radius: var(--shape-s); font-weight: 600; }
    .skip:focus { left: 16px; top: 12px; z-index: 40; }

    /* ---------------------------------------------------------------------
       Brand mark: pure CSS, so there is no icon file to fetch or break.
       --------------------------------------------------------------------- */
    .mark {
      width: 30px; height: 30px; flex: none;
      border-radius: 9px;
      background: linear-gradient(140deg, var(--primary), var(--gold-2) 60%, #8A5A00);
      box-shadow: inset 0 0 0 1px rgba(255, 255, 255, .16), 0 3px 12px rgba(240, 180, 41, .22);
      position: relative;
    }
    .mark::after {
      content: ""; position: absolute; inset: 8px;
      border-radius: 3px;
      background: var(--background);
      clip-path: polygon(50% 0, 100% 100%, 0 100%);
    }

    /* ---------------------------------------------------------------------
       Buttons (MD3): full rounded, one filled action per surface.
       --------------------------------------------------------------------- */
    .btn {
      display: inline-flex; align-items: center; justify-content: center; gap: 8px;
      padding: 10px 22px; min-height: 40px;
      border-radius: 999px;
      border: 1px solid transparent;
      font: inherit; font-size: .9rem; font-weight: 600; letter-spacing: .01em;
      cursor: pointer; white-space: nowrap;
      transition: background .16s ease, border-color .16s ease, color .16s ease;
    }
    .btn:hover { text-decoration: none; }
    .btn-primary { background: var(--primary); color: var(--on-primary); }
    .btn-primary:hover { background: #FFC543; }
    .btn-ghost { background: transparent; color: var(--on-surface); border-color: var(--outline); }
    .btn-ghost:hover { background: var(--surface-container); border-color: var(--outline); }
    .btn-tonal { background: var(--secondary-container); color: var(--on-secondary-container); }
    .btn-tonal:hover { background: #4C3D1F; }
    .btn-text { background: transparent; color: var(--primary); padding: 8px 12px; }
    .btn-text:hover { background: rgba(240, 180, 41, .1); }
    .btn-danger { background: transparent; color: var(--error); border-color: #5C2A2E; }
    .btn-danger:hover { background: rgba(235, 118, 128, .1); }
    .btn-sm { padding: 6px 14px; min-height: 32px; font-size: .82rem; }
    .btn-block { width: 100%; }
    button {
      font: inherit; cursor: pointer;
      background: var(--surface-high); color: var(--on-surface);
      border: 1px solid var(--outline-variant); border-radius: 999px;
      padding: 6px 14px; font-size: .84rem; font-weight: 600;
      transition: background .16s ease, border-color .16s ease;
    }
    button:hover { background: var(--surface-highest); }
    button.primary { background: var(--primary); color: var(--on-primary); border-color: transparent; }
    button.primary:hover { background: #FFC543; }
    button.danger { color: var(--error); border-color: #5C2A2E; background: transparent; }
    button.danger:hover { background: rgba(235, 118, 128, .1); }

    /* ---------------------------------------------------------------------
       Chips, tags and notices
       --------------------------------------------------------------------- */
    .tag, .chip {
      display: inline-flex; align-items: center; gap: 5px;
      padding: 2px 9px; border-radius: 999px;
      font-size: .74rem; font-weight: 600; letter-spacing: .015em;
      background: var(--surface-high); border: 1px solid var(--outline-variant);
      color: var(--on-surface-variant);
      white-space: nowrap;
    }
    .tag.ok, .chip.ok { background: var(--primary-container); border-color: transparent; color: var(--on-primary-container); }
    .tag.bad, .chip.bad { background: var(--error-container); border-color: transparent; color: var(--on-error-container); }
    .notice {
      margin: 0 0 18px; padding: 12px 16px;
      border-radius: var(--shape-s);
      background: var(--primary-container); color: var(--on-primary-container);
      border: 1px solid transparent; font-size: .9rem;
    }
    .notice.error { background: var(--error-container); color: var(--on-error-container); }

    /* ---------------------------------------------------------------------
       Site header (landing) and top app bar (admin)
       --------------------------------------------------------------------- */
    .site-header, .topbar {
      position: sticky; top: 0; z-index: 20;
      background: rgba(16, 18, 24, .86);
      backdrop-filter: blur(14px) saturate(1.2);
      border-bottom: 1px solid var(--outline-variant);
    }
    .header-inner, .topbar-inner {
      display: flex; align-items: center; gap: 18px;
      min-height: 64px;
    }
    .brand { display: flex; align-items: center; gap: 11px; color: var(--on-surface); }
    .brand:hover { text-decoration: none; }
    .brand-text { display: flex; flex-direction: column; line-height: 1.2; min-width: 0; }
    .brand-text strong { font-size: .98rem; letter-spacing: -0.01em; }
    .brand-text span { font-size: .72rem; color: var(--dim); letter-spacing: .02em; }
    .nav { display: flex; gap: 20px; margin-left: auto; }
    .nav a { color: var(--muted); font-size: .9rem; }
    .nav a:hover { color: var(--on-surface); text-decoration: none; }
    .header-actions { display: flex; gap: 8px; align-items: center; margin-left: auto; }
    .topbar-title { display: flex; align-items: center; gap: 10px; min-width: 0; }
    .topbar-title h1 { font-size: 1rem; letter-spacing: -0.01em; }

    /* Anchor navigation of the panel: chips, scrollable on a phone. */
    .section-nav {
      position: sticky; top: 64px; z-index: 15;
      background: var(--surface-low);
      border-bottom: 1px solid var(--outline-variant);
    }
    .section-nav ul {
      display: flex; gap: 8px; margin: 0; padding: 10px 24px;
      max-width: var(--wrap); margin: 0 auto; padding-left: 24px;
      list-style: none; overflow-x: auto; scrollbar-width: none;
    }
    .section-nav ul::-webkit-scrollbar { display: none; }
    .section-nav a {
      display: inline-block; padding: 6px 14px; border-radius: 999px;
      font-size: .82rem; font-weight: 600; color: var(--muted);
      border: 1px solid var(--outline-variant); white-space: nowrap;
    }
    .section-nav a:hover { color: var(--on-surface); background: var(--surface-container); text-decoration: none; }

    /* ---------------------------------------------------------------------
       Panel (admin): one card per subject, so sections never blend together.
       --------------------------------------------------------------------- */
    .panel {
      background: var(--surface-low);
      border: 1px solid var(--outline-variant);
      border-radius: var(--shape-xl);
      margin: 0 0 22px;
      overflow: hidden;
    }
    .panel-head {
      display: flex; flex-wrap: wrap; gap: 12px 20px;
      align-items: flex-start; justify-content: space-between;
      padding: 22px 24px 0;
    }
    .panel-head > div { min-width: 0; }
    .panel-title { font-size: 1.06rem; margin: 0; }
    .panel-sub { margin: 5px 0 0; color: var(--on-surface-variant); font-size: .87rem; max-width: 72ch; }
    .panel-body { padding: 16px 24px 22px; }
    .panel-body > :last-child { margin-bottom: 0; }
    .panel-foot {
      padding: 16px 24px 22px;
      border-top: 1px solid var(--outline-variant);
      background: var(--surface-container);
    }
    .panel-toolbar { display: flex; flex-wrap: wrap; gap: 10px; align-items: center; }
    .admin-main { padding: 28px 0 10px; }
    .group-label {
      margin: 22px 0 10px; font-size: .72rem; font-weight: 700;
      text-transform: uppercase; letter-spacing: .1em;
      color: var(--on-surface-variant);
    }
    .group-label:first-child { margin-top: 2px; }
    .panel-foot .panel-sub { margin-top: 0; }
    .panel-divider { border-top: 1px solid var(--outline-variant); }

    /* KPI tiles */
    .kpi-grid {
      display: grid; gap: 12px;
      grid-template-columns: repeat(auto-fit, minmax(158px, 1fr));
    }
    .kpi {
      background: var(--surface-container);
      border: 1px solid var(--outline-variant);
      border-radius: var(--shape-l);
      padding: 16px 18px;
      display: flex; flex-direction: column; gap: 4px;
    }
    .kpi-label {
      font-size: .72rem; text-transform: uppercase; letter-spacing: .09em;
      color: var(--on-surface-variant); font-weight: 600;
    }
    .kpi-value { font-size: 1.7rem; font-weight: 650; letter-spacing: -0.03em; font-variant-numeric: tabular-nums; }
    .kpi-hint { font-size: .76rem; color: var(--dim); }
    .kpi.accent { background: var(--primary-container); border-color: transparent; }
    .kpi.accent .kpi-label { color: var(--on-primary-container); opacity: .85; }
    .kpi.accent .kpi-value { color: var(--on-primary-container); }
    .kpi.accent .kpi-hint { color: var(--on-primary-container); opacity: .7; }
    .grid-2 { display: grid; gap: 16px; grid-template-columns: repeat(auto-fit, minmax(320px, 1fr)); }

    /* ---------------------------------------------------------------------
       Tables: dense, readable, scroll inside the panel instead of the page.
       --------------------------------------------------------------------- */
    .table-wrap { overflow-x: auto; border-radius: var(--shape-m); }
    .scroll { overflow-x: auto; }
    table {
      border-collapse: collapse; width: 100%; font-size: .875rem;
      font-variant-numeric: tabular-nums;
    }
    .table-wrap table, .scroll table { min-width: 760px; }
    thead th {
      position: sticky; top: 0; z-index: 1;
      background: var(--surface-container);
      color: var(--on-surface-variant);
      font-size: .71rem; font-weight: 650; text-transform: uppercase; letter-spacing: .085em;
      text-align: left; padding: 10px 12px;
      border-bottom: 1px solid var(--outline-variant);
      white-space: nowrap;
    }
    tbody td {
      padding: 11px 12px; text-align: left; vertical-align: top;
      border-bottom: 1px solid var(--outline-variant);
    }
    tbody tr:last-child td { border-bottom: 0; }
    tbody tr:hover td { background: var(--surface-container); }
    td .mono { color: var(--on-surface-variant); font-size: .8rem; }

    /* ---------------------------------------------------------------------
       Fields and forms
       --------------------------------------------------------------------- */
    .form { display: grid; gap: 16px; margin: 24px 0 26px; }
    .field { display: grid; gap: 6px; min-width: 0; }
    .field > label, .field > span { font-size: .8rem; font-weight: 600; color: var(--on-surface-variant); }
    .field > label em { font-weight: 400; font-style: normal; color: var(--dim); }
    .field small { font-size: .76rem; color: var(--dim); line-height: 1.45; }
    input[type=text], input[type=password], input[type=search], select {
      width: 100%; min-height: 42px;
      padding: 9px 13px;
      background: var(--surface-container);
      color: var(--on-surface);
      border: 1px solid var(--outline);
      border-radius: var(--shape-s);
      font: inherit; font-size: .92rem;
    }
    input::placeholder { color: var(--dim); }
    input:focus, select:focus {
      border-color: var(--primary);
      outline: none;
      box-shadow: 0 0 0 3px rgba(240, 180, 41, .16);
    }
    select { appearance: none; padding-right: 34px;
      background-image: linear-gradient(45deg, transparent 50%, var(--on-surface-variant) 50%),
                        linear-gradient(135deg, var(--on-surface-variant) 50%, transparent 50%);
      background-position: calc(100% - 18px) 19px, calc(100% - 13px) 19px;
      background-size: 5px 5px, 5px 5px; background-repeat: no-repeat; }
    .create { display: flex; flex-wrap: wrap; gap: 10px; align-items: flex-end; margin-top: 16px; }
    .create .field { flex: 1 1 200px; }
    .create button { min-height: 42px; padding: 8px 18px; }
    .create.compact { margin-top: 0; gap: 6px; align-items: center; }
    .create.compact input { min-height: 32px; padding: 4px 9px; font-size: .8rem; min-width: 132px; }
    .create.compact button { min-height: 32px; padding: 4px 11px; font-size: .78rem; }
    form.inline { display: inline; margin: 0; }
    .form-error {
      margin: 18px 0; padding: 12px 16px;
      border-radius: var(--shape-s);
      background: var(--error-container); color: var(--on-error-container);
      font-size: .88rem;
    }

    /* Secrets: the one place a token is ever visible. */
    .secret {
      margin: 18px 0; padding: 16px;
      border-radius: var(--shape-m);
      background: var(--primary-container);
      color: var(--on-primary-container);
      border: 1px solid transparent;
      overflow-x: auto;
      user-select: all;
    }
    .secret code {
      background: none; border: 0; padding: 0;
      font-size: .98rem; color: inherit; word-break: break-all;
    }
    .warn {
      padding: 12px 16px; border-radius: var(--shape-s);
      background: var(--surface-high); color: var(--on-surface-variant);
      border-left: 3px solid var(--primary);
      font-size: .88rem;
    }

    /* ---------------------------------------------------------------------
       Landing page
       --------------------------------------------------------------------- */
    body::before {
      content: ""; position: fixed; inset: 0; pointer-events: none; z-index: 0;
      background:
        radial-gradient(720px 420px at 15% -8%, rgba(240, 180, 41, .13), transparent 70%),
        radial-gradient(640px 380px at 88% 4%, rgba(224, 198, 138, .07), transparent 72%);
    }
    .hero { padding: 88px 0 64px; }
    .eyebrow {
      display: inline-flex; align-items: center; gap: 8px;
      margin: 0 0 22px; padding: 5px 12px 5px 10px;
      border: 1px solid var(--outline-variant); border-radius: 999px;
      background: var(--surface-container);
      font-size: .78rem; color: var(--muted);
    }
    .dot { width: 7px; height: 7px; border-radius: 50%; background: var(--primary);
           box-shadow: 0 0 0 3px rgba(240, 180, 41, .18); }
    .hero h1 { font-size: clamp(2rem, 5.2vw, 3.3rem); font-weight: 700; letter-spacing: -0.03em; max-width: 18ch; }
    .grad {
      background: linear-gradient(100deg, var(--primary), #FFDF9E 45%, var(--gold-2));
      -webkit-background-clip: text; background-clip: text; color: transparent;
    }
    @supports not (background-clip: text) { .grad { color: var(--primary); } }
    .hero .lead { margin: 22px 0 0; max-width: 62ch; font-size: 1.06rem; color: var(--muted); }
    .cta { display: flex; flex-wrap: wrap; gap: 12px; margin-top: 30px; }
    .stats {
      display: grid; grid-template-columns: repeat(4, minmax(0, 1fr));
      gap: 1px; margin: 52px 0 0;
      background: var(--outline-variant);
      border: 1px solid var(--outline-variant);
      border-radius: var(--shape-m); overflow: hidden;
    }
    .stats > div { background: var(--surface-low); padding: 16px 18px; }
    .stats dt { font-size: .72rem; text-transform: uppercase; letter-spacing: .08em; color: var(--dim); margin-bottom: 4px; }
    .stats dd { margin: 0; font-size: 1.5rem; font-weight: 650; font-variant-numeric: tabular-nums; letter-spacing: -0.02em; }

    .section { padding: 56px 0; border-top: 1px solid var(--outline-variant); }
    .section-head { max-width: 62ch; margin-bottom: 26px; }
    .section-head h2 { margin-bottom: 8px; }
    .section-head p { margin: 0; font-size: .95rem; }
    .cards { display: grid; gap: 14px; grid-template-columns: repeat(auto-fit, minmax(250px, 1fr)); }
    .card {
      background: var(--surface-container);
      border: 1px solid var(--outline-variant);
      border-radius: var(--shape-l);
      padding: 22px;
    }
    .card h3 { margin-bottom: 8px; }
    .card p { margin: 0; color: var(--muted); font-size: .92rem; }
    .card-icon {
      display: inline-flex; align-items: center; justify-content: center;
      width: 34px; height: 34px; margin-bottom: 14px;
      border-radius: var(--shape-s);
      background: var(--primary-container); color: var(--on-primary-container);
      font-size: 1rem;
    }
    .tools { display: grid; gap: 14px; grid-template-columns: repeat(auto-fit, minmax(280px, 1fr)); }
    .tool {
      background: var(--surface-container);
      border: 1px solid var(--outline-variant);
      border-radius: var(--shape-l);
      padding: 20px;
    }
    .tool-head { display: flex; align-items: flex-start; gap: 12px; }
    .tool-head > div { flex: 1; min-width: 0; }
    .tool-head h3 { margin-bottom: 4px; }
    .tool-badge {
      display: inline-flex; align-items: center; justify-content: center;
      width: 34px; height: 34px; flex: none;
      border-radius: var(--shape-s);
      background: var(--primary-container); color: var(--on-primary-container);
      font-weight: 700;
    }
    .tool p { margin: 12px 0 0; color: var(--muted); font-size: .9rem; }
    .tag-version { color: var(--dim); flex: none; }

    .split { display: grid; gap: 20px; grid-template-columns: minmax(0, 1.15fr) minmax(0, 1fr); align-items: start; }
    .steps { margin: 0; padding-left: 20px; color: var(--muted); font-size: .93rem; }
    .steps li { margin-bottom: 12px; padding-left: 4px; }
    .steps li::marker { color: var(--primary); font-weight: 700; }
    .steps strong, .code code { color: var(--on-surface); }
    .code {
      display: grid; gap: 6px;
      background: var(--surface-container);
      border: 1px solid var(--outline-variant);
      border-radius: var(--shape-m); padding: 16px;
    }
    .code code { display: block; background: none; border: 0; padding: 0; font-size: .85rem;
                 overflow-x: auto; white-space: pre; }
    .code-label { font-size: .7rem; text-transform: uppercase; letter-spacing: .09em; color: var(--dim); }
    .code-block code { color: #CFD6DF; }
    .secret-hint { color: var(--dim); font-style: italic; }
    .note {
      margin-top: 20px; padding: 12px 16px;
      border: 1px solid var(--outline-variant); border-left: 2px solid var(--primary);
      border-radius: var(--shape-s); background: var(--surface-low);
      font-size: .88rem; color: var(--muted);
    }
    .note strong { color: var(--on-surface); }
    .about { max-width: 68ch; }
    .about p { color: var(--muted); font-size: .95rem; }
    .links { list-style: none; margin: 18px 0 0; padding: 0; display: flex; flex-wrap: wrap; gap: 8px 20px; font-size: .9rem; }
    .page-title { font-size: clamp(1.7rem, 4vw, 2.2rem); font-weight: 700; }
    .narrow > .lead { color: var(--muted); margin: 12px 0 26px; }
    .small-title { font-size: 1rem; margin: 26px 0 10px; }

    /* ---------------------------------------------------------------------
       Footer
       --------------------------------------------------------------------- */
    .site-footer { border-top: 1px solid var(--outline-variant); padding: 26px 0 34px; margin-top: 20px; }
    .footer-inner { display: flex; flex-wrap: wrap; gap: 16px; align-items: center; justify-content: space-between; }
    .footer-brand { display: flex; align-items: center; gap: 10px; }
    .footer-brand div { display: flex; flex-direction: column; line-height: 1.35; }
    .footer-brand strong { font-size: .9rem; }
    .footer-brand span { font-size: .78rem; color: var(--dim); }
    .footer-links { list-style: none; display: flex; flex-wrap: wrap; gap: 18px; margin: 0; padding: 0; font-size: .85rem; }
    .footer-links a { color: var(--muted); }
    .footer-links a:hover { color: var(--primary); }

    /* ---------------------------------------------------------------------
       Login (admin) — centered card, no navigation to leak the panel shape.
       --------------------------------------------------------------------- */
    .login-wrap { min-height: calc(100vh - 200px); display: grid; place-items: center; padding: 48px 24px; }
    .login-card {
      width: 100%; max-width: 400px;
      background: var(--surface-low);
      border: 1px solid var(--outline-variant);
      border-radius: var(--shape-xl);
      padding: 32px 28px;
    }
    .login-card h1 { font-size: 1.35rem; margin-bottom: 6px; }
    .login-card .lead { color: var(--muted); font-size: .92rem; margin-bottom: 22px; }

    @media (max-width: 860px) {
      .nav { display: none; }
      .split { grid-template-columns: 1fr; }
    }
    @media (max-width: 620px) {
      .hero { padding: 56px 0 44px; }
      .stats { grid-template-columns: repeat(2, minmax(0, 1fr)); }
      .stats dd { font-size: 1.25rem; }
      .brand-text span { display: none; }
      .header-inner, .topbar-inner { min-height: 58px; gap: 12px; }
      .section-nav { top: 58px; }
      .section { padding: 44px 0; }
      /* The top bar has four things to show and one row: drop the extras. */
      .hide-xs { display: none; }
      .panel-head, .panel-body, .panel-foot { padding-left: 16px; padding-right: 16px; }
      .wrap { padding: 0 16px; }
      .section-nav ul { padding-left: 16px; padding-right: 16px; }
    }
    @media (max-width: 420px) {
      .hide-xxs { display: none; }
    }
    @media (max-width: 560px) {
      /* Only one action fits next to the brand; each page says which one. */
      .hide-sm { display: none; }
      .kpi-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
      .kpi-value { font-size: 1.4rem; }
    }
    @media (prefers-reduced-motion: reduce) {
      html { scroll-behavior: auto; }
      .btn, button { transition: none; }
    }
""".trimIndent()

/** The mark is pure CSS: no icon file, no request, no broken image. */
internal fun brandMark(): String = """<span class="mark" aria-hidden="true"></span>"""

/** A tab icon so the browser does not request a missing `/favicon.ico`. */
internal fun faviconLink(): String {
    val svg = "<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 32 32'>" +
        "<rect width='32' height='32' rx='8' fill='%23F0B429'/>" +
        "<path d='M16 7l10 18H6z' fill='%23101218'/></svg>"
    return """<link rel="icon" href="data:image/svg+xml,$svg">"""
}
