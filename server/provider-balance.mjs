import { readFile } from 'node:fs/promises';
import { homedir } from 'node:os';
import path from 'node:path';

// Match Codex++ gateway billing conventions. Only the selected relay's own
// configured HTTPS origin receives its key. The phone only sees the result.
const vendorRoutes = new Map([
  ['api.deepseek.com', '/user/balance'],
  ['api.moonshot.cn', '/v1/users/me/balance'],
  ['api.moonshot.ai', '/v1/users/me/balance'],
  ['openrouter.ai', '/api/v1/credits'],
  ['api.siliconflow.cn', '/v1/user/info'],
  ['api.siliconflow.com', '/v1/user/info'],
]);

function numeric(value) {
  if (typeof value !== 'number' && !(typeof value === 'string' && value.trim())) return null;
  return Number.isFinite(Number(value)) ? Number(value) : null;
}

function money(value, currency, kind = 'wallet') {
  const amount = numeric(value);
  if (amount === null || !/^[A-Z]{3}$/.test(currency)) return null;
  return { amount, currency, kind };
}

function vendorBalance(host, result) {
  if (host === 'api.deepseek.com') {
    const rows = result?.balance_infos;
    if (!Array.isArray(rows)) return null;
    const row = rows.find(row => row.currency === 'CNY') || rows[0];
    return money(row?.total_balance, row?.currency);
  }
  const data = result?.data;
  if (host === 'openrouter.ai') {
    const credits = numeric(data?.total_credits), used = numeric(data?.total_usage);
    return credits === null || used === null ? null : money(credits - used, 'USD');
  }
  return money(data?.available_balance ?? data?.totalBalance, host.endsWith('.cn') ? 'CNY' : 'USD');
}

function sanitizeErrorText(value, secret) {
  let text = String(value ?? '').replace(/\s+/g, ' ').trim();
  if (secret && text.includes(secret)) text = text.split(secret).join('[redacted]');
  text = text.replace(/sk-[A-Za-z0-9_-]{8,}/g, '[redacted]');
  return text.slice(0, 160);
}

function makeError(status, payload, secret) {
  const errObj = payload && typeof payload === 'object' ? (payload.error && typeof payload.error === 'object' ? payload.error : payload) : null;
  const code = sanitizeErrorText(errObj?.code ?? '', secret).slice(0, 64);
  const message = sanitizeErrorText(errObj?.message ?? '', secret);
  return {
    kind: 'error',
    status: Number.isFinite(status) ? status : 0,
    ...(code ? { code } : {}),
    ...(message ? { message } : {}),
  };
}

function percentageBalance(usage) {
  if (!usage?.percentage_only || !usage.subscription || typeof usage.subscription !== 'object') return null;
  const dailyUsedPercent = numeric(usage.subscription.daily_percentage);
  const weeklyUsedPercent = numeric(usage.subscription.weekly_percentage);
  if (dailyUsedPercent === null && weeklyUsedPercent === null) return null;
  const planName = typeof usage.planName === 'string' ? usage.planName.trim().slice(0, 80) : '';
  const expiresAt = typeof usage.subscription.expires_at === 'string' ? usage.subscription.expires_at.trim().slice(0, 64) : '';
  return {
    kind: 'percentage',
    ...(dailyUsedPercent !== null ? { dailyUsedPercent } : {}),
    ...(weeklyUsedPercent !== null ? { weeklyUsedPercent } : {}),
    ...(planName ? { planName } : {}),
    ...(expiresAt ? { expiresAt } : {}),
  };
}

async function readBalance(provider, base, key, request) {
  const signal = AbortSignal.timeout(8000);
  let firstError = null;
  async function get(endpoint, bearer, extraHeaders = {}) {
    const url = new URL(endpoint, base);
    if (url.origin !== base.origin) return null;
    const headers = { accept: 'application/json', ...extraHeaders };
    if (bearer) headers.authorization = `Bearer ${bearer}`;
    const response = await request(url, { headers, signal, redirect: 'error' });
    if (!response.ok) {
      const text = await response.text().catch(() => '');
      let payload = null;
      try { payload = JSON.parse(text); } catch { payload = null; }
      const err = makeError(response.status, payload, key);
      if (!firstError || (firstError.status === 404 && err.status !== 404)) firstError = err;
      return null;
    }
    return response.json().catch(() => null);
  }
  const vendorPath = vendorRoutes.get(base.hostname);
  if (vendorPath) return vendorBalance(base.hostname, await get(vendorPath, key)) ?? firstError;
  const prefix = base.pathname.replace(/\/+$/, '');
  const root = prefix.replace(/\/v\d+(?:beta\d*)?$/i, '');
  const usage = await get(`${prefix === root ? root + '/v1' : prefix}/usage`, key);
  if (['quota_limited', 'unrestricted'].includes(usage?.mode)) {
    if (usage.isValid === false) return { kind: 'expired' };
    const percent = percentageBalance(usage);
    if (percent) return percent;
    const kind = usage.mode === 'quota_limited' ? 'keyQuota' : usage.balance != null ? 'wallet' : 'subscription';
    return money(usage.remaining ?? usage.balance ?? usage.quota?.remaining, usage.unit || 'USD', kind);
  }
  const token = (await get(`${root}/api/usage/token/`, key))?.data;
  if (token?.object !== 'token_usage') return firstError;
  let points = token.unlimited_quota ? token.user_quota?.total_available : token.total_available;
  const access = provider.newapiAccess ?? provider.newApiAccess;
  if (token.unlimited_quota && points == null && access?.token) {
    const headers = access.userId ? { 'New-Api-User': String(access.userId) } : {};
    const account = await get(`${root}/api/user/self`, access.token, headers);
    if (account?.success) points = account.data?.quota;
  }
  if (numeric(points) === null) return token.unlimited_quota ? { kind: 'unlimited' } : firstError;
  const unit = (await get(`${root}/api/status`))?.data;
  const scale = numeric(unit?.quota_per_unit);
  const rate = numeric(unit?.usd_exchange_rate);
  const cny = unit?.quota_display_type === 'CNY' && rate > 0;
  return money(points / (scale > 0 ? scale : 500000) * (cny ? rate : 1), cny ? 'CNY' : 'USD', token.unlimited_quota ? 'wallet' : 'keyQuota');
}

export class ProviderBalanceReader {
  constructor({ configPath, request = fetch } = {}) {
    const state = process.env.CODEX_PLUS_STATE_DIR || path.join(homedir(), '.codex-session-delete');
    this.configPath = configPath || path.join(state, 'gateway.json');
    this.request = request;
    this.cache = new Map();
  }

  async forProvider(name) {
    if (!name) return null;
    const config = JSON.parse((await readFile(this.configPath, 'utf8')).replace(/^\uFEFF/, ''));
    const enabled = config.providers.filter(item => item?.enabled && item.relay);
    const provider = enabled.find(item => item.relay.id === name) || enabled.find(item => item.relay.name === name);
    const relay = provider?.relay;
    if (!relay || relay.noAuth || relay.relayMode !== 'pureApi') return null;
    const base = new URL(relay.upstreamBaseUrl || relay.baseUrl);
    if (base.protocol !== 'https:' || base.username || base.password || base.search || base.hash) return null;
    const selected = relay.apiKeys?.find(item => item.id === relay.activeApiKeyId) ?? relay.apiKeys?.[0];
    const key = selected?.apiKey || relay.apiKey;
    if (!key) return null;
    const cacheId = JSON.stringify([relay.id, base.href, selected?.id]);
    const cached = this.cache.get(cacheId);
    if (cached && Date.now() - cached.at < 30000) return cached.value;
    const value = readBalance(provider, base, key, this.request).then(result =>
      result ? { ...result, updatedAt: Date.now() } : null
    ).catch(() => null);
    if (this.cache.size >= 64) this.cache.delete(this.cache.keys().next().value);
    this.cache.set(cacheId, { at: Date.now(), value });
    return value;
  }
}
