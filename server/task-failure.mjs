// Classify in memory; never forward provider response bodies or billing credentials.
export function classifyError(error) {
  if (!error) return '';
  const message = typeof error === 'string'
    ? error
    : JSON.stringify({ code: error.codexErrorInfo ?? error.code, message: error.message, details: error.additionalDetails });
  if (/context.?window|context.?length|maximum.*tokens|too many tokens|上下文/i.test(message)) return 'contextLimit';
  if (/\b50[0-4]\b|no selected group is currently available|service.?unavailable/i.test(message)) return 'server';
  if (/usage.?limit|insufficient.?quota|quota.?exceed|credit|balance|billing|payment|额度|余额|token.{0,12}(?:exhaust|deplet|insufficient)/i.test(message.replace(/网关上游[：:][^·）\n]+/g,''))) return 'quota';
  if (/rate.?limit|too many requests|\b429\b|限流/i.test(message)) return 'rateLimit';
  if (/\b401\b|\b403\b|unauthorized|unauthenticated|invalid.?api.?key|token.?expired|auth|login|登录|鉴权|认证/i.test(message)) return 'auth';
  if (/network|timeout|timed out|econnrefused|econnreset|enotfound|etimedout|socket|stream disconnected|connection|fetch failed|网络|超时|断开/i.test(message)) return 'network';
  if (/\b500\b|\b502\b|\b503\b|\b504\b|internal.?server.?error|bad.?gateway|service.?unavailable|overloaded|server.?error/i.test(message)) return 'server';
  return 'failed';
}

export function taskFailure(turn) {
  const error = turn?.error;
  if (error) {
    if (error.willRetry === true) return '';
    return classifyError(error);
  }
  if (turn?.status === 'failed') return 'failed';
  return '';
}

function redactFailureMessage(value) {
  let text = String(value || '').trim();
  if (text.startsWith('{')) {
    try {
      const envelope = JSON.parse(text);
      const reason = envelope?.error?.message ?? envelope?.message;
      text = typeof reason === 'string' ? reason : '';
    } catch { return ''; }
  }
  return text
    .split(/;\s+|\b(?:request|response|provider)\s+body\s*[:=]|\b(?:body|headers|payload)\s*[:=]|[\[{]\s*"|<html\b|<!doctype/i, 1)[0]
    .replace(/[\u0000-\u001f\u007f]/g, ' ')
    .replace(/\b(?:Cookie|Set-Cookie)\s*[:=].*$/gi, 'Cookie=[已隐藏]')
    .replace(/\b(Bearer|Basic)\s+[^\s,;]+/gi, '$1 [已隐藏]')
    .replace(/\b(api[_-]?key|(?:access[_-]?|refresh[_-]?)?token|password|secret|authorization|credential)\b["']?\s*[:=]\s*(?:"[^"]*"|'[^']*'|[^\s,;]+)/gi, '$1=[已隐藏]')
    .replace(/\b(?:sk-[A-Za-z0-9_-]{12,}|gh[pousr]_[A-Za-z0-9_]{16,}|github_pat_[A-Za-z0-9_]{16,}|xox[baprs]-[A-Za-z0-9-]{12,})\b/g, '[已隐藏]')
    .replace(/https?:\/\/[^\s)\]}>,;]+/gi, value => {
      try {
        const url = new URL(value);
        const path = /^\/(?:gw\/codex\/)?v1\/(?:responses|chat\/completions|messages)\/?$/.test(url.pathname) ? url.pathname : '';
        return `${url.origin}${path}`;
      } catch {
        return '[链接已隐藏]';
      }
    })
    .replace(/\s+/g, ' ')
    .trim()
    .slice(0, 360);
}

/** A short, redacted terminal error reason suitable for the paired phone. */
export function taskFailureDetail(turn) {
  const error = turn?.error;
  if (!error || error.willRetry === true) return '';
  const rawCode = typeof error === 'object' ? error.codexErrorInfo ?? error.code : '';
  const [name, info] = rawCode && typeof rawCode === 'object' ? Object.entries(rawCode)[0] || [] : [rawCode];
  const status = info?.httpStatusCode ?? info?.statusCode;
  const label = String(name ?? '').trim();
  const code = /^\w[\w.-]{0,63}$/.test(label) && label !== 'other' && !/^(sk-|gh[pousr]_)/i.test(label)
    ? label + (Number.isInteger(status) ? ` HTTP ${status}` : '') : '';
  const message = typeof error === 'string' ? error : typeof error.message === 'string' ? error.message : '';
  const safeMessage = redactFailureMessage(message);
  return safeMessage || code;
}

export function transientFailure(turn) {
  const error = turn?.liveError || turn?.error;
  if (!error || error.willRetry !== true) return '';
  return classifyError(error);
}
