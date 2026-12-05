'use server';

import { revalidatePath, updateTag } from 'next/cache';
import { headers } from 'next/headers';
import { fail, requireAdminAction, str, type ActionResult } from '@/lib/admin/guard';
import { emailKey, sql } from '@/lib/db';
import { ensureWebhook, getKiwify, listProducts, saveKiwify } from '@/lib/kiwify';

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
