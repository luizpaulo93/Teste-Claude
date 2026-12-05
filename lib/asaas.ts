import 'server-only';
import { randomBytes, timingSafeEqual } from 'node:crypto';
import { sql } from '@/lib/db';

/**
 * Integração com o Asaas (só servidor). Aqui a plataforma faz tudo sozinha:
 * - ao salvar uma turma à venda, cria no Asaas um link de pagamento por plano (mensal e anual = assinatura,
 *   vitalício = pagamento único), e atualiza ou desativa quando o preço muda ou a venda sai;
 * - cria o webhook que avisa pagamento confirmado, atraso, reembolso, chargeback e assinatura cancelada;
 * - confere o token de cada aviso (header asaas-access-token).
 * Documentação: https://docs.asaas.com/reference
 */

const BASES = { production: 'https://api.asaas.com/v3', sandbox: 'https://api-sandbox.asaas.com/v3' } as const;
export type AsaasEnv = keyof typeof BASES;

export interface AsaasConfig {
  api_key?: string;
  env?: AsaasEnv;
  /** e-mail que o Asaas avisa se o webhook falhar */
  email?: string;
  webhook_id?: string;
  webhook_url?: string;
  /** token que o Asaas manda em cada aviso */
  webhook_token?: string;
}

/** Erro com mensagem que pode ir para a tela do admin. */
export class AsaasError extends Error {
  constructor(
    message: string,
    public status = 0,
  ) {
    super(message);
  }
}

export async function getAsaas(): Promise<AsaasConfig> {
  const row = await sql.one<{ data: AsaasConfig }>(`select data from integrations where id = 'asaas'`);
  return row?.data ?? {};
}

export async function saveAsaas(patch: Partial<AsaasConfig>) {
  const next = { ...(await getAsaas()), ...patch };
  for (const k of Object.keys(next) as (keyof AsaasConfig)[]) if (next[k] === undefined || next[k] === '') delete next[k];
  await sql.exec(`insert into integrations (id, data) values ('asaas', $1) on conflict (id) do update set data = excluded.data, updated_at = now()`, [
    JSON.stringify(next),
  ]);
  return next;
}

export const asaasConnected = (c: AsaasConfig) => Boolean(c.api_key);

/** Chave de produção começa com $aact_prod_, a de testes (sandbox) com $aact_hmlg_. */
export const envOfKey = (key: string): AsaasEnv | null => (/^\$?aact_hmlg_/.test(key) ? 'sandbox' : /^\$?aact_prod_/.test(key) ? 'production' : null);

const base = (c: AsaasConfig) => process.env.ASAAS_API_BASE || BASES[c.env ?? 'production'];

async function call<T>(c: AsaasConfig, path: string, init: RequestInit = {}): Promise<T> {
  if (!c.api_key) throw new AsaasError('Conecte o Asaas em Configurações → Pagamentos.');
  let res: Response;
  try {
    res = await fetch(`${base(c)}${path}`, {
      ...init,
      headers: { access_token: c.api_key, 'Content-Type': 'application/json', 'User-Agent': 'plataforma-curso', ...(init.headers ?? {}) },
      cache: 'no-store',
    });
  } catch {
    throw new AsaasError('O Asaas não respondeu. Tente de novo em instantes.');
  }
  const j = (await res.json().catch(() => ({}))) as T & { errors?: { description?: string }[] };
  if (!res.ok) {
    if (res.status === 401) throw new AsaasError('O Asaas recusou a chave de API. Gere uma nova em Integrações → Chaves de API.', 401);
    if (res.status === 429) throw new AsaasError('O Asaas pediu para esperar um pouco (limite de pedidos). Tente de novo em 1 minuto.', 429);
    const msg = j.errors
      ?.map((e) => e.description)
      .filter(Boolean)
      .join(' ');
    throw new AsaasError(msg ? `Asaas: ${msg}` : `O Asaas recusou o pedido (${res.status}).`, res.status);
  }
  return j;
}

export async function asaas<T>(path: string, init: RequestInit = {}) {
  return call<T>(await getAsaas(), path, init);
}

/** Confere a chave (lista 1 link de pagamento). */
export async function checkKey(c: AsaasConfig) {
  await call(c, '/paymentLinks?limit=1');
}

// ------------------------------------------------------------------ webhook
export const EVENTS = [
  'PAYMENT_CONFIRMED',
  'PAYMENT_RECEIVED',
  'PAYMENT_OVERDUE',
  'PAYMENT_REFUNDED',
  'PAYMENT_CHARGEBACK_REQUESTED',
  'PAYMENT_CHARGEBACK_DISPUTE',
  'SUBSCRIPTION_INACTIVATED',
  'SUBSCRIPTION_DELETED',
] as const;

/** Cria (ou recria) o webhook apontando para a plataforma, com um token novo. */
export async function ensureAsaasWebhook(url: string) {
  const c = await getAsaas();
  const token = randomBytes(32).toString('hex');
  if (c.webhook_id) await call(c, `/webhooks/${encodeURIComponent(c.webhook_id)}`, { method: 'DELETE' }).catch(() => null);
  const j = await call<{ id?: string }>(c, '/webhooks', {
    method: 'POST',
    body: JSON.stringify({
      name: 'Plataforma Curso Vértice',
      url,
      email: c.email ?? '',
      enabled: true,
      interrupted: false,
      apiVersion: 3,
      authToken: token,
      sendType: 'SEQUENTIALLY',
      events: EVENTS,
    }),
  });
  await saveAsaas({ webhook_id: j.id ?? '', webhook_token: token, webhook_url: url });
  return j.id ?? '';
}

/** O aviso veio mesmo do Asaas? (token do webhook no header asaas-access-token) */
export function validToken(got: string | null, want: string | undefined) {
  if (!got || !want) return false;
  const a = Buffer.from(got);
  const b = Buffer.from(want);
  return a.length === b.length && timingSafeEqual(a, b);
}

// ------------------------------------------------------------------ links de pagamento das turmas
export type PlanKey = 'monthly' | 'yearly' | 'lifetime';
export interface AsaasLink {
  id: string;
  url: string;
  /** centavos */
  value: number;
  name: string;
  /** forma de pagamento aceita pelo link: UNDEFINED = o aluno escolhe (Pix, cartão ou boleto) */
  billing: string;
  active: boolean;
}
export type AsaasLinks = Partial<Record<PlanKey, AsaasLink>>;

const PLAN_NAME: Record<PlanKey, string> = { monthly: 'Mensal', yearly: 'Anual', lifetime: 'Vitalício' };

interface SyncInput {
  classId: string;
  name: string;
  description: string;
  prices: Record<PlanKey, number | null>;
  forSale: boolean;
  links: AsaasLinks;
  /** página para onde o aluno volta depois de pagar */
  successUrl?: string;
}

/** Corpo do link de cada plano (a 1ª opção é a preferida; as outras são para quando o Asaas recusar uma). */
function bodies(plan: PlanKey, i: SyncInput, cents: number, billing?: string) {
  const common = {
    name: `${i.name} · ${PLAN_NAME[plan]}`.slice(0, 120),
    description: (i.description || `Acesso à turma ${i.name}`).slice(0, 500),
    value: cents / 100,
    externalReference: `${i.classId}:${plan}`,
    dueDateLimitDays: 3,
    notificationEnabled: true,
  };
  const charge = plan === 'lifetime' ? { chargeType: 'DETACHED' } : { chargeType: 'RECURRENT', subscriptionCycle: plan === 'monthly' ? 'MONTHLY' : 'YEARLY' };
  // o aluno escolhe Pix ou cartão; se a conta não aceitar isso na assinatura, fica só cartão
  const billings = billing ? [billing] : plan === 'lifetime' ? ['UNDEFINED'] : ['UNDEFINED', 'CREDIT_CARD'];
  const out: Record<string, unknown>[] = [];
  for (const b of billings) {
    if (i.successUrl) out.push({ ...common, ...charge, billingType: b, callback: { successUrl: i.successUrl, autoRedirect: true } });
    out.push({ ...common, ...charge, billingType: b }); // sem volta automática (domínio não cadastrado no Asaas)
  }
  return out;
}

async function firstThatWorks<T>(c: AsaasConfig, path: string, method: string, list: Record<string, unknown>[]) {
  let last: unknown;
  for (const b of list) {
    try {
      return { body: b, res: await call<T>(c, path, { method, body: JSON.stringify(b) }) };
    } catch (e) {
      last = e;
      // só tenta outra forma quando o Asaas recusou o conteúdo (400); chave errada, limite ou queda: para
      if (!(e instanceof AsaasError) || e.status !== 400) throw e;
    }
  }
  throw last;
}

/**
 * Deixa o Asaas igual à turma: cria o link do plano que tem preço, atualiza o que mudou e desativa o que saiu
 * (ou tudo, se a turma deixou de ser vendida). Devolve os links e os endereços do checkout de cada plano.
 */
export async function syncClassLinks(i: SyncInput) {
  const c = await getAsaas();
  if (!asaasConnected(c)) throw new AsaasError('Conecte o Asaas em Configurações → Pagamentos.');
  const links: AsaasLinks = { ...i.links };
  for (const plan of ['monthly', 'yearly', 'lifetime'] as PlanKey[]) {
    const cents = i.forSale ? i.prices[plan] : null;
    const cur = links[plan];
    if (!cents) {
      // plano saiu: desativa o link (quem já assina continua; só não entra gente nova)
      if (cur?.active) {
        await call(c, `/paymentLinks/${encodeURIComponent(cur.id)}`, {
          method: 'PUT',
          body: JSON.stringify({ ...bodies(plan, i, cur.value, cur.billing).at(-1), active: false }),
        }).catch((e) => {
          if (!(e instanceof AsaasError && e.status === 404)) throw e;
        });
        links[plan] = { ...cur, active: false };
      }
      continue;
    }
    const want = bodies(plan, i, cents, cur?.billing);
    const name = String(want[0].name);
    if (cur?.id) {
      if (cur.active && cur.value === cents && cur.name === name) continue; // nada mudou
      try {
        const { body } = await firstThatWorks<{ id: string; url?: string }>(
          c,
          `/paymentLinks/${encodeURIComponent(cur.id)}`,
          'PUT',
          want.map((b) => ({ ...b, active: true })),
        );
        links[plan] = { ...cur, value: cents, name, billing: String(body.billingType), active: true };
        continue;
      } catch (e) {
        if (!(e instanceof AsaasError && e.status === 404)) throw e;
        // o link foi apagado no Asaas: cria outro
      }
    }
    const { body, res } = await firstThatWorks<{ id: string; url: string }>(c, '/paymentLinks', 'POST', bodies(plan, i, cents));
    links[plan] = { id: res.id, url: res.url, value: cents, name, billing: String(body.billingType), active: true };
  }
  const url = (p: PlanKey) => (links[p]?.active ? links[p]!.url : '');
  return { links, checkout: { monthly: url('monthly'), yearly: url('yearly'), lifetime: url('lifetime') } };
}

/** Turma apagada: desativa os links dela no Asaas (sem erro se o Asaas não responder). */
export async function deactivateLinks(links: AsaasLinks) {
  const c = await getAsaas();
  if (!asaasConnected(c)) return;
  for (const l of Object.values(links)) {
    if (l?.active) await call(c, `/paymentLinks/${encodeURIComponent(l.id)}`, { method: 'DELETE' }).catch(() => null);
  }
}

// ------------------------------------------------------------------ consultas usadas pelo webhook
export const getCustomer = (id: string) => asaas<{ id: string; name?: string; email?: string }>(`/customers/${encodeURIComponent(id)}`);
export const getSubscription = (id: string) =>
  asaas<{ id: string; customer?: string; paymentLink?: string | null; cycle?: string; nextDueDate?: string; status?: string; value?: number }>(
    `/subscriptions/${encodeURIComponent(id)}`,
  );
/** Para a assinatura no Asaas (depois de reembolso ou chargeback, para não cobrar de novo). */
export const cancelSubscription = (id: string) => asaas(`/subscriptions/${encodeURIComponent(id)}`, { method: 'DELETE' });
