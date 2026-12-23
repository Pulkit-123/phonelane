"""Client-side JavaScript for the laptop page's Report a bug card."""

from __future__ import annotations

REPORT_SCRIPT_BODY = r"""
let reportId = null, reportTimer = null, reportSeq = 0;
async function reportPreview() {
  const seq = ++reportSeq;
  const data = await postJson('/api/report/preview', { note: document.getElementById('reportNote').value, id: reportId }, 'reportStatus');
  if (!data || seq !== reportSeq) return null;  // a newer keystroke owns the screen
  reportId = data.report.id;
  document.getElementById('reportPreview').textContent = data.text;
  document.getElementById('reportIssueLink').href = data.issue_url;
  document.getElementById('reportSendBtn').hidden = !data.can_send;
  document.getElementById('reportCannotSend').hidden = data.can_send;
  document.getElementById('reportRelay').hidden = !data.can_send;
  return data;
}
document.getElementById('reportCard').addEventListener('toggle', (e) => { if (e.target.open) reportPreview(); });
document.getElementById('reportNote').addEventListener('input', () => {
  clearTimeout(reportTimer);
  reportSeq++;
  document.getElementById('reportIssueLink').removeAttribute('href');  // never open text older than the box
  setMsg('reportStatus', '');
  reportTimer = setTimeout(reportPreview, 400);
});
document.getElementById('reportCopyBtn').addEventListener('click', async () => {
  const data = await reportPreview();
  if (!data) return;
  try {
    await navigator.clipboard.writeText(data.text);
    setMsg('reportStatus', 'Copied.');
  } catch (_) { setMsg('reportStatus', 'Could not copy. Select the text above and copy it.'); }
});
document.getElementById('reportSendBtn').addEventListener('click', async () => {
  const text = document.getElementById('reportPreview').textContent;
  if (await postJson('/api/report/send', { text }, 'reportStatus')) setMsg('reportStatus', 'Sent.');
});
"""
