"""CSS variables and theme switcher assets for PhoneLane web pages."""

from __future__ import annotations

import html
import json

_DARK_VARS = """
    --bg: #121417;
    --surface: #1b1f24;
    --surface-sub: #22272e;
    --text: #e6e8eb;
    --muted: #9aa0a6;
    --border: #2f363f;
    --accent: #8ab4f8;
    --input-bg: #15181c;
    --input-border: #3d4550;
    --code-bg: #262c34;
    --btn-sec-bg: #262c34;
    --btn-sec-text: #e6e8eb;
    --btn-sec-border: #3d4550;
    --btn-on-bg: #1e8e3e;
    --btn-on-text: #ffffff;
    --btn-off-bg: #262c34;
    --btn-off-text: #e6e8eb;
    --btn-off-border: #3d4550;
    --notice-bg: #332914;
    --notice-border: #b8860b;
    --notice-text: #f7e3af;
    --badge-bg: #1f334d;
    --badge-text: #8ab4f8;
    --badge-campus-bg: #193824;
    --badge-campus-text: #81c995;
    --badge-limit-bg: #452121;
    --badge-limit-text: #f28b82;
    --err: #f28b82;
    color-scheme: dark;
"""

THEME_CSS = f"""
  :root, :root[data-theme="light"] {{
    --bg: #f6f7f9;
    --surface: #ffffff;
    --surface-sub: #f1f3f6;
    --text: #111111;
    --muted: #5f6368;
    --border: #dde1e7;
    --accent: #1a73e8;
    --input-bg: #ffffff;
    --input-border: #bfc5ce;
    --code-bg: #eef1f4;
    --btn-sec-bg: #f1f3f4;
    --btn-sec-text: #1f1f1f;
    --btn-sec-border: #c4c7c5;
    --btn-on-bg: #188038;
    --btn-on-text: #ffffff;
    --btn-off-bg: #f1f3f4;
    --btn-off-text: #1f1f1f;
    --btn-off-border: #c4c7c5;
    --notice-bg: #fef7e0;
    --notice-border: #f9ab00;
    --notice-text: #3c2f00;
    --badge-bg: #e8f0fe;
    --badge-text: #1967d2;
    --badge-campus-bg: #e6f4ea;
    --badge-campus-text: #137333;
    --badge-limit-bg: #fce8e6;
    --badge-limit-text: #c5221f;
    --err: #d93025;
    color-scheme: light;
  }}
  :root[data-theme="sepia"] {{
    --bg: #f4ecd8;
    --surface: #fbf6ea;
    --surface-sub: #efe5ce;
    --text: #3b2f1e;
    --muted: #6e5d46;
    --border: #dfd2b5;
    --accent: #8c5a2b;
    --input-bg: #fdfaf1;
    --input-border: #c8b896;
    --code-bg: #eadfc7;
    --btn-sec-bg: #efe5ce;
    --btn-sec-text: #3b2f1e;
    --btn-sec-border: #c8b896;
    --btn-on-bg: #2e6f40;
    --btn-on-text: #fdfaf1;
    --btn-off-bg: #efe5ce;
    --btn-off-text: #3b2f1e;
    --btn-off-border: #c8b896;
    --notice-bg: #f5e6bd;
    --notice-border: #c58a1c;
    --notice-text: #3b2f1e;
    --badge-bg: #e6dcc4;
    --badge-text: #5c4827;
    --badge-campus-bg: #dce8d5;
    --badge-campus-text: #275a34;
    --badge-limit-bg: #f3d9d4;
    --badge-limit-text: #962c22;
    --err: #a5281b;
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
    '<div class="theme-picker" role="group" aria-label="Theme">'
    '<button type="button" class="theme-btn" data-theme-choice="system" aria-pressed="false">System</button>'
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
  body { font-family: -apple-system, system-ui, sans-serif; max-width: 720px; margin: 32px auto; padding: 0 16px; background: var(--bg); color: var(--text); }
  .header-bar { display: flex; justify-content: space-between; align-items: center; gap: 12px; flex-wrap: wrap; margin-bottom: 16px; }
  .header-bar h1 { margin: 0; font-size: 28px; }
  .theme-picker { display: inline-flex; gap: 2px; background: var(--surface-sub); border: 1px solid var(--border); border-radius: 10px; padding: 3px; }
  .theme-btn { border: 0; background: transparent; color: var(--muted); padding: 5px 10px; border-radius: 7px; cursor: pointer; font-size: 12px; font-weight: 600; }
  .theme-btn[aria-pressed="true"] { background: var(--surface); color: var(--text); box-shadow: 0 1px 2px rgba(0,0,0,0.12); }
  .card { background: var(--surface); border: 1px solid var(--border); border-radius: 14px; padding: 18px; margin-bottom: 16px; }
  .row { display: flex; gap: 20px; align-items: center; flex-wrap: wrap; }
  .qr-tile { display: inline-block; background: #ffffff; padding: 10px; border-radius: 12px; border: 1px solid var(--border); line-height: 0; }
  #toggleBtn { font-size: 20px; padding: 14px 28px; border: 1px solid transparent; border-radius: 10px; cursor: pointer; font-weight: 700; }
  .on { background: var(--btn-on-bg); color: var(--btn-on-text); }
  #toggleBtn.off, .off { background: var(--btn-off-bg); color: var(--btn-off-text); border: 1px solid var(--btn-off-border); }
  button.secondary { padding: 8px 14px; border-radius: 8px; border: 1px solid var(--btn-sec-border); background: var(--btn-sec-bg); color: var(--btn-sec-text); cursor: pointer; }
  .notice { background: var(--notice-bg); border: 1px solid var(--notice-border); color: var(--notice-text); padding: 10px 14px; border-radius: 10px; margin-bottom: 14px; display: none; }
  .guide { font-size: 16px; font-weight: 500; margin: 0 0 12px 0; }
  code { background: var(--code-bg); color: var(--text); padding: 3px 6px; border-radius: 4px; word-break: break-all; }
  input[type="number"], input[type="text"] { padding: 6px 8px; border: 1px solid var(--input-border); border-radius: 6px; background: var(--input-bg); color: var(--text); }
  input[type="checkbox"] { accent-color: var(--accent); }
  table { width: 100%; border-collapse: collapse; margin-top: 8px; font-size: 14px; }
  th, td { text-align: left; padding: 6px 4px; border-bottom: 1px solid var(--border); }
  tr.subrow { background: var(--surface-sub); }
  .badge { display: inline-block; padding: 2px 8px; border-radius: 10px; font-size: 12px; background: var(--badge-bg); color: var(--badge-text); }
  .badge.campus { background: var(--badge-campus-bg); color: var(--badge-campus-text); }
  .badge.limit { background: var(--badge-limit-bg); color: var(--badge-limit-text); }
  .muted { color: var(--muted); font-size: 13px; }
  details.card > summary { cursor: pointer; font-weight: 600; list-style: none; color: var(--text); }
  details.card > summary::-webkit-details-marker { display: none; }
  details.card > summary::before { content: "▸ "; color: var(--muted); }
  details.card[open] > summary::before { content: "▾ "; }
  details.card > .details-body { margin-top: 12px; }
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
  body {{ font-family: -apple-system, system-ui, sans-serif; margin: 24px; background: var(--bg); color: var(--text); }}
  .btn {{ display: block; text-align: center; padding: 14px 18px; margin: 14px 0;
         border-radius: 12px; text-decoration: none; font-weight: 600; font-size: 16px; }}
  .primary {{ background: var(--accent); color: var(--btn-on-text); }}
  .secondary {{ background: var(--btn-sec-bg); color: var(--btn-sec-text); border: 1px solid var(--btn-sec-border); }}
  .err {{ color: var(--err); display: none; }}
</style>
{THEME_INIT_SCRIPT}
</head>
<body>
  <h2>PhoneLane Pairing</h2>
  <p>Laptop: <strong>{html.escape(display_label)}</strong></p>
  <a class="btn secondary" href="/phonelane.apk">1. Download PhoneLane APK</a>
  <a id="openAppBtn" class="btn primary" href="#">2. Open PhoneLane</a>
  <p id="noKey" class="err">Missing pairing key in URL fragment. Re-scan the QR code.</p>
<script>
const hash = new URLSearchParams(location.hash.replace(/^#/, ''));
const k = hash.get('k') || '';
const laptopName = {name_json};
const btn = document.getElementById('openAppBtn');
if (k) {{
  let target = 'phonelane://pair?mac=' + encodeURIComponent({mac_json}) + '&port=' + {port} + '&k=' + encodeURIComponent(k);
  if (laptopName) target += '&name=' + encodeURIComponent(laptopName);
  btn.href = target;
}} else {{
  btn.style.display = 'none';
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
    if (!res.ok) { statusEl.textContent = data.error || 'Update check failed'; return; }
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
    statusEl.textContent = 'Update check failed';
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
      statusEl.textContent = data.error || 'Update failed';
      applyBtn.disabled = false; checkBtn.disabled = false;
      refreshTimer = setInterval(refresh, 3000);
      return;
    }
    const notice = document.getElementById('notice');
    notice.textContent = `Updated to v${data.version}. Restarting PhoneLane...`;
    notice.style.display = 'block';
    pollForRestart(oldBootId);
  } catch (_) {
    statusEl.textContent = 'Update failed';
    applyBtn.disabled = false; checkBtn.disabled = false;
    refreshTimer = setInterval(refresh, 3000);
  }
});
"""

