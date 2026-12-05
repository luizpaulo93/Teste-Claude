import 'server-only';
import { revalidateTag } from 'next/cache';
import { cancelSubscription, getCustomer, getSubscription } from '@/lib/asaas';
import { emailKey, newId, sql } from '@/lib/db';

/** Categorias da vitrine (escolhidas ao criar a turma) */
export const CATEGORIES = [
  { key: 'enem', label: 'ENEM e vestibulares' },
  { key: 'superior', label: 'Ensino superior' },
  { key: 'concurso', label: 'Concursos públicos' },
] as const;
export type Category = (typeof CATEGORIES)[number]['key'];
export const categoryLabel = (k: string) => CATEGORIES.find((c) => c.key === k)?.label ?? 'ENEM e vestibulares';

export const PLANS = [
  { key: 'monthly', label: 'Mensal', per: '/mês' },
  { key: 'yearly', label: 'Anual', per: '/ano' },
  { key: 'lifetime', label: 'Vitalício', per: ' à vista' },
] as const;
export type Plan = (typeof PLANS)[number]['key'];

/** Turma à venda, como aparece na vitrine e na página de vendas */
export interface SaleClass {
  id: string;
  name: string;
  description: string;
  sale_text: string;
  cover_url: string;
  category: string;
  price_monthly: number | null;
  price_yearly: number | null;
  price_lifetime: number | null;
  checkout_monthly: string;
  checkout_yearly: string;
  checkout_lifetime: string;
}

const SALE_COLS = `id, name, description, sale_text, cover_url, category, price_monthly, price_yearly, price_lifetime,
  checkout_monthly, checkout_yearly, checkout_lifetime`;

/** Turmas à venda (com pelo menos um link de checkout) */
export const classesForSale = () =>
  sql.query<SaleClass>(
    `select ${SALE_COLS} from classes where for_sale and (checkout_monthly <> '' or checkout_yearly <> '' or checkout_lifetime <> '') order by name`,
  );
export const classForSale = (id: string) =>
  sql.one<SaleClass>(
    `select ${SALE_COLS} from classes where id = $1 and for_sale and (checkout_monthly <> '' or checkout_yearly <> '' or checkout_lifetime <> '')`,
    [id],
  );

export const brl = (cents: number | null | undefined) => (cents == null ? '' : (cents / 100).toLocaleString('pt-BR', { style: 'currency', currency: 'BRL' }));

/** "R$ 49,90" / "49.90" / "49,9" → 4990 centavos (vazio = sem esse plano) */
export function parseMoney(v: string): number | null {
  const s = String(v ?? '')
    .replace(/[^\d,.-]/g, '')
    .trim();
  if (!s) return null;
  const n = Number(s.includes(',') ? s.replace(/\./g, '').replace(',', '.') : s);
  return Number.isFinite(n) && n > 0 ? Math.round(n * 100) : null;
}

// ------------------------------------------------------------------ acesso
function invalidateViewers() {
  try {
    revalidateTag('viewers', { expire: 0 });
  } catch {
    /* fora de requisição: o cache do aluno vence sozinho em 5 min */
  }
}

/** Pagamento entrou: o e-mail vai para a turma comprada (cria o aluno se precisar). */
export async function grantAccess(email: string, classId: string, name = '') {
  if (!email || !classId) return;
  await sql.exec(
    `insert into students (id, email, name, class_id, status) values ($1, $2, $3, $4, 'active')
     on conflict (id) do update set class_id = excluded.class_id, status = 'active',
       name = case when students.name = '' then excluded.name else students.name end, updated_at = now()`,
    [emailKey(email), email, name.slice(0, 160), classId],
  );
  invalidateViewers();
}

/**
 * Liberação manual (sem pagamento): coloca os e-mails na turma e registra como "manual" — sem prazo ou até uma data.
 * Não entra na receita do faturamento.
 */
export async function grantManual(classId: string, emails: string[], until: string | null) {
  let n = 0;
  for (const email of emails) {
    const name = (await sql.one<{ n: string }>(`select coalesce(full_name, '') as n from users where lower(email) = $1 limit 1`, [email]))?.n ?? '';
    // liberação manual anterior desta turma para a mesma pessoa: substitui (nova validade)
    await sql.exec(
      `update purchases set status = 'ended', updated_at = now() where provider = 'manual' and email = $1 and class_id = $2 and status = 'active'`,
      [email, classId],
    );
    await sql.exec(
      `insert into purchases (id, provider, email, class_id, plan, status, checkout_ref, current_period_end) values ($1, 'manual', $2, $3, 'manual', 'active', $1, $4)`,
      [newId(), email, classId, until],
    );
    await grantAccess(email, classId, name);
    n++;
  }
  return n;
}

/** Tira a liberação manual de uma pessoa (e a turma, se não tiver outra compra valendo). */
export async function endManual(classId: string, email: string) {
  await sql.exec(`update purchases set status = 'ended', updated_at = now() where provider = 'manual' and email = $1 and class_id = $2 and status = 'active'`, [
    email,
    classId,
  ]);
  await revokeAccess(email, classId);
}

/** Compra acabou (cancelou, reembolso, chargeback): sai da turma, a não ser que tenha outra compra valendo. */
export async function revokeAccess(email: string, classId: string) {
  if (!email) return;
  const other = await sql.one<{ class_id: string }>(
    `select class_id from purchases where email = $1 and class_id <> '' and class_id <> $2
        and (status in ('active', 'past_due') or (status = 'canceled' and current_period_end > now()))
      order by updated_at desc limit 1`,
    [email, classId],
  );
  if (other) await sql.exec(`update students set class_id = $2, status = 'active', updated_at = now() where id = $1`, [emailKey(email), other.class_id]);
  else await sql.exec(`update students set class_id = null, updated_at = now() where id = $1 and class_id = $2`, [emailKey(email), classId]);
  invalidateViewers();
}

/**
 * Assinaturas canceladas cujo período pago já acabou, liberações manuais vencidas e cobranças do Asaas atrasadas
 * há mais de 7 dias: tira o acesso (roda de vez em quando).
 */
export async function revokeExpired() {
  const gone = await sql.query<{ id: string; email: string; class_id: string }>(
    `update purchases set status = 'ended', updated_at = now()
      where (status = 'canceled' or (provider = 'manual' and status = 'active') or (provider = 'asaas' and status = 'past_due'))
        and current_period_end is not null and current_period_end <= now()
      returning id, email, class_id`,
  );
  for (const p of gone) await revokeAccess(p.email, p.class_id);
  return gone.length;
}

// ------------------------------------------------------------------ avisos da Kiwify
type Obj = Record<string, unknown>;
const pick = (o: unknown, ...path: string[]): unknown => path.reduce<unknown>((v, k) => (v && typeof v === 'object' ? (v as Obj)[k] : undefined), o);
const text = (...vals: unknown[]) => String(vals.find((v) => typeof v === 'string' || typeof v === 'number') ?? '').trim();
const date = (v: unknown) => {
  const t = typeof v === 'string' || typeof v === 'number' ? Date.parse(String(v)) : NaN;
  return Number.isFinite(t) ? new Date(t).toISOString() : null;
};

/**
 * Aplica um aviso da Kiwify: grava a compra e libera ou tira o acesso.
 * Compra aprovada / renovada → turma liberada. Atrasada → continua (a Kiwify tenta cobrar de novo).
 * Cancelada → vale até o fim do período pago. Reembolso ou chargeback → sai na hora.
 */
export async function applyKiwifyEvent(p: Obj) {
  const event = text(p.webhook_event_type, p.event, p.trigger).toLowerCase();
  const orderId = text(p.order_id, pick(p, 'Order', 'id'));
  const subId = text(p.subscription_id, pick(p, 'Subscription', 'id'));
  const productId = text(pick(p, 'Product', 'product_id'), pick(p, 'Product', 'id'), pick(p, 'product', 'id'), p.product_id);
  const email = text(pick(p, 'Customer', 'email'), pick(p, 'customer', 'email')).toLowerCase();
  const name = text(pick(p, 'Customer', 'full_name'), pick(p, 'customer', 'name'));
  const freq = text(pick(p, 'Subscription', 'plan', 'frequency')).toLowerCase();
  const plan: 'monthly' | 'yearly' | 'lifetime' = subId ? (/annual|year/.test(freq) ? 'yearly' : 'monthly') : 'lifetime';
  const amount = Math.round(Number(text(pick(p, 'Commissions', 'charge_amount'), pick(p, 'Commissions', 'product_base_price'), p.amount)) || 0);
  const nextPay = date(pick(p, 'Subscription', 'next_payment'));
  const accessUntil = date(pick(p, 'Subscription', 'customer_access', 'access_until'));
  const hasAccess = pick(p, 'Subscription', 'customer_access', 'has_access');
  const ref = subId || orderId;
  if (!ref || !email) return { ok: false, reason: 'sem pedido ou e-mail' };

  const cls = productId ? await sql.one<{ id: string }>(`select id from classes where kiwify_product = $1 limit 1`, [productId]) : null;
  const classId = cls?.id ?? '';

  const approved = /order_approved|compra_aprovada|subscription_renewed/.test(event) || (text(p.order_status) === 'paid' && !event);
  const late = /subscription_late/.test(event);
  const canceled = /subscription_canceled/.test(event);
  const refunded = /order_refunded|compra_reembolsada|refund/.test(event);
  const charged = /chargeback/.test(event);
  const status = approved ? 'active' : late ? 'past_due' : canceled ? 'canceled' : refunded ? 'refunded' : charged ? 'chargeback' : '';
  if (!status) return { ok: true, ignored: event };

  const end = canceled ? accessUntil || nextPay : nextPay;
  // lançamento do faturamento (a Kiwify reenvia avisos: o mesmo pedido + evento conta uma vez só)
  const kind = /subscription_renewed/.test(event)
    ? 'renewed'
    : approved
      ? 'approved'
      : late
        ? 'late'
        : canceled
          ? 'canceled'
          : refunded
            ? 'refunded'
            : 'chargeback';
  const fresh = await sql.one<{ id: string }>(
    `insert into payment_events (id, provider, order_ref, event, email, class_id, plan, amount) values ($1, 'kiwify', $2, $3, $4, $5, $6, $7)
     on conflict (provider, order_ref, event) do nothing returning id`,
    [newId(), orderId || ref, kind, email, classId, plan, amount],
  );
  if (!fresh && !canceled && !late) return { ok: true, duplicate: true };
  await sql.exec(
    `insert into purchases (id, provider, email, class_id, plan, status, amount, checkout_ref, subscription_ref, current_period_end, cancel_at_period_end)
     values ($1, 'kiwify', $2, $3, $4, $5, $6, $7, $8, $9, $10)
     on conflict (provider, checkout_ref) do update set
       status = excluded.status, email = excluded.email,
       class_id = case when excluded.class_id <> '' then excluded.class_id else purchases.class_id end,
       amount = case when excluded.amount > 0 then excluded.amount else purchases.amount end,
       current_period_end = coalesce(excluded.current_period_end, purchases.current_period_end),
       cancel_at_period_end = excluded.cancel_at_period_end, updated_at = now()`,
    [newId(), email, classId, plan, status, amount, ref, subId, end, canceled],
  );
  const target =
    classId || (await sql.one<{ class_id: string }>(`select class_id from purchases where provider = 'kiwify' and checkout_ref = $1`, [ref]))?.class_id || '';
  if (approved) await grantAccess(email, target, name);
  else if (refunded || charged || (canceled && (hasAccess === false || !end || Date.parse(end) <= Date.now()))) {
    if (canceled) await sql.exec(`update purchases set status = 'ended' where provider = 'kiwify' and checkout_ref = $1`, [ref]);
    await revokeAccess(email, target);
  }
  return { ok: true, status, classId: target };
}

// ------------------------------------------------------------------ avisos do Asaas
/** Dias que o aluno continua com acesso depois que a cobrança da assinatura vence sem pagar. */
const GRACE_DAYS = 7;
const addDays = (iso: string, n: number) => new Date(Date.parse(iso) + n * 86_400_000).toISOString();
function addCycle(iso: string, plan: string) {
  const d = new Date(`${iso.slice(0, 10)}T12:00:00Z`);
  if (plan === 'yearly') d.setUTCFullYear(d.getUTCFullYear() + 1);
  else d.setUTCMonth(d.getUTCMonth() + 1);
  return d.toISOString();
}

/** Turma e plano de um link de pagamento criado pela plataforma. */
const classOfLink = (linkId: string) =>
  linkId
    ? sql.one<{ id: string; plan: string }>(`select c.id, l.key as plan from classes c, jsonb_each(c.asaas_links) l where l.value->>'id' = $1 limit 1`, [
        linkId,
      ])
    : Promise.resolve(null);

interface Purchase {
  email: string;
  class_id: string;
  plan: string;
  status: string;
  current_period_end: string | null;
}
const purchaseOf = (ref: string) =>
  sql.one<Purchase>(
    `select email, class_id, plan, status, current_period_end::text as current_period_end from purchases where provider = 'asaas' and checkout_ref = $1`,
    [ref],
  );

/**
 * Aplica um aviso do Asaas. Pagamento confirmado ou recebido → turma liberada (assinatura: até a próxima
 * cobrança). Atrasado → continua por mais 7 dias. Reembolso ou chargeback → sai na hora (e a assinatura para).
 * Assinatura cancelada → vale até o fim do período pago. Vendas que não são de turmas da plataforma são ignoradas.
 */
export async function applyAsaasEvent(body: Obj) {
  const event = text(body.event).toUpperCase();
  if (body.payment && typeof body.payment === 'object') return asaasPayment(event, body.payment as Obj);
  if (body.subscription && typeof body.subscription === 'object') return asaasSubscription(event, body.subscription as Obj);
  return { ok: true, ignored: event };
}

async function asaasPayment(event: string, p: Obj) {
  const kind = /^PAYMENT_(CONFIRMED|RECEIVED)$/.test(event)
    ? 'approved'
    : event === 'PAYMENT_OVERDUE'
      ? 'late'
      : event === 'PAYMENT_REFUNDED'
        ? 'refunded'
        : /^PAYMENT_CHARGEBACK/.test(event)
          ? 'chargeback'
          : '';
  if (!kind) return { ok: true, ignored: event };
  const payId = text(p.id);
  const subId = text(p.subscription);
  const ref = subId || payId;
  if (!ref) return { ok: false, reason: 'sem cobrança' };
  const prev = await purchaseOf(ref);

  // qual turma: pelo link da plataforma; renovação da assinatura: pela compra já registrada ou pela assinatura
  let hit = await classOfLink(text(p.paymentLink));
  if (!hit && !prev && subId) hit = await classOfLink(text((await getSubscription(subId)).paymentLink));
  if (!hit && !prev) return { ok: true, ignored: 'cobrança de fora da plataforma' };
  const classId = hit?.id || prev?.class_id || '';
  const plan = hit?.plan || prev?.plan || (subId ? 'monthly' : 'lifetime');
  // atraso de quem nunca pagou (ex.: Pix gerado e não pago): nada a fazer
  if (kind === 'late' && (!subId || !prev || !['active', 'past_due'].includes(prev.status))) return { ok: true, ignored: event };

  let email = prev?.email ?? '';
  let name = '';
  if (!email || kind === 'approved') {
    const cust = text(p.customer) ? await getCustomer(text(p.customer)) : null;
    email = email || (cust?.email ?? '').trim().toLowerCase();
    name = cust?.name ?? '';
  }
  if (!email) return { ok: false, reason: 'cliente sem e-mail' };
  const amount = Math.round((Number(p.value) || 0) * 100);
  const due = text(p.dueDate) || new Date().toISOString();

  // cartão manda "confirmado" e depois "recebido" da mesma cobrança: conta uma vez só
  if (
    kind === 'approved' &&
    (await sql.one(`select 1 from payment_events where provider = 'asaas' and order_ref = $1 and event in ('approved', 'renewed')`, [payId || ref]))
  )
    return { ok: true, duplicate: true };
  const ledger = kind === 'approved' && subId && prev ? 'renewed' : kind;
  const fresh = await sql.one<{ id: string }>(
    `insert into payment_events (id, provider, order_ref, event, email, class_id, plan, amount) values ($1, 'asaas', $2, $3, $4, $5, $6, $7)
     on conflict (provider, order_ref, event) do nothing returning id`,
    [newId(), payId || ref, ledger, email, classId, plan, amount],
  );
  if (!fresh) return { ok: true, duplicate: true };

  const status = kind === 'approved' ? 'active' : kind === 'late' ? 'past_due' : kind;
  const end = kind === 'approved' ? (subId ? addCycle(due, plan) : null) : kind === 'late' ? addDays(due, GRACE_DAYS) : null;
  await sql.exec(
    `insert into purchases (id, provider, email, class_id, plan, status, amount, checkout_ref, customer_ref, subscription_ref, current_period_end)
     values ($1, 'asaas', $2, $3, $4, $5, $6, $7, $8, $9, $10)
     on conflict (provider, checkout_ref) do update set
       status = excluded.status,
       class_id = case when excluded.class_id <> '' then excluded.class_id else purchases.class_id end,
       amount = case when excluded.amount > 0 then excluded.amount else purchases.amount end,
       current_period_end = case when excluded.status in ('active', 'past_due') then excluded.current_period_end else purchases.current_period_end end,
       cancel_at_period_end = false, updated_at = now()`,
    [newId(), email, classId, plan, status, amount, ref, text(p.customer), subId, end],
  );
  if (kind === 'approved') await grantAccess(email, classId, name);
  else if (kind === 'refunded' || kind === 'chargeback') {
    await revokeAccess(email, classId);
    // assinatura: para de cobrar quem saiu
    if (subId) await cancelSubscription(subId).catch((e) => console.error('[asaas] cancelar assinatura', subId, e));
  }
  return { ok: true, status, classId };
}

async function asaasSubscription(event: string, s: Obj) {
  if (!/^SUBSCRIPTION_(INACTIVATED|DELETED)$/.test(event)) return { ok: true, ignored: event };
  const subId = text(s.id);
  const prev = subId ? await purchaseOf(subId) : null;
  if (!prev) return { ok: true, ignored: 'assinatura sem compra registrada' };
  // já saiu por reembolso/chargeback (a própria plataforma parou a assinatura) ou já cancelada
  if (!['active', 'past_due'].includes(prev.status)) return { ok: true, duplicate: true };
  await sql.exec(
    `insert into payment_events (id, provider, order_ref, event, email, class_id, plan, amount) values ($1, 'asaas', $2, 'canceled', $3, $4, $5, 0)
     on conflict (provider, order_ref, event) do nothing`,
    [newId(), subId, prev.email, prev.class_id, prev.plan],
  );
  const stillPaid = prev.current_period_end && Date.parse(prev.current_period_end) > Date.now();
  await sql.exec(`update purchases set status = $2, cancel_at_period_end = true, updated_at = now() where provider = 'asaas' and checkout_ref = $1`, [
    subId,
    stillPaid ? 'canceled' : 'ended',
  ]);
  if (!stillPaid) await revokeAccess(prev.email, prev.class_id);
  return { ok: true, status: stillPaid ? 'canceled' : 'ended', classId: prev.class_id };
}
