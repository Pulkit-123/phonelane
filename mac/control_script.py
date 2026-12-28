"""Client-side JavaScript for the PhoneLane laptop control page."""

from __future__ import annotations

CONTROL_SCRIPT_BODY = r"""
let isActive = false;
let isWantedOn = false;
let isPaired = INITIAL_PAIRED;
let isStopped = false;
let bootId = '';
let refreshTimer = null;
let lastStatus = null;
let lastRemoved = null;
const expandedGroups = new Set();
const EVENT_LABELS = { 'campus blocked': 'site blocked', 'campus back': 'site works on Wi-Fi', 'refused': 'refused: phone unreachable, Wi-Fi blocked' };

function formatBytes(n) {
  const val = Number(n) || 0;
  if (val < 1024) return Math.max(0, Math.floor(val)) + ' B';
  const kb = val / 1024;
  if (kb < 1024) return kb.toFixed(1).replace(/\.0$/, '') + ' KB';
  const mb = kb / 1024;
  if (mb < 1024) return mb.toFixed(2).replace(/\.?0+$/, '') + ' MB';
  return (mb / 1024).toFixed(2).replace(/\.?0+$/, '') + ' GB';
}

function escapeHtml(s) {
  return String(s || '').replace(/[&<>"']/g, c => (
    { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]
  ));
}

function toSlug(s) {
  return String(s || '').replace(/[^a-zA-Z0-9_-]/g, '_');
}

function setMsg(id, text, inputId) {
  const el = document.getElementById(id);
  if (!el) return;
  el.textContent = text || '';
  el.style.display = text ? 'block' : 'none';
  if (inputId) {
    const inp = document.getElementById(inputId);
    if (inp) {
      if (text) inp.setAttribute('aria-invalid', 'true');
      else inp.removeAttribute('aria-invalid');
    }
  }
}

function setInputIfIdle(id, val) {
  const el = document.getElementById(id);
  if (el && document.activeElement !== el) el.value = val;
}

async function postJson(path, body, errId, inputId) {
  if (errId) setMsg(errId, '', inputId);
  try {
    const res = await fetch(path, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ csrf: CSRF, ...body })
    });
    const data = await res.json();
    if (!res.ok) {
      setMsg(errId || 'sitesError', data.error || 'Request failed.', inputId);
      return null;
    }
    return data;
  } catch (_) {
    setMsg(errId || 'sitesError', 'Could not reach PhoneLane. Open PhoneLane again from its folder.', inputId);
    return null;
  }
}

function statusBadge(item) {
  if (item.campus_ok) return '<span class="badge ok">Works on Wi-Fi, so using Wi-Fi</span>';
  if (item.limit_reached) return '<span class="badge limit">Limit reached (using Wi-Fi)</span>';
  return '';
}

function domainSummary(g) {
  const list = (g.hosts || []).map(h => h.host).filter(Boolean);
  if (!list.length) return '';
  if (list.length === 1) return list[0];
  return list[0] + ' and ' + (list.length - 1) + ' more';
}

function renderSubHost(h, isClaude, providers, siteProviders) {
  const slug = toSlug(h.host);
  const eh = escapeHtml(h.host);
  const src = h.source === 'auto' ? 'detected automatically' : h.source === 'claude' ? 'built-in' : 'added manually';
  const dis = isStopped ? ' disabled' : '';
  const rm = isClaude ? '' : `<button class="secondary" type="button" data-action="remove-host" data-host="${eh}"${dis}>Remove</button>`;
  const chk = isPaired ? `<input id="chk-host-${slug}" type="checkbox" data-action="toggle-host" data-host="${eh}"${h.enabled ? ' checked' : ''}${dis} aria-label="Use phone for ${eh}">` : '';
  const dnsCell = renderDnsCell('h:' + h.host, h.host, 'host', siteProviders[h.host] || '', providers, h.host);
  return `<li class="subhost-item"><div class="subhost-left">${chk}` +
    `<span><code>${eh}</code> <span class="muted">${escapeHtml(src)}</span></span></div>` +
    `${dnsCell}<div class="subhost-right"><span>${formatBytes(h.bytes_today)}</span>${statusBadge(h)}${rm}</div></li>`;
}

function renderGroupItem(g, providers, siteProviders) {
  const slug = toSlug(g.group);
  const eg = escapeHtml(g.group);
  const displayName = g.is_claude ? 'Claude' : g.group;
  const open = expandedGroups.has(g.group);
  const count = (g.hosts || []).length;
  const countLabel = count + (count === 1 ? ' address' : ' addresses');
  const mbVal = g.limit_bytes > 0 ? (g.limit_bytes / (1024 * 1024)).toFixed(2).replace(/\.?0+$/, '') : '';
  const dis = isStopped ? ' disabled' : '';
  const rmGroup = g.is_claude ? '<span class="muted">Built-in group</span>' : `<button class="secondary" type="button" data-action="remove-group" data-group="${eg}"${dis}>Remove</button>`;
  const details = open
    ? `<div class="site-details"><div class="site-details-top"><span class="muted">${escapeHtml(countLabel)}</span>${rmGroup}</div>` +
      `<ul class="subhost-list">${(g.hosts || []).map(h => renderSubHost(h, g.is_claude, providers, siteProviders)).join('')}</ul></div>`
    : '';
  const dnsCell = renderDnsCell('g:' + g.group, g.group, 'group', groupProviderSelection(g, siteProviders), providers, displayName);
  const phoneCell = `<div class="site-phone use-phone-col"><input id="chk-grp-${slug}" type="checkbox" data-action="toggle-group" data-group="${eg}"${g.enabled ? ' checked' : ''}${dis} aria-label="Use phone for ${escapeHtml(displayName)}"><label class="mobile-label" for="chk-grp-${slug}">Use phone</label></div>`;
  return `<div class="site-item"><div class="site-row">` +
    `<div class="site-main"><span class="site-name">${escapeHtml(displayName)}</span><span class="site-domain">${escapeHtml(domainSummary(g))}</span></div>` +
    `${dnsCell}${phoneCell}` +
    `<div class="site-usage"><span class="mobile-label">Usage today</span>${formatBytes(g.bytes_today)}${statusBadge(g) ? '<br>' + statusBadge(g) : ''}</div>` +
    `<div class="site-limit"><label class="mobile-label" for="lim-grp-${slug}">Daily limit (MB)</label>` +
    `<div class="input-group"><input id="lim-grp-${slug}" type="number" min="0" step="1" value="${escapeHtml(mbVal)}" aria-label="Daily limit in MB for ${escapeHtml(displayName)}"${dis}>` +
    `<button class="secondary" type="button" data-action="save-limit" data-group="${eg}" data-input="lim-grp-${slug}" data-err="err-grp-${slug}"${dis}>Save</button></div>` +
    (mbVal === '' ? '<span class="muted">No limit</span>' : '') + `<p id="err-grp-${slug}" class="field-error" role="alert"></p></div>` +
    `<button class="secondary site-expand" type="button" data-action="expand" data-group="${eg}" aria-expanded="${open ? 'true' : 'false'}"${dis}>${open ? 'Hide' : 'Details'}</button>` +
    `</div>${details}</div>`;
}

function renderHosts(data) {
  const card = document.getElementById('sitesCard');
  if (card) card.classList.toggle('no-phone', !isPaired);
  const container = document.getElementById('hostsBody');
  const groups = data.groups || [];
  const providers = dnsProviders(data);
  const siteProviders = data.site_providers || {};
  const hasCustom = groups.some(g => !g.is_claude);
  const emptyNote = hasCustom ? '' : '<p class="empty-state">Add a site above to send it over mobile data</p>';
  if (!groups.length) { container.innerHTML = emptyNote; return; }
  const activeEl = document.activeElement;
  const activeId = activeEl && container.contains(activeEl) ? activeEl.id : '';
  const activeVal = activeId ? activeEl.value : '';
  container.innerHTML = emptyNote + groups.map(g => renderGroupItem(g, providers, siteProviders)).join('');
  if (activeId) {
    const restored = document.getElementById(activeId);
    if (restored) { restored.value = activeVal; restored.focus(); }
  }
}

function renderLog(data) {
  const list = document.getElementById('blockedLog');
  const entries = (data.blocked_log || []).slice().reverse();
  if (!entries.length) { list.innerHTML = '<li class="muted">No blocked sites recorded yet.</li>'; return; }
  list.innerHTML = entries.map(e => `<li><code>${escapeHtml(e.host)}</code>, ${escapeHtml(e.reason)} <span class="muted">(${new Date((e.ts || 0) * 1000).toLocaleTimeString()})</span></li>`).join('');
}
function renderEvents(data) {
  const list = document.getElementById('eventLog');
  if (!list) return;
  const entries = (data.events || []).slice().reverse();
  if (!entries.length) { list.innerHTML = '<li class="muted">No events recorded yet.</li>'; return; }
  list.innerHTML = entries.map(e => `<li><span class="muted">${escapeHtml(e.ts)}</span> <strong>${escapeHtml(EVENT_LABELS[e.event] || e.event)}</strong>${e.detail ? `, ${escapeHtml(e.detail)}` : ''}</li>`).join('');
}

function showUndo(payload) {
  lastRemoved = payload;
  document.getElementById('undoText').textContent = 'Removed ' + payload.label + '.';
  document.getElementById('undoBar').style.display = 'flex';
}

function hideUndo() {
  lastRemoved = null;
  document.getElementById('undoBar').style.display = 'none';
}

function syncCardOrder(paired) {
  const main = document.getElementById('mainContent');
  const pairCard = document.getElementById('pairDetails');
  const provCard = document.getElementById('dnsProvidersCard');
  const sitesCard = document.getElementById('sitesCard');
  if (!main || !pairCard || !sitesCard) return;
  if (!paired) {
    const target = provCard || sitesCard;
    if (pairCard.nextElementSibling !== target) main.insertBefore(pairCard, target);
    if (!window.pairTouched) pairCard.open = true;
  } else if (sitesCard.nextElementSibling !== pairCard) {
    main.insertBefore(pairCard, sitesCard.nextElementSibling);
  }
}

function setControlsDisabled(disabled) {
  isStopped = !!disabled;
  const main = document.getElementById('mainContent');
  if (!main) return;
  main.querySelectorAll('button, input, select, textarea').forEach(el => { el.disabled = disabled; });
}

function markStopped(message) {
  if (refreshTimer) clearInterval(refreshTimer);
  const notice = document.getElementById('notice');
  notice.className = 'notice';
  notice.textContent = message;
  notice.style.display = 'block';
  document.getElementById('plainGuide').textContent = 'Stopped.';
  const dg = document.getElementById('dnsGuide'); if (dg) dg.textContent = 'Stopped.';
  document.getElementById('phoneStatus').textContent = '';
  document.getElementById('totalMobileUsage').textContent = '';
  const loading = document.querySelector('#hostsBody .empty-state');
  if (loading) loading.textContent = 'Sites show here while PhoneLane is running.';
  setMsg('toggleHint', '');
  setControlsDisabled(true);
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
    guide.textContent = "Not paired yet. Scan the QR code with your phone's camera to pair.";
  } else if (data.active && data.phone_status && !data.phone_status.ok) {
    guide.textContent = 'Your phone has stopped answering, so ticked sites may not load. If it stays away, PhoneLane puts your normal settings back.';
  } else if (data.active) {
    guide.textContent = "Connected. Ticked sites go through your phone's mobile data. Everything else stays on Wi-Fi.";
  } else if (data.wanted_on) {
    guide.textContent = `Waiting for phone. Settings restored. Open PhoneLane on your phone (closes after ${data.reset_time_min || 10} min).`;
  } else {
    guide.textContent = 'Off. Using your normal network. Click Start to route ticked sites over mobile data.';
  }
}

function updateUsageViews(data) {
  setInputIfIdle('restoreDelayInput', data.restore_delay_s ?? 60);
  setInputIfIdle('resetTimeInput', data.reset_time_min ?? 10);
  const dailyMb = data.daily_limit_bytes > 0 ? String(Math.round(data.daily_limit_bytes / (1024 * 1024) * 100) / 100) : '';
  setInputIfIdle('dailyLimitInput', dailyMb);
  document.getElementById('dailyNoLimit').hidden = dailyMb !== '';
  const usageEl = document.getElementById('totalMobileUsage');
  if (!data.active && !data.wanted_on && !(data.total_bytes_today > 0)) {
    usageEl.textContent = 'Nothing turned on yet';
  } else {
    const limitNote = data.daily_limit_reached ? ' (daily limit reached, other sites using Wi-Fi)' : '';
    usageEl.textContent = `Mobile data today: ${formatBytes(data.total_bytes_today)}${limitNote}`;
  }
  renderHosts(data);
  renderLog(data);
  renderEvents(data);
}

async function refresh() {
  if (isStopped) return;
  let res;
  try { res = await fetch('/api/status'); } catch (_) { markStopped(STOPPED_MESSAGE); return; }
  const data = await res.json();
  lastStatus = data;
  if (window.macIp && window.macIp !== data.lan_ip) location.reload();
  if (bootId && data.boot_id && bootId !== data.boot_id) location.reload();
  window.macIp = data.lan_ip;
  bootId = data.boot_id || bootId;
  isActive = !!data.active;
  isWantedOn = !!data.wanted_on;
  isPaired = !!data.paired;
  updateDnsCard(data);
  syncCardOrder(isPaired);
  const sTitle = document.getElementById('statusCardTitle');
  if (sTitle) sTitle.textContent = isActive ? 'Mobile data: on' : 'Mobile data: off';
  const btn = document.getElementById('toggleBtn');
  const hint = document.getElementById('toggleHint');
  if (!isPaired) { btn.textContent = 'Start'; btn.className = 'on'; btn.disabled = true; hint.textContent = 'Pair a phone first using the QR code below.'; }
  else if (isActive) { btn.textContent = 'Stop'; btn.className = 'off'; btn.disabled = false; hint.textContent = ''; }
  else if (isWantedOn) { btn.textContent = 'Stop (waiting for phone)'; btn.className = 'off'; btn.disabled = false; hint.textContent = ''; }
  else { btn.textContent = 'Start'; btn.className = 'on'; btn.disabled = false; hint.textContent = ''; }
  if (data.active || data.dns_enabled || !window.browserTouched) document.getElementById('browserProxy').checked = !!data.browser_proxy;
  updateGuide(data);

  const notice = document.getElementById('notice');
  const refused = refusedMessage(data);
  if (refused) {
    notice.className = 'notice error'; notice.textContent = refused; notice.style.display = 'block';
  } else if (data.auto_restored_msg) {
    notice.className = 'notice'; notice.textContent = data.auto_restored_msg; notice.style.display = 'block';
  } else if (isWantedOn && !isActive) {
    notice.className = 'notice'; notice.textContent = 'Waiting for phone...'; notice.style.display = 'block';
  } else {
    notice.style.display = 'none';
  }
  document.getElementById('pairedInfo').textContent = data.phone_ip
    ? `Paired phone: ${data.phone_ip}:${data.proxy_port}` : 'Paired phone: Not paired yet';
  const ps = data.phone_status;
  if (refused) {
    document.getElementById('phoneStatus').textContent = refused;
  } else if (ps && ps.ok) {
    document.getElementById('phoneStatus').textContent = ps.cellularAvailable
      ? 'Phone connected and encrypted.'
      : 'Phone connected and encrypted. Mobile data is unavailable on the phone.';
    if (data.sites_not_sent) {
      document.getElementById('phoneStatus').textContent = 'The phone did not take your latest site list, so it is still using the old one. PhoneLane will try again.';
    }
  } else {
    document.getElementById('phoneStatus').textContent = ps && ps.error === 'Not paired yet'
      ? 'Not paired yet.'
      : 'Phone not reachable. Check that PhoneLane is started on your phone and both are on the same network.';
    if (data.refused_host) {
      document.getElementById('phoneStatus').textContent = `Phone not reachable, and this Wi-Fi blocks ${data.refused_host}, so PhoneLane refused it. Check that PhoneLane is started on your phone and both are on the same network.`;
    }
  }
  updateUsageViews(data);
}

document.getElementById('hostsBody').addEventListener('click', async (ev) => {
  const btn = ev.target.closest('button[data-action]');
  if (!btn || isStopped) return;
  const act = btn.dataset.action;
  if (act === 'expand') {
    const grp = btn.dataset.group;
    if (expandedGroups.has(grp)) expandedGroups.delete(grp); else expandedGroups.add(grp);
    if (lastStatus) renderHosts(lastStatus);
  } else if (act === 'save-limit') {
    const inp = document.getElementById(btn.dataset.input);
    const ok = await postJson('/api/limits', { group: btn.dataset.group, group_limit_mb: inp ? inp.value : '' }, btn.dataset.err, btn.dataset.input);
    if (ok) await refresh();
  } else if (act === 'test-dns') {
    await runSiteDnsTest(btn);
  } else if (act === 'remove-group') {
    const grpName = btn.dataset.group;
    const grp = (lastStatus && lastStatus.groups || []).find(g => g.group === grpName);
    const sp = (lastStatus && lastStatus.site_providers) || {};
    const snapshot = grp ? {
      label: grpName, group: grpName, group_limit_bytes: grp.limit_bytes || 0,
      hosts: (grp.hosts || []).map(h => ({ host: h.host, enabled: !!h.enabled, limit_bytes: h.limit_bytes || 0, provider_id: sp[h.host] || '' }))
    } : null;
    if (await postJson('/api/groups/remove', { group: grpName }, 'sitesError')) {
      if (snapshot && snapshot.hosts.length) showUndo(snapshot);
      await refresh();
    }
  } else if (act === 'remove-host') {
    const hostName = btn.dataset.host;
    const found = (lastStatus && lastStatus.hosts || []).find(h => h.host === hostName);
    const sp = (lastStatus && lastStatus.site_providers) || {};
    const snapshot = found ? { label: hostName, group: '', group_limit_bytes: 0, hosts: [{ host: hostName, enabled: !!found.enabled, limit_bytes: found.limit_bytes || 0, provider_id: sp[hostName] || '' }] } : null;
    if (await postJson('/api/hosts/remove', { host: hostName }, 'sitesError')) {
      if (snapshot) showUndo(snapshot);
      await refresh();
    }
  }
});

document.getElementById('hostsBody').addEventListener('change', async (ev) => {
  const inp = ev.target.closest('input[data-action], select[data-action]');
  if (!inp || isStopped) return;
  if (inp.dataset.action === 'toggle-group') {
    if (await postJson('/api/groups/toggle', { group: inp.dataset.group, enabled: inp.checked }, 'sitesError')) await refresh();
  } else if (inp.dataset.action === 'toggle-host') {
    if (await postJson('/api/hosts/toggle', { host: inp.dataset.host, enabled: inp.checked }, 'sitesError')) await refresh();
  } else if (inp.dataset.action === 'set-dns') {
    const payload = inp.dataset.group ? { group: inp.dataset.group, provider_id: inp.value } : { host: inp.dataset.host, provider_id: inp.value };
    if (await postJson('/api/dns/site', payload, 'sitesError')) await refresh();
  }
});

document.getElementById('hostsBody').addEventListener('keydown', (ev) => {
  if (ev.key !== 'Enter') return;
  const inp = ev.target.closest('input[type="number"]');
  if (!inp) return;
  ev.preventDefault();
  const saveBtn = inp.parentElement && inp.parentElement.querySelector('button[data-action="save-limit"]');
  if (saveBtn) saveBtn.click();
});

document.getElementById('undoRemoveBtn').addEventListener('click', async () => {
  if (!lastRemoved || isStopped) return;
  const item = lastRemoved;
  setMsg('sitesError', '');
  for (const h of item.hosts) {
    const added = await postJson('/api/hosts/add', { host: h.host }, 'sitesError');
    if (!added) return;
    if (!h.enabled) await postJson('/api/hosts/toggle', { host: h.host, enabled: false }, 'sitesError');
    if (h.limit_bytes > 0) await postJson('/api/limits', { site_host: h.host, site_limit_bytes: h.limit_bytes }, 'sitesError');
    if (h.provider_id) await postJson('/api/dns/site', { host: h.host, provider_id: h.provider_id }, 'sitesError');
  }
  if (item.group && item.group_limit_bytes > 0) {
    await postJson('/api/limits', { group: item.group, group_limit_bytes: item.group_limit_bytes }, 'sitesError');
  }
  hideUndo();
  await refresh();
});

document.getElementById('dismissUndoBtn').addEventListener('click', hideUndo);

document.getElementById('toggleBtn').addEventListener('click', async () => {
  if (isStopped) return;
  if (!isPaired) { setMsg('toggleHint', 'Pair a phone first using the QR code below.'); return; }
  const path = (isActive || isWantedOn) ? '/api/off' : '/api/on';
  const ok = await postJson(path, { browser_proxy: document.getElementById('browserProxy').checked }, 'toggleError');
  if (!ok) return;
  if (ok.settings_changed) setMsg('restartBanner', 'Restart Claude Code if it is already open.');
  else if ((isActive || isWantedOn) && !isDnsEnabled) setMsg('restartBanner', '');
  await refresh();
});

document.getElementById('browserProxy').addEventListener('change', async (ev) => {
  window.browserTouched = true;
  if (isActive) {
    if (await postJson('/api/on', { browser_proxy: ev.target.checked }, 'toggleError')) await refresh();
  } else if (isDnsEnabled) {
    if (await postJson('/api/dns/on', { browser_proxy: ev.target.checked }, 'dnsToggleError')) await refresh();
  }
});

document.getElementById('testBtn').addEventListener('click', async () => {
  const out = document.getElementById('testResult');
  out.style.display = 'inline';
  out.textContent = 'Testing...';
  const data = await postJson('/api/test', {}, 'testResult');
  if (data) {
    out.style.display = 'inline';
    out.textContent = `HTTP ${data.http_status} (${data.reachable ? 'reachable' : 'failed'}), path: ${data.path_used}`;
  }
});

document.getElementById('quitBtn').addEventListener('click', async () => {
  if (!confirm('Stop PhoneLane and restore your settings?')) return;
  setMsg('quitError', '');
  if (refreshTimer) clearInterval(refreshTimer);
  const ok = await postJson('/api/quit', {}, 'quitError');
  if (!ok) { refreshTimer = setInterval(refresh, 3000); return; }
  markStopped(STOPPED_MESSAGE);
});

document.getElementById('saveTimingsBtn').addEventListener('click', async () => {
  const ok = await postJson('/api/settings', {
    restore_delay_s: document.getElementById('restoreDelayInput').value,
    reset_time_min: document.getElementById('resetTimeInput').value
  }, 'timingsError', 'restoreDelayInput');
  if (ok) await refresh();
});

document.getElementById('saveDailyLimitBtn').addEventListener('click', async () => {
  const ok = await postJson('/api/limits', {
    daily_limit_mb: document.getElementById('dailyLimitInput').value
  }, 'dailyLimitError', 'dailyLimitInput');
  if (ok) await refresh();
});

document.getElementById('manualHostInput').addEventListener('input', () => {
  setMsg('addHostError', '', 'manualHostInput');
  setMsg('addHostMsg', '');
});

let addingHost = false;  // a second submit while one is in flight would report the site as an error
document.getElementById('addHostForm').addEventListener('submit', async (ev) => {
  ev.preventDefault();
  if (isStopped || addingHost) return;
  const inp = document.getElementById('manualHostInput');
  if (!inp.value.trim()) return;
  addingHost = true;
  try {
    setMsg('addHostMsg', '');
    const provSel = document.getElementById('manualHostProvider');
    const chosenPid = provSel ? provSel.value : '';
    const data = await postJson('/api/hosts/add', { host: inp.value }, 'addHostError', 'manualHostInput');
    if (!data) return;
    if (chosenPid) await postJson('/api/dns/site', { host: data.host, provider_id: chosenPid }, 'addHostError');
    inp.value = '';
    if (provSel) provSel.value = '';
    if (data.already_in_list) {
      const note = data.was_enabled
        ? `${data.host} is already in the list.`
        : `${data.host} is already in the list. Turned it back on.`;
      setMsg('addHostMsg', note);
    }
    await refresh();
  } finally {
    addingHost = false;
  }
});

document.getElementById('clearLogBtn').addEventListener('click', async () => {
  if (await postJson('/api/log/clear', {}, 'sitesError')) await refresh();
});

refresh();
refreshTimer = setInterval(refresh, 3000);
"""
