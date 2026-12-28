"""HTML templates for the PhoneLane laptop control page and phone pairing page."""

from __future__ import annotations

import html
import urllib.parse

import platform_support
from control_script import CONTROL_SCRIPT_BODY
from dns_script import DNS_SCRIPT_BODY
from report_script import REPORT_SCRIPT_BODY
from updater import VERSION
from web_theme import (
    CONTROL_STYLE,
    THEME_BIND_SCRIPT,
    THEME_INIT_SCRIPT,
    THEME_PICKER_HTML,
    UPDATE_SCRIPT,
    js_string_literal,
    render_pair_page,
)

__all__ = ["render_control_page", "render_pair_page"]

# The app's launcher icon (PKA Studios kit, phonelane/ic_launcher.svg).
FAVICON = "data:image/svg+xml," + urllib.parse.quote(
    '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1024 1024">'
    '<rect width="1024" height="1024" rx="230" fill="#12100F"/>'
    '<rect x="340" y="200" width="344" height="624" rx="96" fill="none" stroke="#F5F1EA" stroke-width="52"/>'
    '<rect x="396" y="336" width="232" height="76" rx="38" fill="#5C574F"/>'
    '<rect x="396" y="564" width="232" height="76" rx="38" fill="#E4572E"/>'
    '<path d="M466 462 L512 520 L558 462" stroke="#F5F1EA" stroke-width="44" stroke-linecap="round" stroke-linejoin="round" fill="none"/></svg>')


def _stopped_message(is_windows: bool | None = None) -> str:
    win = platform_support.IS_WINDOWS if is_windows is None else is_windows
    if win:
        return "PhoneLane has stopped and restored your settings. Open PhoneLane again from its folder (double-click it to start)."
    return "PhoneLane has stopped and restored your settings. Open PhoneLane again from its folder (right-click and choose Open if macOS asks)."


def _render_qr_block(qr_available: bool, pair_url: str = "") -> str:
    if qr_available:
        return '<div class="qr-tile"><img src="/qr.png" alt="Pairing QR code" width="220" height="220" onerror="this.parentNode.outerHTML=\'<p class=muted>QR code unavailable. Open the address below on your phone.</p>\'"></div>'
    escaped = html.escape(pair_url)
    link_part = f"<br><code>{escaped}</code>" if escaped else ""
    return (
        '<div class="notice" style="display:block">'
        "<strong>QR code unavailable:</strong> the pairing link exceeds QR capacity. "
        f"Open this link on your phone instead:{link_part}"
        "</div>"
    )


def _render_pair_card(pair_url: str, qr_available: bool, paired: bool) -> str:
    qr_block = _render_qr_block(qr_available, pair_url)
    open_attr = "" if paired else " open"
    return (
        f'  <details id="pairDetails" class="card"{open_attr} ontoggle="window.pairTouched=true">\n'
        "    <summary>Pairing QR &amp; controls</summary>\n"
        '    <div class="details-body row">\n'
        f'      <div class="qr-wrap">{qr_block}</div>\n'
        "      <div>\n"
        "        <p><strong>Scan this QR code with your phone</strong></p>\n"
        f"        <p><code>{html.escape(pair_url)}</code></p>\n"
        '        <p id="pairedInfo">Paired phone: checking...</p>\n'
        '        <p><button id="testBtn" class="secondary" type="button">'
        'Test connection via phone</button> <span id="testResult" class="muted" role="status"></span></p>\n'
        '        <p><button id="restartBtn" class="secondary" type="button">Restart</button> '
        '<button id="quitBtn" class="secondary" type="button">Quit</button></p>\n'
        '        <p id="quitError" class="field-error" role="alert"></p>\n'
        f'        <p>Version: <strong id="appVersion">{html.escape(VERSION)}</strong> '
        '<button id="checkUpdateBtn" class="secondary" type="button">Check for updates</button> '
        '<button id="applyUpdateBtn" class="secondary" type="button" style="display:none">'
        'Update and restart</button> <span id="updateStatus" class="muted" role="status"></span></p>\n'
        "      </div>\n"
        "    </div>\n"
        "  </details>\n"
    )


def _render_dns_providers_card() -> str:
    return (
        '  <section id="dnsProvidersCard" class="card">\n'
        '    <h2 class="card-title">DNS providers</h2>\n'
        '    <ul id="dnsProvidersList" class="provider-list"><li class="muted">Loading providers...</li></ul>\n'
        '    <div id="dnsUndoBar" class="undo-bar" role="status">\n'
        '      <span id="dnsUndoText"></span>\n'
        '      <div class="undo-actions">\n'
        '        <button id="dnsUndoBtn" class="secondary" type="button">Undo</button>\n'
        '        <button id="dnsDismissUndoBtn" class="secondary" type="button">Dismiss</button>\n'
        "      </div>\n"
        "    </div>\n"
        '    <form id="dnsProviderForm" class="provider-form" novalidate>\n'
        '      <div class="field-box"><label class="field-label" for="dnsProviderName">Name</label>'
        '<input id="dnsProviderName" type="text" maxlength="60" placeholder="e.g. NextDNS" autocomplete="off"></div>\n'
        '      <div class="field-box"><label class="field-label" for="dnsProviderAddr">Address</label>'
        '<input id="dnsProviderAddr" type="text" maxlength="512" placeholder="https://1.1.1.1/dns-query or dns.quad9.net" autocomplete="off"></div>\n'
        '      <button id="dnsProviderSaveBtn" class="secondary" type="submit">Save</button>\n'
        "    </form>\n"
        '    <p id="dnsProviderError" class="field-error" role="alert"></p>\n'
        '    <p class="muted">Built-in providers cannot be removed. The provider you pick learns the names you look up with it.</p>\n'
        "  </section>\n"
    )


def _render_sites_card(paired: bool) -> str:
    no_phone_cls = "" if paired else " no-phone"
    return (
        f'  <section id="sitesCard" class="card{no_phone_cls}">\n'
        '    <h2 class="card-title">Your sites</h2>\n'
        '    <p class="muted">Pick a Private DNS provider for any site<span class="use-phone-col">, or tick Use phone to send it over mobile data</span>.</p>\n'
        '    <form id="addHostForm" class="add-site-form" novalidate>\n'
        '      <div class="add-site-row">\n'
        '        <div class="field-box"><label class="field-label" for="manualHostInput">Site or URL</label>'
        '<input id="manualHostInput" type="text" placeholder="e.g. example.com" autocomplete="off"></div>\n'
        '        <div class="field-box"><label class="field-label" for="manualHostProvider">Private DNS</label>'
        '<select id="manualHostProvider" class="dns-select"><option value="">Network\'s DNS</option></select></div>\n'
        '        <button id="addHostBtn" class="secondary" type="submit">Add site</button>\n'
        "      </div>\n"
        '      <p id="addHostError" class="field-error" role="alert"></p>\n'
        '      <p id="addHostMsg" class="field-info" role="status"></p>\n'
        "    </form>\n"
        '    <div id="undoBar" class="undo-bar" role="status">\n'
        '      <span id="undoText"></span>\n'
        '      <div class="undo-actions">\n'
        '        <button id="undoRemoveBtn" class="secondary" type="button">Undo</button>\n'
        '        <button id="dismissUndoBtn" class="secondary" type="button">Dismiss</button>\n'
        "      </div>\n"
        "    </div>\n"
        '    <p id="sitesError" class="field-error" role="alert"></p>\n'
        '    <div class="site-head" aria-hidden="true"><span>Site</span><span>Private DNS</span>'
        '<span class="use-phone-col">Use phone</span><span>Today</span><span>Daily limit (MB)</span><span></span></div>\n'
        '    <div id="hostsBody" class="site-list"><p class="empty-state">Loading sites...</p></div>\n'
        "  </section>\n"
    )


def _render_secondary_details() -> str:
    return (
        '  <details id="timingsCard" class="card">\n'
        "    <summary>Timings &amp; daily limit</summary>\n"
        '    <div class="details-body">\n'
        '      <div class="field-grid">\n'
        '        <div class="field-box"><label class="field-label" for="restoreDelayInput">Restore delay (seconds)</label>'
        '<input id="restoreDelayInput" type="number" min="5" max="3600" placeholder="60"></div>\n'
        '        <div class="field-box"><label class="field-label" for="resetTimeInput">Auto-stop after (minutes)</label>'
        '<input id="resetTimeInput" type="number" min="1" max="180" placeholder="10"></div>\n'
        '        <button id="saveTimingsBtn" class="secondary" type="button">Save</button>\n'
        "      </div>\n"
        '      <p id="timingsError" class="field-error" role="alert"></p>\n'
        '      <div class="field-grid">\n'
        '        <div class="field-box"><label class="field-label" for="dailyLimitInput">Daily mobile data limit (MB)</label>'
        '<input id="dailyLimitInput" type="number" min="0" step="1"></div><span id="dailyNoLimit" class="muted">No limit</span>\n'
        '        <button id="saveDailyLimitBtn" class="secondary" type="button">Save</button>\n'
        "      </div>\n"
        '      <p id="dailyLimitError" class="field-error" role="alert"></p>\n'
        "    </div>\n"
        "  </details>\n"
        '  <details id="reportCard" class="card">\n'
        "    <summary>Report a bug</summary>\n"
        '    <div class="details-body">\n'
        '      <label class="field-label" for="reportNote">What went wrong?</label>\n'
        '      <textarea id="reportNote" rows="4" maxlength="2000"></textarea>\n'
        '      <p class="muted">Only the text below is sent. Addresses, links, emails and keys are removed, '
        "and no site names, laptop names or history are included. Check your note for people's names.</p>\n"
        '      <pre id="reportPreview" class="report-preview" aria-label="What will be sent"></pre>\n'
        '      <p class="muted"><span id="reportCannotSend">PhoneLane cannot send reports yet. </span>'
        '<span id="reportRelay" hidden>Send report goes through a Cloudflare relay into the developer\'s private '
        "GitHub repository. The relay sees your IP address. </span>"
        "GitHub issues are public and need a GitHub account. The text above reaches GitHub as soon as the page "
        "opens. A very long report is cut short there; Copy report has all of it.</p>\n"
        '      <div class="action-row"><button id="reportSendBtn" class="secondary" type="button" hidden>Send report</button>'
        '<a id="reportIssueLink" class="btn secondary" target="_blank" rel="noopener">Open GitHub issue</a>'
        '<button id="reportCopyBtn" class="secondary" type="button">Copy report</button></div>\n'
        '      <p id="reportStatus" class="muted" role="status"></p>\n'
        "    </div>\n"
        "  </details>\n"
        '  <details id="logsCard" class="card">\n'
        "    <summary>Logs</summary>\n"
        '    <div class="details-body">\n'
        '      <div class="log-head"><strong>Blocked sites log</strong> '
        '<button id="clearLogBtn" class="secondary" type="button">Clear log</button></div>\n'
        '      <ul id="blockedLog" class="log-list"></ul>\n'
        '      <p><strong>Event log</strong> <span class="muted">(last 20)</span></p>\n'
        '      <ul id="eventLog" class="log-list"></ul>\n'
        "    </div>\n"
        "  </details>\n"
        '  <details id="inspectorCard" class="card">\n'
        "    <summary>Recent connections &amp; network health</summary>\n"
        '    <div class="details-body">\n'
        '      <div class="field-grid">\n'
        '        <div class="field-box"><label class="field-label" for="healthHostInput">Site to check (optional)</label>'
        '<input id="healthHostInput" type="text" placeholder="example.com"></div>\n'
        '        <button id="healthCheckBtn" class="secondary" type="button">Check network</button>\n'
        "      </div>\n"
        '      <p id="healthVerdict" class="muted" role="status"></p>\n'
        '      <ul id="healthResults" class="log-list"></ul>\n'
        '      <div class="log-head"><strong>Recent connections</strong> '
        '<button id="refreshInspectorBtn" class="secondary" type="button">Refresh</button></div>\n'
        '      <ul id="inspectorList" class="log-list"></ul>\n'
        "    </div>\n"
        "  </details>\n"
        '  <details id="presetCard" class="card">\n'
        "    <summary>Share preset (JSON)</summary>\n"
        '    <div class="details-body">\n'
        '      <p class="muted">Export or import saved providers and site rules. Pairing keys and device details are never included.</p>\n'
        '      <div class="action-row"><button id="exportPresetBtn" class="secondary" type="button">Export current preset</button></div>\n'
        '      <label class="field-label" for="presetJsonInput">Preset JSON</label>\n'
        '      <textarea id="presetJsonInput" rows="6"></textarea>\n'
        '      <div class="action-row"><button id="previewPresetBtn" class="secondary" type="button">Preview</button>'
        '<button id="applyPresetBtn" class="secondary" type="button">Import</button></div>\n'
        '      <p id="presetStatus" class="muted" role="status"></p>\n'
        '      <p id="presetError" class="field-error" role="alert"></p>\n'
        "    </div>\n"
        "  </details>\n"
    )


def render_control_page(
    pair_url: str,
    qr_available: bool,
    csrf_token: str,
    *,
    paired: bool = True,
    is_windows: bool | None = None,
) -> str:
    pair_card = _render_pair_card(pair_url, qr_available, paired)
    providers_card = _render_dns_providers_card()
    sites_card = _render_sites_card(paired)
    middle_cards = (
        f"{providers_card}{sites_card}{pair_card}"
        if paired
        else f"{pair_card}{providers_card}{sites_card}"
    )
    secondary_cards = _render_secondary_details()
    toggle_disabled = "" if paired else " disabled"
    toggle_hint = "" if paired else "Pair a phone first using the QR code below."
    stopped_js = js_string_literal(_stopped_message(is_windows))
    script = CONTROL_SCRIPT_BODY.replace("INITIAL_PAIRED", "true" if paired else "false")
    return (
        '<!doctype html>\n<html lang="en">\n<head>\n<meta charset="utf-8">\n'
        '<meta name="viewport" content="width=device-width,initial-scale=1">\n'
        f'<title>PhoneLane</title>\n<link rel="icon" href="{FAVICON}">\n'
        f"<style>{CONTROL_STYLE}</style>\n"
        f"{THEME_INIT_SCRIPT}\n</head>\n<body>\n"
        '  <header class="header-bar"><h1>PhoneLane</h1>'
        f"{THEME_PICKER_HTML}</header>\n"
        '  <div id="notice" class="notice" role="status"></div>\n'
        '  <div id="restartBanner" class="notice" role="status"></div>\n'
        '  <main id="mainContent">\n'
        '  <div class="switch-grid">\n'
        '  <section id="dnsCard" class="card">\n'
        '    <h2 id="dnsCardTitle" class="card-title">Private DNS: off</h2>\n'
        '    <p id="dnsGuide" class="guide">Checking status...</p>\n'
        '    <div class="action-row"><button id="dnsToggleBtn" class="on" type="button">Start</button></div>\n'
        '    <p id="dnsEmptyHint" class="field-info" role="status"></p>\n'
        '    <p id="dnsToggleError" class="field-error" role="alert"></p>\n'
        '    <p class="muted">Private DNS changes only the address a name resolves to; it cannot undo a block on the connection itself. Only apps that use the proxy are covered (Claude Code, and browsers when ticked).</p>\n'
        '  </section>\n'
        '  <section id="statusCard" class="card">\n'
        '    <h2 id="statusCardTitle" class="card-title">Mobile data: off</h2>\n'
        '    <p id="plainGuide" class="guide">Checking status...</p>\n'
        f'    <div class="action-row"><button id="toggleBtn" class="on" type="button"{toggle_disabled}>Start</button>'
        f'<span id="toggleHint" class="field-hint">{html.escape(toggle_hint)}</span></div>\n'
        '    <p id="toggleError" class="field-error" role="alert"></p>\n'
        '    <p id="phoneStatus" class="muted">Checking phone...</p>\n'
        '    <p id="totalMobileUsage" class="muted">Nothing turned on yet</p>\n'
        "  </section>\n"
        "  </div>\n"
        '  <section id="browserCard" class="card">\n'
        '    <label class="check-row" for="browserProxy"><input id="browserProxy" type="checkbox">'
        "<span>Send browser traffic through PhoneLane too</span></label>\n"
        '    <p class="subtitle">Applies when Private DNS or Mobile data is on. Needed for other sites and to detect blocked sites.</p>\n'
        '  </section>\n'
        f"{middle_cards}"
        f"{secondary_cards}"
        "  </main>\n"
        '  <footer class="page-footer muted">Made by PKA Studios. <a href="https://github.com/sponsors/Pulkit-123" target="_blank" rel="noopener">Donate</a></footer>\n'
        f"<script>\nconst CSRF = {csrf_token!r};\nconst STOPPED_MESSAGE = {stopped_js};\n"
        f"{THEME_BIND_SCRIPT}\n{DNS_SCRIPT_BODY}\n{script}\n{REPORT_SCRIPT_BODY}\n{UPDATE_SCRIPT}\n"
        "(function(){\n"
        "  function byId(id){return document.getElementById(id);}\n"
        "  async function postJson(url,body){const r=await fetch(url,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(Object.assign({csrf:CSRF},body||{}))});return {ok:r.ok,data:await r.json()};}\n"
        "  async function loadInspector(){\n"
        "    const list=byId('inspectorList'); if(!list) return;\n"
        "    const r=await fetch('/api/inspector'); const d=await r.json();\n"
        "    list.innerHTML='';\n"
        "    (d.entries||[]).forEach(function(e){\n"
        "      const li=document.createElement('li');\n"
        "      const txt=document.createElement('span');\n"
        "      txt.textContent=e.host+' ['+e.channel+'] '+e.result+(e.matched_rule?' ('+e.matched_rule+')':'');\n"
        "      li.appendChild(txt);\n"
        "      if(e.channel!=='phone'){\n"
        "        const b=document.createElement('button'); b.type='button'; b.className='secondary'; b.textContent='Use phone';\n"
        "        b.onclick=async function(){await postJson('/api/hosts/add',{host:e.host}); await loadInspector();};\n"
        "        li.appendChild(document.createTextNode(' ')); li.appendChild(b);\n"
        "      }\n"
        "      list.appendChild(li);\n"
        "    });\n"
        "    if(!(d.entries||[]).length){const li=document.createElement('li');li.className='muted';li.textContent='No connections recorded yet.';list.appendChild(li);}\n"
        "  }\n"
        "  const refBtn=byId('refreshInspectorBtn'); if(refBtn) refBtn.onclick=loadInspector;\n"
        "  const inspCard=byId('inspectorCard'); if(inspCard) inspCard.addEventListener('toggle',function(){if(inspCard.open) loadInspector();});\n"
        "  const hcBtn=byId('healthCheckBtn');\n"
        "  if(hcBtn) hcBtn.onclick=async function(){\n"
        "    hcBtn.disabled=true; byId('healthVerdict').textContent='Checking...';\n"
        "    try{const res=await postJson('/api/health-check',{host:(byId('healthHostInput').value||'').trim()});\n"
        "      byId('healthVerdict').textContent=res.data.verdict||res.data.error||'Check failed.';\n"
        "      const ul=byId('healthResults'); ul.innerHTML='';\n"
        "      (res.data.checks||[]).forEach(function(c){const li=document.createElement('li');li.textContent=c.name+': '+(c.ok?'OK':'Failed')+' ('+c.detail+')';ul.appendChild(li);});\n"
        "    }finally{hcBtn.disabled=false;}\n"
        "  };\n"
        "  const expBtn=byId('exportPresetBtn'), preBtn=byId('previewPresetBtn'), appBtn=byId('applyPresetBtn');\n"
        "  if(expBtn) expBtn.onclick=async function(){const r=await fetch('/api/preset/export');const d=await r.json();byId('presetJsonInput').value=JSON.stringify(d,null,2);byId('presetStatus').textContent='Preset exported below.';byId('presetError').textContent='';};\n"
        "  if(preBtn) preBtn.onclick=async function(){byId('presetError').textContent='';const res=await postJson('/api/preset/import',{text:byId('presetJsonInput').value,preview:true});if(!res.ok){byId('presetError').textContent=res.data.error||'Invalid preset.';return;}byId('presetStatus').textContent='Ready: '+(res.data.providers||[]).length+' provider(s), '+(res.data.sites||[]).length+' site(s). Skipped: '+(res.data.skipped||[]).length;};\n"
        "  if(appBtn) appBtn.onclick=async function(){byId('presetError').textContent='';const res=await postJson('/api/preset/import',{text:byId('presetJsonInput').value,preview:false});if(!res.ok){byId('presetError').textContent=res.data.error||'Import failed.';return;}byId('presetStatus').textContent='Imported '+res.data.added_providers+' provider(s) and '+res.data.added_sites+' site(s).';};\n"
        "})();\n</script>\n"
        "</body>\n</html>\n"
    )
