// Classify in memory; never forward provider response bodies or billing credentials.
export function classifyError(error) {
  if (!error) return '';
  const message = typeof error === 'string'
    ? error
    : JSON.stringify({ code: error.codexErrorInfo ?? error.code, message: error.message, details: error.additionalDetails });
  if (/context.?window|context.?length|maximum.*tokens|too many tokens|上下文/i.test(message)) return 'contextLimit';
  if (/usage.?limit|insufficient.?quota|quota.?exceed|credit|balance|billing|payment|额度|余额|token.{0,12}(?:exhaust|deplet|insufficient)/i.test(message)) return 'quota';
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

export function transientFailure(turn) {
  const error = turn?.liveError || turn?.error;
  if (!error || error.willRetry !== true) return '';
  return classifyError(error);
}
