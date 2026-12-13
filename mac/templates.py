"""HTML templates for the PhoneLane Mac control page and Pixel pairing page."""

from __future__ import annotations

import html
import json

from web_theme import (
    CONTROL_STYLE,
    THEME_BIND_SCRIPT,
    THEME_CSS,
    THEME_INIT_SCRIPT,
    THEME_PICKER_HTML,
)

_CONTROL_SCRIPT_BODY = """
let isActive = false;
let isWantedOn = false;
let bootId = '';
let refreshTimer = null;
const expandedGroups = new Set();

function formatBytes(n) {
  if (!n || n < 1024) return (n || 0) + ' B';
  const kb = n / 1024;
  if (kb < 1024) return kb.toFixed(1) + ' KB';
  const mb = kb / 1024;
  if (mb < 1024) return mb.toFixed(2) + ' MB';
  return (mb / 1024).toFixed(2) + ' GB';
}

function setInputIfIdle(id, val) {
  const el = document.getElementById(id);
  if (el && document.activeElement !== el) el.value = val;
}

async function postJson(path, body) {
  const res = await fetch(path, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ csrf: CSRF, ...body })
  });
  const data = await res.json();
  if (!res.ok) alert(data.error || 'Request failed');
  return res.ok;
}

function statusBadge(item) {
  if (item.campus_ok) return '<span class="badge campus">campus access is back</span>';
  if (item.limit_reached) return '<span class="badge limit">limit reached (going direct)</span>';
  return '';
}

function renderHostSubRow(h, isClaude) {
  const eh = escapeHtml(h.host);
  const rm = isClaude ? '' : `<button class="secondary" type="button" onclick="removeHost('${eh}')">Remove</button>`;
  return `<tr class="subrow"><td><input type="checkbox" ${h.enabled ? 'checked' : ''} onchange="toggleHost('${eh}', this.checked)"></td><td style="padding-left:20px"><code>${eh}</code> <span class="muted">(${escapeHtml(h.source)})</span></td><td>${formatBytes(h.bytes_today)}</td><td></td><td>${statusBadge(h)}</td><td>${rm}</td></tr>`;
}

function renderHosts(data) {
  const tbody = document.getElementById('hostsBody');
  const rows = [];
  for (const g of (data.groups || [])) {
    const eg = escapeHtml(g.group);
    const open = expandedGroups.has(g.group);
    const mbVal = g.limit_bytes > 0 ? (g.limit_bytes / (1024 * 1024)).toFixed(1).replace(/\\.0$/, '') : '';
    const rmBtn = g.is_claude
      ? '<span class="muted">built-in</span>'
      : `<button class="secondary" type="button" onclick="removeGroup('${eg}')">Remove</button>`;
    rows.push(
      `<tr>` +
      `<td><input type="checkbox" ${g.enabled ? 'checked' : ''} onchange="toggleGroup('${eg}', this.checked)"></td>` +
      `<td><button class="secondary" type="button" onclick="toggleExpand('${eg}')">${open ? '▾' : '▸'}</button> ` +
      `<strong>${eg}</strong> <span class="muted">(${g.hosts.length} ${g.hosts.length === 1 ? 'address' : 'addresses'})</span></td>` +
      `<td>${formatBytes(g.bytes_today)}</td>` +
      `<td><input type="number" min="0" step="1" style="width:70px" id="lim-grp-${eg}" value="${mbVal}" placeholder="no limit"> ` +
      `<button class="secondary" type="button" onclick="saveGroupLimit('${eg}')">Set</button></td>` +
      `<td>${statusBadge(g)}</td>` +
      `<td>${rmBtn}</td>` +
      `</tr>`
    );
    if (open) {
      for (const h of (g.hosts || [])) rows.push(renderHostSubRow(h, g.is_claude));
    }
  }
  tbody.innerHTML = rows.join('');
}

function renderLog(data) {
  const list = document.getElementById('blockedLog');
  const entries = (data.blocked_log || []).slice().reverse();
  if (!entries.length) {
    list.innerHTML = '<li class="muted">No blocked hosts recorded yet.</li>';
    return;
  }
  list.innerHTML = entries.map(e => {
    const t = new Date((e.ts || 0) * 1000).toLocaleTimeString();
    return `<li><code>${escapeHtml(e.host)}</code> — ${escapeHtml(e.reason)} <span class="muted">(${t})</span></li>`;
  }).join('');
}

window.toggleExpand = (grp) => {
  if (expandedGroups.has(grp)) expandedGroups.delete(grp); else expandedGroups.add(grp);
  refresh();
};
window.toggleGroup = async (group, enabled) => { await postJson('/api/groups/toggle', { group, enabled }); await refresh(); };
window.removeGroup = async (group) => { await postJson('/api/groups/remove', { group }); await refresh(); };
window.saveGroupLimit = async (group) => {
  const el = document.getElementById('lim-grp-' + group);
  await postJson('/api/limits', { group, group_limit_mb: el ? el.value : '' });
  await refresh();
};
window.toggleHost = async (host, enabled) => { await postJson('/api/hosts/toggle', { host, enabled }); await refresh(); };
window.removeHost = async (host) => { await postJson('/api/hosts/remove', { host }); await refresh(); };

function escapeHtml(s) {
  return String(s || '').replace(/[&<>"']/g, c => (
    { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]
  ));
}

function renderEvents(data) {
  const list = document.getElementById('eventLog');
  if (!list) return;
  const entries = (data.events || []).slice().reverse();
  if (!entries.length) {
    list.innerHTML = '<li class="muted">No events recorded yet.</li>';
    return;
  }
  list.innerHTML = entries.map(e => {
    const detail = e.detail ? ` — ${escapeHtml(e.detail)}` : '';
    return `<li><span class="muted">${escapeHtml(e.ts)}</span> <strong>${escapeHtml(e.event)}</strong>${detail}</li>`;
  }).join('');
}

function updateRound3Views(data) {
  setInputIfIdle('restoreDelayInput', data.restore_delay_s ?? 60);
  setInputIfIdle('resetTimeInput', data.reset_time_min ?? 10);
  const dailyMb = data.daily_limit_bytes > 0 ? (data.daily_limit_bytes / (1024 * 1024)).toFixed(1).replace(/\\.0$/, '') : '';
  setInputIfIdle('dailyLimitInput', dailyMb);
  const limitNote = data.daily_limit_reached ? ' — DAILY LIMIT REACHED (non-Claude sites going direct)' : '';
  document.getElementById('totalMobileUsage').textContent =
    `Total mobile data today: ${formatBytes(data.total_bytes_today)}${limitNote}`;
  renderHosts(data);
  renderLog(data);
  renderEvents(data);
}

function setControlsDisabled(disabled) {
  for (const id of ['toggleBtn', 'testBtn', 'restartBtn', 'quitBtn', 'browserProxy']) {
    document.getElementById(id).disabled = disabled;
  }
}

function refusedMessage(data) {
  if (data.refused_reason === 'removed') {
    return 'Phone refused this laptop — it was removed on the phone. Re-scan the QR code to pair again.';
  }
  if (data.refused_reason === 'limit') {
    const used = data.laptop_bytes_today ? formatBytes(data.laptop_bytes_today) : '';
    const lim = data.laptop_limit_bytes ? formatBytes(data.laptop_limit_bytes) : '';
    return `Phone refused new connections — this laptop reached its daily mobile data limit${used && lim ? ` (${used} / ${lim})` : ''}.`;
  }
  return '';
}

function updateGuide(data) {
  const guide = document.getElementById('plainGuide');
  const refused = refusedMessage(data);
  if (refused) { guide.textContent = refused; return; }
  if (!data.paired) {
    guide.textContent = 'Not paired yet. Scan the QR code with your Pixel camera to pair.';
  } else if (data.active) {
    guide.textContent = `Connected. Claude goes through your Pixel's mobile data. Everything else stays on Wi-Fi.`;
  } else if (data.wanted_on) {
    guide.textContent = `Waiting for phone — settings restored. Open PhoneLane on your Pixel (auto-closes after ${data.reset_time_min || 10} min).`;
  } else {
    guide.textContent = 'Off — normal network. Click Turn ON to route Claude over mobile data.';
  }
}

async function refresh() {
  let res;
  try {
    res = await fetch('/api/status');
  } catch (_) {
    if (refreshTimer) clearInterval(refreshTimer);
    const notice = document.getElementById('notice');
    notice.textContent = 'PhoneLane has stopped and restored your settings. Double-click PhoneLane.command to start again.';
    notice.style.display = 'block';
    setControlsDisabled(true);
    return;
  }
  const data = await res.json();
  if (window.macIp && window.macIp !== data.lan_ip) location.reload();
  if (bootId && data.boot_id && bootId !== data.boot_id) location.reload();
  window.macIp = data.lan_ip;
  bootId = data.boot_id || bootId;
  isActive = !!data.active;
  isWantedOn = !!data.wanted_on;
  const btn = document.getElementById('toggleBtn');
  if (isActive) {
    btn.textContent = 'Turn OFF';
    btn.className = 'off';
  } else if (isWantedOn) {
    btn.textContent = 'Turn OFF (Waiting for phone)';
    btn.className = 'off';
  } else {
    btn.textContent = 'Turn ON';
    btn.className = 'on';
  }
  if (data.active || !window.browserTouched) {
    document.getElementById('browserProxy').checked = !!data.browser_proxy;
  }
  updateGuide(data);

  const notice = document.getElementById('notice');
  const refused = refusedMessage(data);
  if (refused) {
    notice.textContent = refused; notice.style.display = 'block';
  } else if (data.auto_restored_msg) {
    notice.textContent = data.auto_restored_msg; notice.style.display = 'block';
  } else if (isWantedOn && !isActive) {
    notice.textContent = 'Waiting for phone...'; notice.style.display = 'block';
  } else {
    notice.style.display = 'none';
  }
  const pd = document.getElementById('pairDetails');
  if (pd && !data.paired && !window.pairTouched) pd.open = true;
  document.getElementById('pairedInfo').textContent = data.phone_ip
    ? `Paired phone: ${data.phone_ip}:${data.proxy_port}` : 'Paired phone: Not paired yet';
  const ps = data.phone_status;
  if (refused) {
    document.getElementById('phoneStatus').textContent = refused;
  } else if (ps && ps.ok) {
    document.getElementById('phoneStatus').textContent =
      `Phone connected, link encrypted${ps.cellularAvailable ? '' : ' · mobile data unavailable on phone'}`;
  } else {
    document.getElementById('phoneStatus').textContent = 'Phone: ' + (ps && ps.error ? ps.error : 'not connected');
  }
  updateRound3Views(data);
}

document.getElementById('toggleBtn').addEventListener('click', async () => {
  const path = (isActive || isWantedOn) ? '/api/off' : '/api/on';
  const body = { csrf: CSRF, browser_proxy: document.getElementById('browserProxy').checked };
  const res = await fetch(path, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body)
  });
  const data = await res.json();
  if (!res.ok) alert(data.error || 'Request failed');
  await refresh();
});

document.getElementById('browserProxy').addEventListener('change', async (ev) => {
  window.browserTouched = true;
  if (!isActive) return;
  const res = await fetch('/api/on', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ csrf: CSRF, browser_proxy: ev.target.checked })
  });
  if (!res.ok) alert((await res.json()).error || 'Request failed');
  await refresh();
});

document.getElementById('testBtn').addEventListener('click', async () => {
  const out = document.getElementById('testResult');
  out.textContent = 'Testing...';
  const res = await fetch('/api/test', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ csrf: CSRF })
  });
  const data = await res.json();
  if (!res.ok) {
    out.textContent = data.error || 'Test failed';
    return;
  }
  out.textContent = `HTTP ${data.http_status} (${data.reachable ? 'reachable' : 'failed'}), path: ${data.path_used}`;
});

document.getElementById('restartBtn').addEventListener('click', async () => {
  if (refreshTimer) clearInterval(refreshTimer);
  const notice = document.getElementById('notice');
  notice.textContent = 'Restarting PhoneLane...';
  notice.style.display = 'block';
  const oldBootId = bootId;
  try {
    await fetch('/api/restart', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ csrf: CSRF }) });
  } catch (_) {}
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
});

document.getElementById('quitBtn').addEventListener('click', async () => {
  if (!confirm('Stop PhoneLane and restore your settings?')) return;
  if (refreshTimer) clearInterval(refreshTimer);
  const res = await fetch('/api/quit', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ csrf: CSRF })
  });
  if (!res.ok) {
    const data = await res.json();
    alert(data.error || 'Quit failed');
    refreshTimer = setInterval(refresh, 3000);
    return;
  }
  const notice = document.getElementById('notice');
  notice.textContent = 'PhoneLane has stopped and settings were restored. Double-click PhoneLane.command to start again.';
  notice.style.display = 'block';
  setControlsDisabled(true);
});

document.getElementById('saveTimingsBtn').addEventListener('click', async () => {
  const ok = await postJson('/api/settings', {
    restore_delay_s: document.getElementById('restoreDelayInput').value,
    reset_time_min: document.getElementById('resetTimeInput').value
  });
  if (ok) await refresh();
});

document.getElementById('saveDailyLimitBtn').addEventListener('click', async () => {
  const ok = await postJson('/api/limits', {
    daily_limit_mb: document.getElementById('dailyLimitInput').value
  });
  if (ok) await refresh();
});

document.getElementById('addHostBtn').addEventListener('click', async () => {
  const inp = document.getElementById('manualHostInput');
  const ok = await postJson('/api/hosts/add', { host: inp.value });
  if (ok) {
    inp.value = '';
    await refresh();
  }
});

document.getElementById('clearLogBtn').addEventListener('click', async () => {
  await postJson('/api/log/clear', {});
  await refresh();
});

refresh();
refreshTimer = setInterval(refresh, 3000);
"""


def render_pair_page(mac_ip: str, port: int, laptop_name: str = "") -> str:
    """Render the phone-side pairing page; reads secret from URL fragment in JS."""
    mac_json = json.dumps(mac_ip)
    name_json = json.dumps(laptop_name.strip())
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


def _render_qr_block(qr_available: bool, pair_url: str = "") -> str:
    if qr_available:
        return '<div class="qr-tile"><img src="/qr.png" alt="Pairing QR" width="220" height="220"></div>'
    escaped = html.escape(pair_url)
    link_part = f"<br><code>{escaped}</code>" if escaped else ""
    return (
        '<div class="notice" style="display:block">'
        "<strong>QR code unavailable:</strong> the pairing link exceeds QR capacity. "
        f"Open this link on your phone instead:{link_part}"
        "</div>"
    )


def _render_tucked_sections(pair_url: str, qr_available: bool) -> str:
    qr_block = _render_qr_block(qr_available, pair_url)
    return (
        '  <details id="pairDetails" class="card" ontoggle="window.pairTouched=true">\n'
        "    <summary>Pairing QR &amp; Controls</summary>\n"
        '    <div class="details-body row">\n'
        f"      <div>{qr_block}</div>\n"
        "      <div>\n"
        "        <p><strong>Scan QR on Pixel</strong></p>\n"
        f"        <p><code>{html.escape(pair_url)}</code></p>\n"
        '        <p id="pairedInfo">Paired phone: checking...</p>\n'
        '        <p><button id="testBtn" class="secondary" type="button">'
        'Test connection via phone</button> <span id="testResult"></span></p>\n'
        '        <p><button id="restartBtn" class="secondary" type="button">Restart</button> '
        '<button id="quitBtn" class="secondary" type="button">Quit</button></p>\n'
        "      </div>\n"
        "    </div>\n"
        "  </details>\n"
        '  <details class="card">\n'
        "    <summary>Timings &amp; Daily Limit</summary>\n"
        '    <div class="details-body">\n'
        '      <p>Restore delay (s): <input id="restoreDelayInput" type="number" min="5" max="3600" style="width:70px"> '
        'Reset time (min): <input id="resetTimeInput" type="number" min="1" max="180" style="width:70px"> '
        '<button id="saveTimingsBtn" class="secondary" type="button">Save timers</button></p>\n'
        '      <p>Daily mobile limit (MB, blank = unlimited): <input id="dailyLimitInput" type="number" min="0" step="1" style="width:80px"> '
        '<button id="saveDailyLimitBtn" class="secondary" type="button">Save limit</button></p>\n'
        "    </div>\n"
        "  </details>\n"
        '  <details class="card">\n'
        "    <summary>Logs</summary>\n"
        '    <div class="details-body">\n'
        '      <p><strong>Campus-Blocked Log</strong> <button id="clearLogBtn" class="secondary" type="button">Clear log</button></p>\n'
        '      <ul id="blockedLog"></ul>\n'
        '      <p><strong>Event Log</strong> <span class="muted">(last 20)</span></p>\n'
        '      <ul id="eventLog"></ul>\n'
        "    </div>\n"
        "  </details>\n"
    )


def render_control_page(pair_url: str, qr_available: bool, csrf_token: str) -> str:
    tucked = _render_tucked_sections(pair_url, qr_available)
    return (
        '<!doctype html>\n<html lang="en">\n<head>\n<meta charset="utf-8">\n'
        f"<title>PhoneLane</title>\n<style>{CONTROL_STYLE}</style>\n"
        f"{THEME_INIT_SCRIPT}\n</head>\n<body>\n"
        '  <div class="header-bar"><h1>PhoneLane</h1>'
        f"{THEME_PICKER_HTML}</div>\n"
        '  <div id="notice" class="notice"></div>\n'
        '  <div class="card">\n'
        '    <p id="plainGuide" class="guide">Checking status...</p>\n'
        '    <p><button id="toggleBtn" class="on" type="button">Turn ON</button></p>\n'
        '    <p><label><input id="browserProxy" type="checkbox"> '
        "route my browser too (needed to catch blocked sites such as poki.com)</label></p>\n"
        '    <p id="phoneStatus" class="muted">Checking the phone...</p>\n'
        '    <p id="totalMobileUsage" class="muted">Total mobile data today: 0 B</p>\n'
        "  </div>\n"
        '  <div class="card">\n'
        "    <p><strong>Sites Routed Over Mobile Data</strong></p>\n"
        '    <p>Ticked sites use mobile data. <strong>Unticking Claude may stop it working while campus blocks it.</strong></p>\n'
        '    <p><input id="manualHostInput" type="text" placeholder="Paste URL or domain (e.g. https://poki.com/...)" style="width:70%"> '
        '<button id="addHostBtn" class="secondary" type="button">Add site</button></p>\n'
        "    <table><thead><tr><th>On</th><th>Site</th><th>Today</th><th>Limit (MB)</th><th>Note</th><th></th></tr></thead>"
        '<tbody id="hostsBody"></tbody></table>\n'
        "  </div>\n"
        f"{tucked}"
        f"<script>\nconst CSRF = {csrf_token!r};\n{THEME_BIND_SCRIPT}\n{_CONTROL_SCRIPT_BODY}\n</script>\n"
        "</body>\n</html>\n"
    )
