"""HTML templates for the PhoneLane laptop control page and phone pairing page."""

from __future__ import annotations

import html

import bug_report
import platform_support
from control_script import CONTROL_SCRIPT_BODY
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


def _render_sites_card() -> str:
    return (
        '  <section id="sitesCard" class="card">\n'
        '    <h2 class="card-title">Sites routed over mobile data</h2>\n'
        '    <p class="muted">Ticked sites use mobile data. <strong>Unticked sites use Wi-Fi, so a site this network blocks will stop working.</strong></p>\n'
        '    <form id="addHostForm" class="add-site-form" novalidate>\n'
        '      <label class="field-label" for="manualHostInput">Site or URL</label>\n'
        '      <div class="add-site-row">\n'
        '        <input id="manualHostInput" type="text" placeholder="e.g. example.com" autocomplete="off">\n'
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
        '    <div class="site-head" aria-hidden="true"><span>Site</span><span>Today</span><span>Daily limit (MB)</span><span></span></div>\n'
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
        '      <div class="action-row"><button id="reportSendBtn" class="secondary" type="button" hidden>Send report</button>'
        '<button id="reportCopyBtn" class="secondary" type="button">Copy report</button>'
        f'<a href="{bug_report.ISSUES_URL}" target="_blank" rel="noopener">Open a GitHub issue</a></div>\n'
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
    sites_card = _render_sites_card()
    middle_cards = f"{sites_card}{pair_card}" if paired else f"{pair_card}{sites_card}"
    secondary_cards = _render_secondary_details()
    toggle_disabled = "" if paired else " disabled"
    toggle_hint = "" if paired else "Pair a phone first using the QR code below."
    stopped_js = js_string_literal(_stopped_message(is_windows))
    script = CONTROL_SCRIPT_BODY.replace("INITIAL_PAIRED", "true" if paired else "false")
    return (
        '<!doctype html>\n<html lang="en">\n<head>\n<meta charset="utf-8">\n'
        '<meta name="viewport" content="width=device-width,initial-scale=1">\n'
        f"<title>PhoneLane</title>\n<style>{CONTROL_STYLE}</style>\n"
        f"{THEME_INIT_SCRIPT}\n</head>\n<body>\n"
        '  <header class="header-bar"><h1>PhoneLane</h1>'
        f"{THEME_PICKER_HTML}</header>\n"
        '  <div id="notice" class="notice" role="status"></div>\n'
        '  <main id="mainContent">\n'
        '  <section id="statusCard" class="card">\n'
        '    <p id="plainGuide" class="guide">Checking status...</p>\n'
        f'    <div class="action-row"><button id="toggleBtn" class="on" type="button"{toggle_disabled}>Start</button>'
        f'<span id="toggleHint" class="field-hint">{html.escape(toggle_hint)}</span></div>\n'
        '    <p id="toggleError" class="field-error" role="alert"></p>\n'
        '    <label class="check-row" for="browserProxy"><input id="browserProxy" type="checkbox">'
        "<span>Send browser traffic through PhoneLane too</span></label>\n"
        '    <p class="subtitle">Needed for other ticked sites and to detect blocked sites. Unticked sites stay on Wi-Fi.</p>\n'
        '    <p id="phoneStatus" class="muted">Checking phone...</p>\n'
        '    <p id="totalMobileUsage" class="muted">Nothing turned on yet</p>\n'
        "  </section>\n"
        f"{middle_cards}"
        f"{secondary_cards}"
        "  </main>\n"
        f"<script>\nconst CSRF = {csrf_token!r};\nconst STOPPED_MESSAGE = {stopped_js};\n"
        f"{THEME_BIND_SCRIPT}\n{script}\n{UPDATE_SCRIPT}\n</script>\n"
        "</body>\n</html>\n"
    )
