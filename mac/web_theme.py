"""CSS variables and theme switcher assets for PhoneLane web pages."""

from __future__ import annotations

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

