"""Client-side JavaScript for Private DNS controls, providers list, and per-site testing."""

from __future__ import annotations

DNS_SCRIPT_BODY = r"""
let isDnsEnabled = false;
let lastRemovedProvider = null;
let lastDnsProvidersKey = '';
const dnsTestState = {};

function dnsProviders(data) {
  return (data && Array.isArray(data.dns_providers)) ? data.dns_providers : [];
}

function dnsProviderOptionsHtml(providers, selectedId, includeMixed) {
  let html = `<option value=""${selectedId === '' ? ' selected' : ''}>Network's DNS</option>`;
  if (includeMixed) {
    html += `<option value="__mixed__"${selectedId === '__mixed__' ? ' selected' : ''} disabled>Mixed</option>`;
  }
  for (const p of providers) {
    const pid = escapeHtml(p.id);
    html += `<option value="${pid}"${selectedId === p.id ? ' selected' : ''}>${escapeHtml(p.name)}</option>`;
  }
  return html;
}

function groupProviderSelection(g, siteProviders) {
  const hosts = (g.hosts || []).map(h => h.host).filter(Boolean);
  if (!hosts.length) return '';
  const vals = hosts.map(h => siteProviders[h] || '');
  const first = vals[0];
  return vals.every(v => v === first) ? first : '__mixed__';
}

function syncManualProviderSelect(providers) {
  const sel = document.getElementById('manualHostProvider');
  if (!sel) return;
  const key = JSON.stringify(providers.map(p => [p.id, p.name]));
  if (key === lastDnsProvidersKey) return;
  lastDnsProvidersKey = key;
  const prev = sel.value;
  sel.innerHTML = dnsProviderOptionsHtml(providers, prev, false);
  if (!providers.some(p => p.id === prev)) sel.value = '';
}

function renderDnsProviders(data) {
  const providers = dnsProviders(data);
  syncManualProviderSelect(providers);
  const list = document.getElementById('dnsProvidersList');
  if (!list) return;
  const dis = isStopped ? ' disabled' : '';
  list.innerHTML = providers.map(p => {
    const action = p.builtin
      ? '<span class="muted">Built-in</span>'
      : `<button class="secondary" type="button" data-action="remove-provider" data-id="${escapeHtml(p.id)}"${dis}>Remove</button>`;
    return `<li class="provider-item"><div class="provider-meta">` +
      `<strong>${escapeHtml(p.name)}</strong> ` +
      `<code>${escapeHtml(p.address)}</code></div>${action}</li>`;
  }).join('');
}

function updateDnsCard(data) {
  isDnsEnabled = !!data.dns_enabled;
  const title = document.getElementById('dnsCardTitle');
  const btn = document.getElementById('dnsToggleBtn');
  const guide = document.getElementById('dnsGuide');
  const emptyHint = document.getElementById('dnsEmptyHint');
  if (title) title.textContent = isDnsEnabled ? 'Private DNS: on' : 'Private DNS: off';
  if (btn) {
    btn.textContent = isDnsEnabled ? 'Stop' : 'Start';
    btn.className = isDnsEnabled ? 'off' : 'on';
    btn.disabled = isStopped;
  }
  if (guide) {
    guide.textContent = isDnsEnabled
      ? 'On. Sites with a provider use it for name lookups. Other sites use Network\'s DNS.'
      : 'Off. All sites use Network\'s DNS. Works with no phone paired.';
  }
  if (emptyHint) {
    const showEmpty = isDnsEnabled && !data.dns_any_site_assigned;
    emptyHint.textContent = showEmpty ? 'No site has a provider yet; pick one below.' : '';
    emptyHint.style.display = showEmpty ? 'block' : 'none';
  }
  renderDnsProviders(data);
}

function renderDnsCell(key, hostOrGroup, kind, selectedId, providers, displayLabel) {
  const slug = toSlug(key);
  const dis = isStopped ? ' disabled' : '';
  const dataAttr = kind === 'group'
    ? `data-group="${escapeHtml(hostOrGroup)}"`
    : `data-host="${escapeHtml(hostOrGroup)}"`;
  const testState = dnsTestState[key];
  const hasProvider = selectedId && selectedId !== '__mixed__';
  const testing = !!(testState && testState.testing);
  const testBtn = hasProvider
    ? `<button class="secondary" type="button" data-action="test-dns" ${dataAttr} data-provider="${escapeHtml(selectedId)}" data-key="${escapeHtml(key)}"${(isStopped || testing) ? ' disabled' : ''}>${testing ? 'Testing...' : 'Test'}</button>`
    : '';
  const testMsg = (testState && testState.message)
    ? `<span class="dns-test-msg ${testState.ok ? 'ok' : 'err'}" role="status">${escapeHtml(testState.message)}</span>`
    : '';
  return `<div class="site-dns"><label class="mobile-label" for="dns-${slug}">Private DNS</label>` +
    `<div class="dns-control-row"><select id="dns-${slug}" class="dns-select" data-action="set-dns" ${dataAttr} aria-label="Private DNS for ${escapeHtml(displayLabel)}"${dis}>` +
    `${dnsProviderOptionsHtml(providers, selectedId, selectedId === '__mixed__')}</select>${testBtn}</div>${testMsg}</div>`;
}

function showProviderUndo(payload) {
  lastRemovedProvider = payload;
  document.getElementById('dnsUndoText').textContent = `Removed ${payload.name}.`;
  document.getElementById('dnsUndoBar').style.display = 'flex';
}

function hideProviderUndo() {
  lastRemovedProvider = null;
  document.getElementById('dnsUndoBar').style.display = 'none';
}

document.getElementById('dnsToggleBtn').addEventListener('click', async () => {
  if (isStopped) return;
  const path = isDnsEnabled ? '/api/dns/off' : '/api/dns/on';
  const payload = isDnsEnabled ? {} : { browser_proxy: document.getElementById('browserProxy').checked };
  const ok = await postJson(path, payload, 'dnsToggleError');
  if (!ok) return;
  if (ok.settings_changed) {
    setMsg('restartBanner', 'Restart Claude Code if it is already open.');
  } else if (isDnsEnabled && !isActive) {
    setMsg('restartBanner', '');
  }
  await refresh();
});

document.getElementById('dnsProviderForm').addEventListener('submit', async (ev) => {
  ev.preventDefault();
  if (isStopped) return;
  const nameEl = document.getElementById('dnsProviderName');
  const addrEl = document.getElementById('dnsProviderAddr');
  const res = await postJson(
    '/api/dns/providers/add',
    { name: nameEl.value, address: addrEl.value },
    'dnsProviderError',
    'dnsProviderAddr'
  );
  if (!res) return;
  nameEl.value = '';
  addrEl.value = '';
  await refresh();
});

document.getElementById('dnsProviderAddr').addEventListener('input', () => {
  setMsg('dnsProviderError', '', 'dnsProviderAddr');
});

document.getElementById('dnsProvidersList').addEventListener('click', async (ev) => {
  const btn = ev.target.closest('button[data-action="remove-provider"]');
  if (!btn || isStopped) return;
  const pid = btn.dataset.id;
  const providers = dnsProviders(lastStatus);
  const meta = providers.find(p => p.id === pid);
  const res = await postJson('/api/dns/providers/remove', { id: pid }, 'dnsProviderError');
  if (!res) return;
  if (meta) {
    showProviderUndo({
      id: pid,
      name: meta.name,
      address: meta.address,
      affected_hosts: res.affected_hosts || []
    });
  }
  await refresh();
});

document.getElementById('dnsUndoBtn').addEventListener('click', async () => {
  if (!lastRemovedProvider || isStopped) return;
  const item = lastRemovedProvider;
  const res = await postJson('/api/dns/providers/restore', item, 'dnsProviderError');
  if (!res) return;
  hideProviderUndo();
  await refresh();
});

document.getElementById('dnsDismissUndoBtn').addEventListener('click', hideProviderUndo);

async function runSiteDnsTest(btn) {
  const key = btn.dataset.key;
  const host = btn.dataset.host || btn.dataset.group;
  let targetHost = host;
  if (!btn.dataset.host && btn.dataset.group && lastStatus) {
    const grp = (lastStatus.groups || []).find(g => g.group === btn.dataset.group);
    if (grp && grp.hosts && grp.hosts.length) targetHost = grp.hosts[0].host;
  }
  dnsTestState[key] = { testing: true, ok: false, message: 'Testing...' };
  if (lastStatus) renderHosts(lastStatus);
  const res = await postJson(
    '/api/dns/test',
    { host: targetHost, provider_id: btn.dataset.provider || '' },
    'sitesError'
  );
  if (res) {
    dnsTestState[key] = { testing: false, ok: !!res.ok, message: res.message || '' };
  } else {
    dnsTestState[key] = { testing: false, ok: false, message: 'Test failed.' };
  }
  if (lastStatus) renderHosts(lastStatus);
}
"""