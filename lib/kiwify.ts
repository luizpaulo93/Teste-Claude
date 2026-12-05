import 'server-only';
import { createHmac, randomBytes, timingSafeEqual } from 'node:crypto';
import { sql } from '@/lib/db';

/**
 * Integração com a Kiwify (só servidor). A API pública da Kiwify NÃO cria produtos: o produto, os planos
 * (mensal, anual, vitalício) e o checkout com cartão e Pix são feitos no painel da Kiwify. Aqui a plataforma:
 * - lista os produtos da conta (para ligar cada turma ao seu produto);
 * - cria o webhook que avisa compra aprovada, renovação, atraso, cancelamento, reembolso e chargeback;
 * - confere a assinatura de cada aviso (HMAC-SHA1 do corpo com o token do webhook).
 * Documentação: https://docs.kiwify.com.br/
 */

const API = process.env.KIWIFY_API_BASE || 'https://public-api.kiwify.com';

export interface KiwifyConfig {
  client_id?: string;
  client_secret?: string;
  account_id?: string;
  /** token do webhook (assina cada aviso) */
  webhook_token?: string;
  webhook_id?: string;
  webhook_url?: string;
  access_token?: string;
  expires_at?: number;
}

export async function getKiwify(): Promise<KiwifyConfig> {
  const row = await sql.one<{ data: KiwifyConfig }>(`select data from integrations where id = 'kiwify'`);
  return row?.data ?? {};
}

export async function saveKiwify(patch: Partial<KiwifyConfig>) {
  const next = { ...(await getKiwify()), ...patch };
  for (const k of Object.keys(next) as (keyof KiwifyConfig)[]) if (next[k] === undefined || next[k] === '') delete next[k];
  await sql.exec(`insert into integrations (id, data) values ('kiwify', $1) on conflict (id) do update set data = excluded.data, updated_at = now()`, [
    JSON.stringify(next),
  ]);
  return next;
}

export const kiwifyConnected = (c: KiwifyConfig) => Boolean(c.client_id && c.client_secret && c.account_id);

async function token(c: KiwifyConfig): Promise<string> {
  if (c.access_token && c.expires_at && c.expires_at > Date.now() + 120_000) return c.access_token;
  const res = await fetch(`${API}/v1/oauth/token`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: new URLSearchParams({ client_id: c.client_id ?? '', client_secret: c.client_secret ?? '' }),
  });
  const j = (await res.json().catch(() => ({}))) as { access_token?: string; expires_in?: number; message?: string; error?: string };
  if (!res.ok || !j.access_token)
    throw new Error(res.status === 401 || res.status === 400 ? 'A Kiwify recusou o Client ID ou o Client Secret. Gere uma nova chave em Apps → API.' : j.message || j.error || 'A Kiwify não respondeu.');
  await saveKiwify({ access_token: j.access_token, expires_at: Date.now() + (j.expires_in ?? 86400) * 1000 });
  return j.access_token;
}

async function api<T>(path: string, init: RequestInit = {}): Promise<T> {
  const c = await getKiwify();
  if (!kiwifyConnected(c)) throw new Error('Conecte a Kiwify em Configurações → Pagamentos.');
  const res = await fetch(`${API}/v1${path}`, {
    ...init,
    headers: {
      Authorization: `Bearer ${await token(c)}`,
      'x-kiwify-account-id': c.account_id ?? '',
      'Content-Type': 'application/json',
      ...(init.headers ?? {}),
    },
  });
  const j = (await res.json().catch(() => ({}))) as T & { message?: string; error?: string };
  if (!res.ok) {
    if (res.status === 429) throw new Error('A Kiwify pediu para esperar um pouco (limite de pedidos). Tente de novo em 1 minuto.');
    throw new Error(j.message || j.error || `A Kiwify recusou o pedido (${res.status}).`);
  }
  return j;
}

export interface KiwifyProduct {
  id: string;
  name: string;
  price: number | null;
  type: string;
  status: string;
}

/** Produtos da conta (para escolher o de cada turma). */
export async function listProducts(): Promise<KiwifyProduct[]> {
  const out: KiwifyProduct[] = [];
  for (let page = 1; page <= 10; page++) {
    const j = await api<{ data?: { id: string; name: string; price?: number; type?: string; status?: string }[]; pagination?: { count?: number; page_size?: number } }>(
      `/products?page_size=100&page_number=${page}`,
    );
    const items = j.data ?? [];
    out.push(...items.map((p) => ({ id: p.id, name: p.name, price: p.price ?? null, type: p.type ?? '', status: p.status ?? '' })));
    if (items.length < 100) break;
  }
  return out;
}

/** Avisos que a plataforma recebe da Kiwify */
export const TRIGGERS = [
  'compra_aprovada',
  'compra_reembolsada',
  'chargeback',
  'subscription_canceled',
  'subscription_late',
  'subscription_renewed',
] as const;

/** Cria (ou recria) o webhook de todos os produtos apontando para a plataforma. */
export async function ensureWebhook(url: string) {
  const c = await getKiwify();
  const tokenValue = randomBytes(24).toString('hex');
  if (c.webhook_id) await api(`/webhooks/${encodeURIComponent(c.webhook_id)}`, { method: 'DELETE' }).catch(() => null);
  const j = await api<{ id?: string; data?: { id?: string } }>('/webhooks', {
    method: 'POST',
    body: JSON.stringify({ name: 'Plataforma Curso Vértice', url, products: 'all', triggers: TRIGGERS, token: tokenValue }),
  });
  await saveKiwify({ webhook_id: j.id ?? j.data?.id ?? '', webhook_token: tokenValue, webhook_url: url });
  return { id: j.id ?? j.data?.id ?? '' };
}

/** O aviso veio mesmo da Kiwify? (signature = HMAC-SHA1 hex do corpo cru, com o token do webhook) */
export function validSignature(raw: string, signature: string | null, tokenValue: string | undefined) {
  if (!signature || !tokenValue) return false;
  const want = createHmac('sha1', tokenValue).update(raw).digest('hex');
  const a = Buffer.from(want);
  const b = Buffer.from(signature.trim().toLowerCase());
  return a.length === b.length && timingSafeEqual(a, b);
}
