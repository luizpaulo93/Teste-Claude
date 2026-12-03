'use server';

import { fail, requireAdminAction } from '@/lib/admin/guard';
import { sql } from '@/lib/db';
import { isDocId } from '@/lib/utils';

/**
 * Transmitir a tela do Estúdio para aparelhos da mesma rede (TV, projetor, computador da sala).
 * O servidor só combina a ligação (oferta de quem assiste → resposta do Estúdio); a imagem vai direto
 * entre os aparelhos, na qualidade da live. Não grava e não manda para o YouTube.
 */

const ALPHA = 'abcdefghjkmnpqrstuvwxyz23456789';
const newCode = () => Array.from(crypto.getRandomValues(new Uint8Array(6)), (b) => ALPHA[b % ALPHA.length]).join('');
const okCode = (c: unknown) => typeof c === 'string' && /^[a-z0-9]{6}$/.test(c);

export async function startCast(liveId: string): Promise<{ code?: string; error?: string }> {
  try {
    await requireAdminAction();
    if (!isDocId(liveId)) return { error: 'Inválido.' };
    // um compartilhamento por live: o anterior termina
    await sql.exec(`update screen_casts set ended_at = now() where live_id = $1 and ended_at is null`, [liveId]);
    const code = newCode();
    await sql.exec(`insert into screen_casts (code, live_id) values ($1, $2)`, [code, liveId]);
    return { code };
  } catch (e) {
    return fail(e);
  }
}

/** Pedidos novos de quem quer assistir (entregues uma vez só). */
export async function castPoll(code: string): Promise<{ offers: { peer: string; sdp: string }[]; on: boolean }> {
  await requireAdminAction();
  if (!okCode(code)) return { offers: [], on: false };
  const live = await sql.one(`select 1 from screen_casts where code = $1 and ended_at is null`, [code]);
  if (!live) return { offers: [], on: false };
  const offers = await sql.query<{ peer: string; sdp: string }>(
    `delete from screen_signals where code = $1 and dir = 'up' returning peer, sdp`,
    [code],
  );
  // limpeza: combinações antigas que ninguém buscou
  await sql.exec(`delete from screen_signals where created_at < now() - interval '2 minutes'`);
  return { offers, on: true };
}

export async function castAnswer(code: string, peer: string, sdp: string) {
  await requireAdminAction();
  if (!okCode(code) || !/^[\w-]{6,64}$/.test(peer) || typeof sdp !== 'string' || sdp.length > 60_000) return { error: 'Inválido.' };
  await sql.exec(`delete from screen_signals where code = $1 and peer = $2 and dir = 'down'`, [code, peer]);
  await sql.exec(`insert into screen_signals (code, peer, dir, sdp) values ($1, $2, 'down', $3)`, [code, peer, sdp]);
  return { ok: true };
}

export async function endCast(code: string) {
  try {
    await requireAdminAction();
    if (!okCode(code)) return { ok: true };
    await sql.exec(`update screen_casts set ended_at = now() where code = $1`, [code]);
    await sql.exec(`delete from screen_signals where code = $1`, [code]);
    return { ok: true };
  } catch (e) {
    return fail(e);
  }
}
