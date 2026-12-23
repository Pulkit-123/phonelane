/* Cloudflare Worker relay for bug reports. Zero third-party deps. */

const MAX_BODY_BYTES = 2 * 1024 * 1024;
const MAX_REPORT_BYTES = 1024 * 1024;
const RATE_LIMIT_MAX = 10;
const RATE_LIMIT_WINDOW_MS = 60_000;
const RATE_LIMIT_PRUNE_AT = 1000;

const SECRET_STRING_RULES = [
  [/(\b[a-z][a-z0-9+.-]{0,30}:\/\/)[^\s\/@"']{1,200}:[^\s\/@"']{1,200}@/gi, "$1[removed]@"],
  [/\b(bearer)\s+[A-Za-z0-9._~+/=-]+/gi, "$1 [removed]"],
  [/\b(basic)\s+[A-Za-z0-9+/=]{8,}/gi, "$1 [removed]"],
  [/("(?:[^"]*(?:key|token|secret|password|cookie|authorization)[^"]*)"\s*:\s*)(?:"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*')/gi, '$1"[removed]"'],
  [/\b(authorization|set-cookie|cookie)(\s*[:=]\s*)[^\r\n]+/gi, "$1$2[removed]"],
  [/(\b[A-Za-z0-9_.-]*(?:key|token|secret|password|cookie|authorization)[A-Za-z0-9_.-]*\s*[:=]\s*)(?!\[removed\](?:$|[\s&,;"'\]}]))(?:"[^"]*"|'[^']*'|[^\s&,;"'\]}]+)/gi, "$1[removed]"],
  [/\b(?:gh[pousr]_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|sk-(?:proj-|ant-|live-|test-)?[A-Za-z0-9_-]{16,}|AKIA[0-9A-Z]{16}|xox[baprs]-[A-Za-z0-9-]{10,}|AIza[0-9A-Za-z_-]{20,}|eyJ[A-Za-z0-9_-]{8,}\.eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,})\b/g, "[removed]"],
    [/[A-Za-z0-9._%+-]{1,64}@[A-Za-z0-9-]{1,63}(?:\.[A-Za-z0-9-]{1,63}){1,4}/g, "[removed]"],
    [/(^|[^\w.:-])\+?\d(?:[ -]?\d){9,14}(?![\w.:-])/g, "$1[removed]"],
    [/\/(?:Users|home)\/[^\/\s"']{1,100}/g, "~"],
];

const ID_RE = /^\d{8}-\d{6}-[a-z0-9]{4}$/;
const APP_RE = /^[a-z0-9][a-z0-9_-]{0,63}$/i;
const REPO_RE = /^[A-Za-z0-9_.-]+\/[A-Za-z0-9_.-]+$/;
const PNG_B64_PREFIX = "iVBORw0KGgo";
const B64_RE = /^[A-Za-z0-9+/=]+$/;
const ALLOWED_PLATFORMS = new Set(["android", "web", "python"]);
const ALLOWED_FIELDS = new Set(["report", "screenshot", "page"]);

// shortcut: in-memory per-isolate limit, upgrade to Cloudflare Rate Limiting binding for cross-isolate enforcement.
const rateBuckets = new Map();

const SECURITY_HEADERS = {
  "Access-Control-Allow-Origin": "*",
  "Cache-Control": "no-store",
  "X-Content-Type-Options": "nosniff",
  "Content-Type": "application/json; charset=utf-8",
};

function jsonResponse(status, body, extraHeaders) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { ...SECURITY_HEADERS, ...extraHeaders },
  });
}

function getClientIp(request) {
  const cfIp = request.headers.get("CF-Connecting-IP");
  if (cfIp) return cfIp.trim();
  const fwd = request.headers.get("X-Forwarded-For");
  if (fwd) return fwd.split(",")[0].trim();
  return "unknown";
}

function redactNote(text) {
  let out = String(text || "");
  for (const [pattern, replacement] of SECRET_STRING_RULES) {
    out = out.replace(pattern, replacement);
  }
  return out;
}

function checkRateLimit(ip, nowMs = Date.now(), buckets = rateBuckets) {
  if (buckets.size >= RATE_LIMIT_PRUNE_AT) {
    for (const [key, val] of buckets) {
      if (nowMs - val.start >= RATE_LIMIT_WINDOW_MS) buckets.delete(key);
    }
  }
  const entry = buckets.get(ip);
  if (!entry || nowMs - entry.start >= RATE_LIMIT_WINDOW_MS) {
    buckets.set(ip, { start: nowMs, count: 1 });
    return { allowed: true, retryAfter: 0 };
  }
  if (entry.count >= RATE_LIMIT_MAX) {
    const retryAfter = Math.max(1, Math.ceil((RATE_LIMIT_WINDOW_MS - (nowMs - entry.start)) / 1000));
    return { allowed: false, retryAfter };
  }
  entry.count += 1;
  return { allowed: true, retryAfter: 0 };
}

function extractBoundary(contentType) {
  if (!contentType || !/^multipart\/form-data\s*;/i.test(contentType)) {
    return null;
  }
  const match = /boundary=(?:"([^"]+)"|([^;\s]+))/i.exec(contentType);
  const boundary = match ? (match[1] || match[2]) : null;
  if (!boundary || boundary.length > 70) return null;
  return boundary;
}

function checkDeclaredLength(lenHeader, maxBytes) {
  if (lenHeader === null) return null;
  const trimmed = lenHeader.trim();
  if (!/^\d+$/.test(trimmed)) {
    return { ok: false, status: 400, error: "invalid content-length" };
  }
  const declared = Number(trimmed);
  if (!Number.isSafeInteger(declared) || declared > maxBytes) {
    return { ok: false, status: 413, error: "payload too large" };
  }
  return null;
}

async function readBodyCapped(request, maxBytes = MAX_BODY_BYTES) {
  const lenError = checkDeclaredLength(request.headers.get("content-length"), maxBytes);
  if (lenError) return lenError;
  if (!request.body) {
    return { ok: false, status: 400, error: "empty body" };
  }
  const reader = request.body.getReader();
  const chunks = [];
  let total = 0;
  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      total += value.byteLength;
      if (total > maxBytes) {
        await reader.cancel();
        return { ok: false, status: 413, error: "payload too large" };
      }
      chunks.push(value);
    }
  } catch {
    return { ok: false, status: 400, error: "unreadable body" };
  }
  const merged = new Uint8Array(total);
  let offset = 0;
  for (const chunk of chunks) {
    merged.set(chunk, offset);
    offset += chunk.byteLength;
  }
  return { ok: true, bytes: merged };
}

function parsePartHeader(headerBlock) {
  const nameMatch = /content-disposition:[^\r\n]*\bname="([^"]+)"/i.exec(headerBlock);
  if (!nameMatch) return null;
  const filenameMatch = /\bfilename\s*=/i.exec(headerBlock);
  return { name: nameMatch[1], hasFilename: Boolean(filenameMatch) };
}

function parseMultipart(bytes, contentType) {
  const boundary = extractBoundary(contentType);
  if (!boundary) return { ok: false, status: 415, error: "expected multipart/form-data" };
  const text = new TextDecoder("utf-8", { fatal: false }).decode(bytes);
  const parts = text.split("--" + boundary);
  if (parts.length < 3 || !parts[parts.length - 1].startsWith("--")) {
    return { ok: false, status: 400, error: "malformed multipart body" };
  }

  const fields = Object.create(null);
  for (let i = 1; i < parts.length - 1; i += 1) {
    let part = parts[i];
    if (part.startsWith("--")) break;
    if (part.startsWith("\r\n")) part = part.slice(2);
    const sep = part.indexOf("\r\n\r\n");
    if (sep === -1) return { ok: false, status: 400, error: "malformed part" };
    const meta = parsePartHeader(part.slice(0, sep));
    if (!meta || !ALLOWED_FIELDS.has(meta.name)) {
      return { ok: false, status: 400, error: "unexpected field" };
    }
    if (meta.hasFilename || meta.name in fields) {
      return { ok: false, status: 400, error: "invalid or duplicate field" };
    }
    let body = part.slice(sep + 4);
    if (body.endsWith("\r\n")) body = body.slice(0, -2);
    fields[meta.name] = body;
  }
  return { ok: true, fields };
}

function validateReportText(reportText) {
  if (typeof reportText !== "string" || !reportText) {
    return { ok: false, status: 400, error: "missing report field" };
  }
  if (new TextEncoder().encode(reportText).byteLength > MAX_REPORT_BYTES) {
    return { ok: false, status: 413, error: "report too large" };
  }
  let parsed;
  try {
    parsed = JSON.parse(reportText);
  } catch {
    return { ok: false, status: 400, error: "invalid report json" };
  }
  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    return { ok: false, status: 400, error: "report must be object" };
  }
  if (parsed.schema !== 1) return { ok: false, status: 400, error: "unsupported schema" };
  if (typeof parsed.id !== "string" || !ID_RE.test(parsed.id)) {
    return { ok: false, status: 400, error: "invalid id" };
  }
  if (typeof parsed.app !== "string" || !APP_RE.test(parsed.app)) {
    return { ok: false, status: 400, error: "invalid app" };
  }
  if (!ALLOWED_PLATFORMS.has(parsed.platform)) {
    return { ok: false, status: 400, error: "invalid platform" };
  }
  return { ok: true, report: parsed };
}

function validateScreenshotBase64(value) {
  if (value === undefined) return { ok: true, base64: null };
  if (typeof value !== "string") return { ok: false, status: 400, error: "invalid png screenshot" };
  const cleaned = value.replace(/\s+/g, "");
  if (!cleaned.startsWith(PNG_B64_PREFIX) || !B64_RE.test(cleaned) || cleaned.length % 4 !== 0) {
    return { ok: false, status: 400, error: "invalid png screenshot" };
  }
  return { ok: true, base64: cleaned };
}

function resolveRepo(envRepos, app) {
  let map = envRepos;
  if (typeof envRepos === "string") {
    try {
      map = JSON.parse(envRepos);
    } catch {
      return { ok: false, status: 500, error: "invalid relay repo config" };
    }
  }
  if (!map || typeof map !== "object" || Array.isArray(map) || !Object.prototype.hasOwnProperty.call(map, app)) {
    return { ok: false, status: 403, error: "unknown app" };
  }
  const repo = map[app];
  if (typeof repo !== "string" || !REPO_RE.test(repo)) {
    return { ok: false, status: 500, error: "invalid repo mapping" };
  }
  return { ok: true, repo };
}

function utf8ToBase64(text) {
  const bytes = new TextEncoder().encode(text);
  let binary = "";
  for (let i = 0; i < bytes.length; i += 1) {
    binary += String.fromCharCode(bytes[i]);
  }
  return btoa(binary);
}

class UpstreamError extends Error {}

function githubHeaders(token) {
  return {
    Authorization: `Bearer ${token}`,
    Accept: "application/vnd.github+json",
    "Content-Type": "application/json",
    "User-Agent": "bugbutton-relay",
  };
}

// The app shows these words to the person, so each cause gets its own.
function upstreamReason(status) {
  if (status === 401 || status === 403) return "github token rejected";
  if (status === 404) return "github repo not found";
  return "upstream failed";
}

async function githubPutFile(fetchFn, repo, token, path, contentBase64, message) {
  const res = await fetchFn(`https://api.github.com/repos/${repo}/contents/${path}`, {
    method: "PUT",
    headers: githubHeaders(token),
    body: JSON.stringify({ message, content: contentBase64 }),
  });
  if (res.ok) return true;
  // 422 usually means an earlier try stored it. Look, so a refused file is never called sent.
  if (res.status === 422 && (await githubHasFile(fetchFn, repo, token, path))) return false;
  throw new UpstreamError(upstreamReason(res.status));
}

async function githubHasFile(fetchFn, repo, token, path) {
  const res = await fetchFn(`https://api.github.com/repos/${repo}/contents/${path}`, {
    method: "GET",
    headers: githubHeaders(token),
  });
  return res.ok;
}

async function githubCreateIssue(fetchFn, repo, token, report) {
  const safeNote = typeof report.note === "string" ? redactNote(report.note.trim()) : "";
  const noteTitle = safeNote ? safeNote.replace(/[\r\n]+/g, " ").slice(0, 80) : "no note";
  const title = `[${report.platform}] ${report.app} ${report.id}: ${noteTitle}`;
  const errCount = Array.isArray(report.capture_errors) ? report.capture_errors.length : 0;
  const body = [
    `ID: ${report.id}`,
    `App: ${report.app} (${report.version || "unknown"})`,
    `Platform: ${report.platform}`,
    `Time: ${report.time || "unknown"}`,
    `Files: reports/${report.id}/`,
    `Capture errors: ${errCount}`,
    "",
    safeNote,
  ].join("\n");
  const res = await fetchFn(`https://api.github.com/repos/${repo}/issues`, {
    method: "POST",
    headers: {
      Authorization: `Bearer ${token}`,
      Accept: "application/vnd.github+json",
      "Content-Type": "application/json",
      "User-Agent": "bugbutton-relay",
    },
    body: JSON.stringify({ title, body }),
  });
  return res;
}

async function commitToGitHub(fetchFn, repo, token, report, reportText, screenshotB64, pageHtml) {
  const basePath = `reports/${report.id}`;
  const msg = `bug report ${report.id}`;
  const put = (name, content) => githubPutFile(fetchFn, repo, token, `${basePath}/${name}`, content, msg);
  const isNew = await put("report.json", utf8ToBase64(reportText));
  // The report id is the once-only key: issue.txt marks that its issue was opened.
  if (!isNew && (await githubHasFile(fetchFn, repo, token, `${basePath}/issue.txt`))) return;
  if (screenshotB64) await put("screenshot.png", screenshotB64);
  if (pageHtml !== undefined) await put("page.html", utf8ToBase64(pageHtml));
  const res = await githubCreateIssue(fetchFn, repo, token, report);
  if (!res.ok) throw new UpstreamError(upstreamReason(res.status));
  // The issue exists now, so a failed marker must not fail the upload.
  await put("issue.txt", utf8ToBase64("opened")).catch(() => {});
}

export async function handleReport(request, env, options = {}) {
  const url = new URL(request.url);
  if (url.pathname !== "/report") return jsonResponse(404, { error: "not found" });
  if (request.method !== "POST") return jsonResponse(405, { error: "method not allowed" });

  const limit = checkRateLimit(getClientIp(request), options.nowMs, options.buckets);
  if (!limit.allowed) {
    return jsonResponse(
      429,
      { error: "rate limit exceeded" },
      { "Retry-After": String(limit.retryAfter) }
    );
  }
  if (!extractBoundary(request.headers.get("content-type"))) {
    return jsonResponse(415, { error: "expected multipart/form-data" });
  }
  const body = await readBodyCapped(request, MAX_BODY_BYTES);
  if (!body.ok) return jsonResponse(body.status, { error: body.error });

  const parsed = parseMultipart(body.bytes, request.headers.get("content-type"));
  if (!parsed.ok) return jsonResponse(parsed.status, { error: parsed.error });

  const reportCheck = validateReportText(parsed.fields.report);
  if (!reportCheck.ok) return jsonResponse(reportCheck.status, { error: reportCheck.error });

  const shotCheck = validateScreenshotBase64(parsed.fields.screenshot);
  if (!shotCheck.ok) return jsonResponse(shotCheck.status, { error: shotCheck.error });

  const repoCheck = resolveRepo(env?.REPOS, reportCheck.report.app);
  if (!repoCheck.ok) return jsonResponse(repoCheck.status, { error: repoCheck.error });

  if (!env?.GITHUB_TOKEN) return jsonResponse(503, { error: "relay not configured" });

  const fetchFn = options.fetchFn || globalThis.fetch;
  try {
    await commitToGitHub(
      fetchFn,
      repoCheck.repo,
      env.GITHUB_TOKEN,
      reportCheck.report,
      parsed.fields.report,
      shotCheck.base64,
      parsed.fields.page
    );
  } catch (err) {
    const reason = err instanceof UpstreamError ? err.message : "github unreachable";
    return jsonResponse(502, { error: reason });
  }
  return jsonResponse(201, { ok: true, delivered: true, id: reportCheck.report.id });
}

export default {
  fetch(request, env) {
    return handleReport(request, env);
  },
};

export {
  checkRateLimit,
  redactNote,
  parseMultipart,
  validateReportText,
  validateScreenshotBase64,
  resolveRepo,
  readBodyCapped,
};
