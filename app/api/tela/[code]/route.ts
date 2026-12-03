import { NextResponse, type NextRequest } from 'next/server';
import { sql } from '@/lib/db';

/**
 * Aparelho que assiste à tela do Estúdio (sem login: quem tem o código/QR assiste).
 * POST: manda a oferta da ligação direta. GET: busca a resposta do Estúdio e se ainda está no ar.
 */
const okCode = (c: string) => /^[a-z0-9]{6}$/.test(c);
const okPeer = (p: unknown): p is string => typeof p === 'string' && /^[\w-]{6,64}$/.test(p);

async function cast(code: string) {
  return sql.one<{ live_id: string; ended: boolean }>(`select live_id, ended_at is not null as ended from screen_casts where code = $1`, [code]);
}

export async function GET(req: NextRequest, { params }: { params: Promise<{ code: string }> }) {
  const { code } = await params;
  if (!okCode(code)) return NextResponse.json({ on: false }, { status: 404 });
  const c = await cast(code);
  if (!c || c.ended) return NextResponse.json({ on: false });
  const peer = req.nextUrl.searchParams.get('peer');
  if (!okPeer(peer)) return NextResponse.json({ on: true });
  const a = await sql.one<{ sdp: string }>(`delete from screen_signals where code = $1 and peer = $2 and dir = 'down' returning sdp`, [code, peer]);
  return NextResponse.json({ on: true, answer: a?.sdp ?? null });
}

export async function POST(req: NextRequest, { params }: { params: Promise<{ code: string }> }) {
  const { code } = await params;
  if (!okCode(code)) return NextResponse.json({ error: 'Código inválido.' }, { status: 404 });
  const c = await cast(code);
  if (!c || c.ended) return NextResponse.json({ error: 'A transmissão terminou.' }, { status: 410 });
  const body = (await req.json().catch(() => null)) as { peer?: unknown; sdp?: unknown } | null;
  if (!okPeer(body?.peer) || typeof body?.sdp !== 'string' || body.sdp.length > 60_000 || !body.sdp.startsWith('v=0'))
    return NextResponse.json({ error: 'Pedido inválido.' }, { status: 400 });
  // trava contra abuso: no máximo 40 pedidos esperando por compartilhamento
  const n = await sql.one<{ n: number }>(`select count(*)::int as n from screen_signals where code = $1 and dir = 'up'`, [code]);
  if ((n?.n ?? 0) >= 40) return NextResponse.json({ error: 'Muitos pedidos. Tente de novo.' }, { status: 429 });
  await sql.exec(`delete from screen_signals where code = $1 and peer = $2`, [code, body.peer]);
  await sql.exec(`insert into screen_signals (code, peer, dir, sdp) values ($1, $2, 'up', $3)`, [code, body.peer, body.sdp]);
  return NextResponse.json({ ok: true });
}
