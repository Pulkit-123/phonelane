"""CSS variables, responsive layout, and theme switcher assets for PhoneLane web pages."""

from __future__ import annotations

import html
import json

_DARK_VARS = """
    --bg: #121417;
    --surface: #1b1f24;
    --surface-sub: #22272e;
    --text: #eceef2;
    --muted: #a6adb8;
    --border: #38404a;
    --accent: #f4845f;
    --accent-fg: #2a0d03;
    --input-bg: #15181c;
    --control-border: #6e7681;
    --code-bg: #22272e;
    --btn-sec-bg: #22272e;
    --btn-sec-text: #eceef2;
    --btn-sec-border: #6e7681;
    --btn-on-bg: #f4845f;
    --btn-on-text: #2a0d03;
    --btn-off-bg: #22272e;
    --btn-off-text: #eceef2;
    --btn-off-border: #6e7681;
    --notice-bg: #22272e;
    --notice-border: #6e7681;
    --notice-text: #eceef2;
    --state-ok-bg: #173322;
    --state-ok-text: #81c995;
    --state-err-bg: #40182c;
    --state-err-text: #ff8cba;
    --err: #ff8cba;
    color-scheme: dark;
"""

THEME_CSS = f"""
  :root, :root[data-theme="light"] {{
    --bg: #f6f7f9;
    --surface: #ffffff;
    --surface-sub: #eef0f4;
    --text: #14171c;
    --muted: #4b5563;
    --border: #d0d5dd;
    --accent: #b23c17;
    --accent-fg: #ffffff;
    --input-bg: #ffffff;
    --control-border: #767d87;
    --code-bg: #eef0f4;
    --btn-sec-bg: #eef0f4;
    --btn-sec-text: #14171c;
    --btn-sec-border: #767d87;
    --btn-on-bg: #b23c17;
    --btn-on-text: #ffffff;
    --btn-off-bg: #eef0f4;
    --btn-off-text: #14171c;
    --btn-off-border: #767d87;
    --notice-bg: #eef0f4;
    --notice-border: #767d87;
    --notice-text: #14171c;
    --state-ok-bg: #e6f4ea;
    --state-ok-text: #116b2f;
    --state-err-bg: #fce4ee;
    --state-err-text: #a30d4c;
    --err: #a30d4c;
    color-scheme: light;
  }}
  :root[data-theme="sepia"] {{
    --bg: #f4ecd8;
    --surface: #fbf6ea;
    --surface-sub: #ede2c6;
    --text: #2e2416;
    --muted: #5a4b36;
    --border: #c8b896;
    --accent: #9c3a14;
    --accent-fg: #fbf6ea;
    --input-bg: #fbf6ea;
    --control-border: #7f6d52;
    --code-bg: #ede2c6;
    --btn-sec-bg: #ede2c6;
    --btn-sec-text: #2e2416;
    --btn-sec-border: #7f6d52;
    --btn-on-bg: #9c3a14;
    --btn-on-text: #fbf6ea;
    --btn-off-bg: #ede2c6;
    --btn-off-text: #2e2416;
    --btn-off-border: #7f6d52;
    --notice-bg: #ede2c6;
    --notice-border: #7f6d52;
    --notice-text: #2e2416;
    --state-ok-bg: #dce8d5;
    --state-ok-text: #1f542e;
    --state-err-bg: #f3d8dc;
    --state-err-text: #95104a;
    --err: #95104a;
    color-scheme: light;
  }}
  :root[data-theme="dark"] {{{_DARK_VARS}  }}
  @media (prefers-color-scheme: dark) {{
    :root:not([data-theme="light"]):not([data-theme="sepia"]) {{{_DARK_VARS}    }}
  }}
"""

THEME_INIT_SCRIPT = (
    "<script>"
    "(function(){try{"
    "var t=localStorage.getItem('phonelane_theme')||'system';"
    "if(['system','light','sepia','dark'].indexOf(t)<0)t='system';"
    "document.documentElement.setAttribute('data-theme',t);"
    "}catch(_){}})();"
    "</script>"
)

THEME_PICKER_HTML = (
    '<div class="theme-picker" role="group" aria-label="Appearance">'
    '<button type="button" class="theme-btn" data-theme-choice="system" aria-pressed="false">Auto</button>'
    '<button type="button" class="theme-btn" data-theme-choice="light" aria-pressed="false">Light</button>'
    '<button type="button" class="theme-btn" data-theme-choice="sepia" aria-pressed="false">Sepia</button>'
    '<button type="button" class="theme-btn" data-theme-choice="dark" aria-pressed="false">Dark</button>'
    "</div>"
)

THEME_BIND_SCRIPT = """
(function initThemePicker() {
  const valid = ['system', 'light', 'sepia', 'dark'];
  function applyTheme(choice) {
    const t = valid.includes(choice) ? choice : 'system';
    document.documentElement.setAttribute('data-theme', t);
    try { localStorage.setItem('phonelane_theme', t); } catch (_) {}
    document.querySelectorAll('.theme-btn').forEach(btn => {
      btn.setAttribute('aria-pressed', btn.dataset.themeChoice === t ? 'true' : 'false');
    });
  }
  let saved = 'system';
  try { saved = localStorage.getItem('phonelane_theme') || 'system'; } catch (_) {}
  applyTheme(saved);
  document.querySelectorAll('.theme-btn').forEach(btn => {
    btn.addEventListener('click', () => applyTheme(btn.dataset.themeChoice));
  });
})();
"""

CONTROL_STYLE = THEME_CSS + """
  *, *::before, *::after { box-sizing: border-box; }
  html, body { margin: 0; padding: 0; overflow-x: hidden; }
  body { font-family: -apple-system, system-ui, sans-serif; font-size: 16px; font-weight: 400; line-height: 1.5; max-width: 768px; margin: 0 auto; padding: 24px 16px 48px; background: var(--bg); color: var(--text); }
  h1, h2, strong, th, summary { font-weight: 600; }
  p { margin: 0 0 12px 0; overflow-wrap: anywhere; }
  p:last-child { margin-bottom: 0; }
  :focus-visible { outline: 3px solid var(--accent); outline-offset: 2px; }
  button:not(:disabled):hover, .btn:hover { filter: brightness(0.93); }
  button:not(:disabled):active, .btn:active { filter: brightness(0.84); }
  .header-bar { display: flex; justify-content: space-between; align-items: center; gap: 12px; flex-wrap: wrap; margin-bottom: 16px; }
  .header-bar h1 { margin: 0; font-size: 28px; line-height: 1.2; }
  .theme-picker { display: inline-flex; flex-wrap: wrap; gap: 4px; background: var(--surface-sub); border: 1px solid var(--control-border); border-radius: 8px; padding: 4px; }
  .theme-btn { border: 1px solid transparent; background: transparent; color: var(--muted); padding: 4px 12px; border-radius: 4px; cursor: pointer; font-size: 14px; font-weight: 600; }
  .theme-btn[aria-pressed="true"] { background: var(--surface); color: var(--accent); border-color: var(--accent); }
  .card { background: var(--surface); border: 1px solid var(--border); border-radius: 12px; padding: 16px; margin-bottom: 16px; min-width: 0; }
  .card-title { font-size: 20px; font-weight: 600; margin: 0 0 8px 0; }
  .row { display: flex; gap: 16px; align-items: flex-start; flex-wrap: wrap; }
  .row > div { min-width: 0; flex: 1 1 240px; }
  .qr-wrap { flex: 0 0 auto !important; }
  .qr-tile { display: inline-block; background: #ffffff; padding: 12px; border-radius: 12px; border: 1px solid var(--control-border); line-height: 0; max-width: 100%; }
  .qr-tile img { display: block; max-width: 100%; height: auto; }
  .action-row { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; margin: 0 0 16px 0; }
  #toggleBtn, #dnsToggleBtn { font-size: 20px; padding: 12px 24px; border: 1px solid transparent; border-radius: 8px; cursor: pointer; font-weight: 600; }
  .on { background: var(--btn-on-bg); color: var(--btn-on-text); }
  #toggleBtn.off, .off { background: var(--btn-off-bg); color: var(--btn-off-text); border: 1px solid var(--btn-off-border); }
  #dnsToggleBtn.off { background: var(--btn-off-bg); color: var(--btn-off-text); border: 1px solid var(--btn-off-border); }
  #toggleBtn:disabled, #dnsToggleBtn:disabled { opacity: 0.6; cursor: not-allowed; }
  .switch-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(280px, 1fr)); gap: 16px; }
  .switch-grid .card { margin-bottom: 16px; }
  .provider-list { list-style: none; padding: 0; margin: 0 0 12px 0; display: flex; flex-direction: column; gap: 8px; }
  .provider-item { display: flex; justify-content: space-between; align-items: center; gap: 12px; flex-wrap: wrap; padding: 8px 0; border-bottom: 1px solid var(--border); font-size: 14px; }
  .provider-item:last-child { border-bottom: 0; }
  .provider-meta { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; min-width: 0; }
  .provider-form { display: flex; gap: 8px; align-items: flex-end; flex-wrap: wrap; margin: 12px 0; }
  .dns-select { font-size: 14px; padding: 8px; border: 1px solid var(--control-border); border-radius: 8px; background: var(--input-bg); color: var(--text); max-width: 100%; min-width: 0; }
  .dns-control-row { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; }
  .dns-test-msg { display: block; font-size: 14px; margin-top: 4px; overflow-wrap: anywhere; }
  .dns-test-msg.ok { color: var(--state-ok-text); }
  .dns-test-msg.err { color: var(--state-err-text); }
  button.secondary { font-size: 14px; font-weight: 600; padding: 8px 12px; border-radius: 8px; border: 1px solid var(--btn-sec-border); background: var(--btn-sec-bg); color: var(--btn-sec-text); cursor: pointer; }
  textarea { display: block; width: 100%; box-sizing: border-box; font: inherit; font-size: 14px; padding: 8px; margin-top: 4px; border-radius: 8px; border: 1px solid var(--control-border); background: var(--surface); color: inherit; }
  .report-preview { font-size: 14px; white-space: pre-wrap; overflow-wrap: anywhere; border: 1px solid var(--border); border-radius: 8px; padding: 8px; }
  a.btn.secondary { font-size: 14px; font-weight: 600; padding: 8px 12px; border-radius: 8px; border: 1px solid var(--btn-sec-border); background: var(--btn-sec-bg); color: var(--btn-sec-text); text-decoration: none; }
  a.btn:not([href]) { opacity: 0.55; }
  .page-footer { text-align: center; font-size: 14px; padding: 8px 0 16px; }
  .page-footer a { color: var(--accent); }
  button.secondary:disabled { opacity: 0.55; cursor: not-allowed; }
  .notice { background: var(--notice-bg); border: 1px solid var(--notice-border); color: var(--notice-text); padding: 12px 16px; border-radius: 8px; margin-bottom: 16px; display: none; font-size: 14px; overflow-wrap: anywhere; }
  .notice.error { background: var(--state-err-bg); border-color: var(--err); color: var(--state-err-text); }
  .guide { font-size: 16px; font-weight: 400; margin: 0 0 16px 0; }
  code { background: var(--code-bg); color: var(--text); padding: 4px; border-radius: 4px; font-size: 14px; overflow-wrap: anywhere; word-break: break-word; }
  label.field-label { display: block; font-size: 14px; font-weight: 600; color: var(--text); margin-bottom: 4px; }
  .check-row { display: flex; align-items: flex-start; gap: 8px; margin-bottom: 4px; cursor: pointer; }
  .check-row input[type="checkbox"] { margin: 4px 0 0 0; width: 16px; height: 16px; flex: 0 0 auto; accent-color: var(--text); }
  .check-row span { min-width: 0; overflow-wrap: anywhere; }
  .subtitle { font-size: 14px; color: var(--muted); margin: 0 0 12px 24px; }
  input[type="number"], input[type="text"] { font-size: 16px; padding: 8px 12px; border: 1px solid var(--control-border); border-radius: 8px; background: var(--input-bg); color: var(--text); max-width: 100%; min-width: 0; }
  input[aria-invalid="true"] { border-color: var(--err); }
  .add-site-form { margin: 12px 0 16px 0; }
  .add-site-row { display: flex; gap: 8px; align-items: flex-end; flex-wrap: wrap; }
  .add-site-row input, .add-site-row select { width: 100%; }
  .field-error { color: var(--state-err-text); font-size: 14px; margin: 4px 0 0 0; display: none; overflow-wrap: anywhere; }
  .field-info { color: var(--muted); font-size: 14px; margin: 4px 0 0 0; display: none; overflow-wrap: anywhere; }
  .field-hint { color: var(--muted); font-size: 14px; margin: 0; overflow-wrap: anywhere; }
  .undo-bar { display: none; align-items: center; justify-content: space-between; gap: 12px; flex-wrap: wrap; background: var(--surface-sub); border: 1px solid var(--control-border); border-radius: 8px; padding: 8px 12px; margin-bottom: 12px; font-size: 14px; }
  .undo-actions { display: flex; gap: 8px; align-items: center; }
  .site-head { display: grid; grid-template-columns: minmax(0, 1.2fr) minmax(140px, 1.2fr) 72px minmax(72px, 0.7fr) minmax(148px, 1fr) auto; gap: 8px; padding: 8px 0; border-bottom: 1px solid var(--control-border); font-size: 14px; font-weight: 600; color: var(--muted); }
  .no-phone .site-head, .no-phone .site-row { grid-template-columns: minmax(0, 1.2fr) minmax(140px, 1.2fr) minmax(72px, 0.7fr) minmax(148px, 1fr) auto; }
  .no-phone .use-phone-col { display: none; }
  .site-list { display: flex; flex-direction: column; }
  .site-item { border-bottom: 1px solid var(--border); padding: 12px 0; }
  .site-item:last-child { border-bottom: 0; padding-bottom: 0; }
  .site-row { display: grid; grid-template-columns: minmax(0, 1.2fr) minmax(140px, 1.2fr) 72px minmax(72px, 0.7fr) minmax(148px, 1fr) auto; gap: 8px; align-items: center; }
  .site-phone { display: flex; align-items: center; gap: 8px; }
  .site-phone input[type="checkbox"] { width: 16px; height: 16px; accent-color: var(--text); }
  .site-main { display: flex; flex-direction: column; min-width: 0; }
  .site-name-wrap { min-width: 0; }
  .site-name { font-size: 16px; font-weight: 600; display: block; overflow-wrap: anywhere; }
  .site-domain { font-size: 14px; color: var(--muted); display: block; overflow-wrap: anywhere; }
  .site-usage { font-size: 14px; min-width: 0; overflow-wrap: anywhere; }
  .site-limit { min-width: 0; }
  .input-group { display: inline-flex; width: 100%; max-width: 192px; min-width: 0; }
  .input-group input { flex: 1 1 auto; min-width: 0; width: 88px; border-radius: 8px 0 0 8px; border-right: 0; padding: 8px; font-size: 14px; }
  .input-group button { border-radius: 0 8px 8px 0; flex: 0 0 auto; white-space: nowrap; }
  .site-expand { display: inline-flex; align-items: center; gap: 8px; white-space: nowrap; }
  .site-expand::before { content: ""; display: inline-block; width: 8px; height: 8px; border-right: 2px solid var(--muted); border-bottom: 2px solid var(--muted); transform: rotate(-45deg); }
  .site-expand[aria-expanded="true"]::before { transform: translateY(-2px) rotate(45deg); }
  .mobile-label { display: none; font-size: 14px; font-weight: 600; color: var(--muted); margin-bottom: 4px; }
  .site-details { margin-top: 12px; padding: 12px; background: var(--surface-sub); border-radius: 8px; }
  .site-details-top { display: flex; justify-content: space-between; align-items: center; gap: 12px; flex-wrap: wrap; margin-bottom: 8px; font-size: 14px; }
  .subhost-list { list-style: none; padding: 0; margin: 0; display: flex; flex-direction: column; gap: 8px; }
  .subhost-item { display: flex; justify-content: space-between; align-items: center; gap: 12px; flex-wrap: wrap; padding-top: 8px; border-top: 1px solid var(--border); font-size: 14px; }
  .subhost-left { display: flex; align-items: center; gap: 8px; min-width: 0; flex: 1 1 180px; }
  .subhost-left input[type="checkbox"] { width: 16px; height: 16px; flex: 0 0 auto; accent-color: var(--text); }
  .subhost-right { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; }
  .empty-state { font-size: 14px; color: var(--muted); padding: 12px 0; }
  .badge { display: inline-block; margin-top: 4px; padding: 4px 8px; border-radius: 4px; font-size: 14px; font-weight: 600; }
  .badge.ok { background: var(--state-ok-bg); color: var(--state-ok-text); }
  .badge.limit { background: var(--state-err-bg); color: var(--state-err-text); }
  .muted { color: var(--muted); font-size: 14px; }
  .field-grid { display: flex; gap: 16px; flex-wrap: wrap; align-items: flex-end; margin-bottom: 12px; }
  .field-box { display: flex; flex-direction: column; min-width: 0; flex: 1 1 180px; }
  .field-box input { width: 100%; }
  .log-list { margin: 8px 0 16px 0; padding-left: 16px; font-size: 14px; }
  .log-list li { margin-bottom: 8px; overflow-wrap: anywhere; }
  .log-head { display: flex; justify-content: space-between; align-items: center; gap: 12px; flex-wrap: wrap; margin-bottom: 8px; }
  details.card > summary { cursor: pointer; font-size: 16px; font-weight: 600; list-style: none; color: var(--text); display: flex; align-items: center; gap: 8px; }
  details.card > summary::-webkit-details-marker { display: none; }
  details.card > summary::before { content: ""; display: inline-block; width: 8px; height: 8px; border-right: 2px solid var(--muted); border-bottom: 2px solid var(--muted); transform: rotate(-45deg); flex: 0 0 auto; }
  details.card[open] > summary::before { transform: translateY(-2px) rotate(45deg); }
  details.card > .details-body { margin-top: 16px; }
  @media (max-width: 767px) {
    body { padding: 16px 12px 32px; }
    .site-head { display: none; }
    .site-row, .no-phone .site-row { grid-template-columns: minmax(0, 1fr); gap: 12px; align-items: stretch; }
    .mobile-label { display: block; }
    .input-group { max-width: 240px; }
    .site-expand { justify-self: start; }
  }
"""


def js_string_literal(value: str) -> str:
    """Encode a string as a JS literal safe inside an HTML <script> element."""
    return (
        json.dumps(value)
        .replace("<", "\\u003c")
        .replace(">", "\\u003e")
        .replace("&", "\\u0026")
    )


def render_pair_page(mac_ip: str, port: int, laptop_name: str = "") -> str:
    """Render the phone-side pairing page; reads secret from URL fragment in JS."""
    mac_json = js_string_literal(mac_ip)
    name_json = js_string_literal(laptop_name.strip())
    display_label = f"{laptop_name.strip()} ({mac_ip}:{port})" if laptop_name.strip() else f"{mac_ip}:{port}"
    return f"""<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Pair PhoneLane</title>
<style>{THEME_CSS}
  *, *::before, *::after {{ box-sizing: border-box; }}
  body {{ font-family: -apple-system, system-ui, sans-serif; font-size: 16px; font-weight: 400; line-height: 1.5; margin: 0; padding: 24px 16px; min-height: 100vh; display: flex; align-items: center; justify-content: center; background: var(--bg); color: var(--text); }}
  :focus-visible {{ outline: 3px solid var(--accent); outline-offset: 2px; }}
  button:not(:disabled):hover, .btn:hover {{ filter: brightness(0.93); }}
  button:not(:disabled):active, .btn:active {{ filter: brightness(0.84); }}
  .pair-card {{ width: 100%; max-width: 420px; background: var(--surface); border: 1px solid var(--border); border-radius: 12px; padding: 24px; }}
  h1 {{ margin: 0 0 8px 0; font-size: 28px; font-weight: 600; line-height: 1.2; }}
  .pair-next {{ margin: 0 0 24px 0; font-size: 16px; color: var(--muted); overflow-wrap: anywhere; }}
  .btn {{ display: block; text-align: center; padding: 12px 16px; margin: 0 0 12px 0; border-radius: 8px; text-decoration: none; font-weight: 600; font-size: 16px; }}
  .primary {{ background: var(--accent); color: var(--accent-fg); border: 1px solid transparent; }}
  .secondary {{ background: var(--btn-sec-bg); color: var(--btn-sec-text); border: 1px solid var(--btn-sec-border); }}
  .pair-details {{ margin-top: 16px; padding-top: 16px; border-top: 1px solid var(--border); font-size: 14px; }}
  .pair-details summary {{ cursor: pointer; font-weight: 600; color: var(--muted); list-style: none; display: flex; align-items: center; gap: 8px; }}
  .pair-details summary::-webkit-details-marker {{ display: none; }}
  .pair-details summary::before {{ content: ""; display: inline-block; width: 8px; height: 8px; border-right: 2px solid var(--muted); border-bottom: 2px solid var(--muted); transform: rotate(-45deg); flex: 0 0 auto; }}
  .pair-details[open] summary::before {{ transform: translateY(-2px) rotate(45deg); }}
  .pair-details code {{ display: block; margin-top: 8px; background: var(--code-bg); color: var(--text); padding: 8px; border-radius: 4px; overflow-wrap: anywhere; }}
  .err {{ color: var(--state-err-text); background: var(--state-err-bg); padding: 12px; border-radius: 8px; font-size: 14px; display: none; margin: 0 0 12px 0; }}
</style>
{THEME_INIT_SCRIPT}
</head>
<body>
  <main class="pair-card">
    <h1>This laptop</h1>
    <p class="pair-next">Install PhoneLane once, then open it to connect this laptop to your phone's mobile data.</p>
    <p id="noKey" class="err" role="alert">Missing pairing key. Scan the QR code on your laptop again.</p>
    <a id="downloadBtn" class="btn primary" href="/phonelane.apk">1. Download PhoneLane</a>
    <a id="openAppBtn" class="btn secondary" href="#">2. Open PhoneLane</a>
    <details class="pair-details">
      <summary>Connection details</summary>
      <code>{html.escape(display_label)}</code>
    </details>
  </main>
<script>
const hash = new URLSearchParams(location.hash.replace(/^#/, ''));
const k = hash.get('k') || '';
const laptopName = {name_json};
const dlBtn = document.getElementById('downloadBtn');
const openBtn = document.getElementById('openAppBtn');
function markStepTwoPrimary() {{
  dlBtn.className = 'btn secondary';
  openBtn.className = 'btn primary';
}}
if (k) {{
  let target = 'phonelane://pair?mac=' + encodeURIComponent({mac_json}) + '&port=' + {port} + '&k=' + encodeURIComponent(k);
  if (laptopName) target += '&name=' + encodeURIComponent(laptopName);
  openBtn.href = target;
  try {{ if (sessionStorage.getItem('phonelane_dl_tapped') === '1') markStepTwoPrimary(); }} catch (_) {{}}
  dlBtn.addEventListener('click', () => {{
    try {{ sessionStorage.setItem('phonelane_dl_tapped', '1'); }} catch (_) {{}}
    markStepTwoPrimary();
  }});
}} else {{
  openBtn.style.display = 'none';
  document.getElementById('noKey').style.display = 'block';
}}
</script>
</body>
</html>
"""


UPDATE_SCRIPT = """
function pollForRestart(oldBootId) {
  const waitForServer = async () => {
    try {
      const res = await fetch('/api/status');
      if (res.ok) {
        const data = await res.json();
        if (!oldBootId || (data.boot_id && data.boot_id !== oldBootId)) {
          location.reload();
          return;
        }
      }
    } catch (_) {}
    setTimeout(waitForServer, 400);
  };
  setTimeout(waitForServer, 400);
}

document.getElementById('restartBtn').addEventListener('click', async () => {
  if (refreshTimer) clearInterval(refreshTimer);
  const notice = document.getElementById('notice');
  notice.className = 'notice';
  notice.textContent = 'Restarting PhoneLane...';
  notice.style.display = 'block';
  const oldBootId = bootId;
  try {
    await fetch('/api/restart', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ csrf: CSRF }) });
  } catch (_) {}
  pollForRestart(oldBootId);
});

document.getElementById('checkUpdateBtn').addEventListener('click', async () => {
  const statusEl = document.getElementById('updateStatus');
  const applyBtn = document.getElementById('applyUpdateBtn');
  statusEl.textContent = 'Checking...';
  applyBtn.style.display = 'none';
  try {
    const res = await fetch('/api/update/check', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ csrf: CSRF })
    });
    const data = await res.json();
    if (!res.ok) { statusEl.textContent = data.error || 'Update check failed.'; return; }
    if (data.update_available) {
      if (data.is_git_checkout) {
        statusEl.textContent = `v${data.latest_version} available (git checkout: run git pull)`;
      } else {
        statusEl.textContent = `Update available: v${data.latest_version}`;
        applyBtn.style.display = 'inline-block';
      }
    } else {
      statusEl.textContent = `Up to date (v${data.current_version})`;
    }
  } catch (_) {
    statusEl.textContent = 'Update check failed.';
  }
});

document.getElementById('applyUpdateBtn').addEventListener('click', async () => {
  const statusEl = document.getElementById('updateStatus');
  const applyBtn = document.getElementById('applyUpdateBtn');
  const checkBtn = document.getElementById('checkUpdateBtn');
  if (refreshTimer) clearInterval(refreshTimer);
  statusEl.textContent = 'Downloading and installing update...';
  applyBtn.disabled = true; checkBtn.disabled = true;
  const oldBootId = bootId;
  try {
    const res = await fetch('/api/update/apply', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ csrf: CSRF })
    });
    const data = await res.json();
    if (!res.ok) {
      statusEl.textContent = data.error || 'Update failed.';
      applyBtn.disabled = false; checkBtn.disabled = false;
      refreshTimer = setInterval(refresh, 3000);
      return;
    }
    const notice = document.getElementById('notice');
    notice.className = 'notice';
    notice.textContent = `Updated to v${data.version}. Restarting PhoneLane...`;
    notice.style.display = 'block';
    pollForRestart(oldBootId);
  } catch (_) {
    statusEl.textContent = 'Update failed.';
    applyBtn.disabled = false; checkBtn.disabled = false;
    refreshTimer = setInterval(refresh, 3000);
  }
});
"""
