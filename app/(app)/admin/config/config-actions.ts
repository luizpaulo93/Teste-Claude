'use server';

import { revalidatePath, updateTag } from 'next/cache';
import { headers } from 'next/headers';
import { fail, requireAdminAction, str, type ActionResult } from '@/lib/admin/guard';
import { emailKey, sql } from '@/lib/db';
import { ensureWebhook, getKiwify, listProducts, saveKiwify } from '@/lib/kiwify';
import { AsaasError, checkKey, ensureAsaasWebhook, envOfKey, getAsaas, saveAsaas, syncClassLinks, type AsaasLinks } from '@/lib/asaas';

const EMAIL_RE = /^[^\s@/]+@[^\s@/]+\.[^\s@/]{2,}$/;
/** Setores com equipe própria (cada um vê só a sua parte) */
const SECTORS = ['faturamento'] as const;

async function origin() {
  const h = await headers();
  return `${h.get('x-forwarded-proto') ?? 'https'}://${h.get('x-forwarded-host') ?? h.get('host')}`;
}

// ---------------- Equipe por setor (e-mail do Google)
export async function addStaff(fd: FormData): Promise<ActionResult> {
  try {
    await requireAdminAction();
    const email = str(fd, 'email', 200).toLowerCase();
    const sector = str(fd, 'sector', 30);
    if (!EMAIL_RE.test(email)) return { error: 'E-mail inválido.' };
    if (!(SECTORS as readonly string[]).includes(sector)) return { error: 'Setor inválido.' };
    await sql.exec(`insert into staff_access (email, sector) values ($1, $2) on conflict do nothing`, [emailKey(email), sector]);
    updateTag('viewers');
    revalidatePath('/admin/config/equipe');
    return { ok: true };
  } catch (e) {
    return fail(e);
  }
}

export async function removeStaff(email: string, sector: string): Promise<ActionResult> {
  try {
    await requireAdminAction();
    await sql.exec(`delete from staff_access where email = $1 and sector = $2`, [emailKey(String(email ?? '')), String(sector ?? '')]);
    updateTag('viewers');
    revalidatePath('/admin/config/equipe');
    return { ok: true };
  } catch (e) {
    return fail(e);
  }
}

// ---------------- Kiwify
/** Salva as chaves da Kiwify, confere se funcionam e cria o webhook que avisa a plataforma. */
export async function connectKiwify(fd: FormData): Promise<ActionResult & { products?: number }> {
  try {
    await requireAdminAction();
    const cur = await getKiwify();
    const client_id = str(fd, 'client_id', 200) || cur.client_id || '';
    const client_secret = str(fd, 'client_secret', 400) || cur.client_secret || '';
    const account_id = str(fd, 'account_id', 200) || cur.account_id || '';
    if (!client_id || !client_secret || !account_id) return { error: 'Preencha Client ID, Client Secret e Account ID.' };
    await saveKiwify({ client_id, client_secret, account_id, access_token: '', expires_at: undefined });
    const products = await listProducts();
    await ensureWebhook(`${await origin()}/api/kiwify/webhook`);
    revalidatePath('/admin/config/pagamentos');
    return { ok: true, products: products.length };
  } catch (e) {
    return fail(e);
  }
}

/** Cria o webhook de novo (ex.: o endereço do site mudou). */
export async function recreateKiwifyWebhook(): Promise<ActionResult> {
  try {
    await requireAdminAction();
    await ensureWebhook(`${await origin()}/api/kiwify/webhook`);
    revalidatePath('/admin/config/pagamentos');
    return { ok: true };
  } catch (e) {
    return fail(e);
  }
}

export async function disconnectKiwify(): Promise<ActionResult> {
  try {
    await requireAdminAction();
    await sql.exec(`delete from integrations where id = 'kiwify'`);
    revalidatePath('/admin/config/pagamentos');
    return { ok: true };
  } catch (e) {
    return fail(e);
  }
}

// ---------------- Asaas
const asaasFail = (e: unknown): ActionResult => (e instanceof AsaasError ? { error: e.message } : fail(e));

/** Salva a chave de API do Asaas, confere se funciona e cria o webhook que avisa a plataforma. */
export async function connectAsaas(fd: FormData): Promise<ActionResult> {
  try {
    const viewer = await requireAdminAction();
    const cur = await getAsaas();
    const api_key = str(fd, 'api_key', 400) || cur.api_key || '';
    if (!api_key) return { error: 'Cole a chave de API do Asaas.' };
    const email = str(fd, 'email', 200).toLowerCase() || cur.email || viewer.email || '';
    if (!EMAIL_RE.test(email)) return { error: 'Informe um e-mail válido para os avisos do Asaas.' };
    const chosen = str(fd, 'env', 20);
    const env = envOfKey(api_key) ?? (chosen === 'sandbox' ? 'sandbox' : 'production');
    // confere antes de salvar: chave errada não apaga a que já funcionava
    await checkKey({ api_key, env });
    await saveAsaas({ api_key, env, email });
    await ensureAsaasWebhook(`${await origin()}/api/asaas/webhook`);
    revalidatePath('/admin/config/pagamentos');
    return { ok: true };
  } catch (e) {
    return asaasFail(e);
  }
}

export async function recreateAsaasWebhook(): Promise<ActionResult> {
  try {
    await requireAdminAction();
    await ensureAsaasWebhook(`${await origin()}/api/asaas/webhook`);
    revalidatePath('/admin/config/pagamentos');
    return { ok: true };
  } catch (e) {
    return asaasFail(e);
  }
}

/** Cria ou atualiza no Asaas os links de todas as turmas à venda (ex.: logo depois de conectar). */
export async function syncAsaasClasses(): Promise<ActionResult> {
  try {
    await requireAdminAction();
    const site = await origin();
    const rows = await sql.query<{
      id: string;
      name: string;
      description: string;
      for_sale: boolean;
      price_monthly: number | null;
      price_yearly: number | null;
      price_lifetime: number | null;
      asaas_links: AsaasLinks;
    }>(`select id, name, description, for_sale, price_monthly, price_yearly, price_lifetime, asaas_links from classes where for_sale order by name`);
    for (const c of rows) {
      const s = await syncClassLinks({
        classId: c.id,
        name: c.name,
        description: c.description,
        forSale: true,
        prices: { monthly: c.price_monthly, yearly: c.price_yearly, lifetime: c.price_lifetime },
        links: c.asaas_links ?? {},
        successUrl: site.startsWith('https://') ? `${site}/cursos?comprou=1` : undefined,
      });
      await sql.exec(`update classes set asaas_links = $2, checkout_monthly = $3, checkout_yearly = $4, checkout_lifetime = $5 where id = $1`, [
        c.id,
        JSON.stringify(s.links),
        s.checkout.monthly,
        s.checkout.yearly,
        s.checkout.lifetime,
      ]);
    }
    revalidatePath('/admin/config/pagamentos');
    revalidatePath('/admin/turmas');
    revalidatePath('/comprar', 'layout');
    revalidatePath('/cursos');
    return { ok: true };
  } catch (e) {
    return asaasFail(e);
  }
}

export async function disconnectAsaas(): Promise<ActionResult> {
  try {
    await requireAdminAction();
    await sql.exec(`delete from integrations where id = 'asaas'`);
    revalidatePath('/admin/config/pagamentos');
    return { ok: true };
  } catch (e) {
    return fail(e);
  }
}
