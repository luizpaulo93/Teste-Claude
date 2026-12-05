import { NextResponse, type NextRequest } from 'next/server';
import { getKiwify, validSignature } from '@/lib/kiwify';
import { applyKiwifyEvent } from '@/lib/sales';

/**
 * Avisos da Kiwify (compra aprovada, renovação, atraso, cancelamento, reembolso, chargeback).
 * Só aceita aviso assinado com o token do webhook que a plataforma criou.
 */
export async function POST(req: NextRequest) {
  const raw = await req.text();
  const cfg = await getKiwify();
  if (!validSignature(raw, req.nextUrl.searchParams.get('signature'), cfg.webhook_token))
    return NextResponse.json({ error: 'assinatura inválida' }, { status: 401 });
  let body: Record<string, unknown>;
  try {
    body = JSON.parse(raw);
  } catch {
    return NextResponse.json({ error: 'json inválido' }, { status: 400 });
  }
  // alguns avisos vêm dentro de "order"
  const payload = (body.order && typeof body.order === 'object' ? { ...(body.order as Record<string, unknown>), ...body } : body) as Record<string, unknown>;
  try {
    const r = await applyKiwifyEvent(payload);
    return NextResponse.json(r);
  } catch (e) {
    console.error('[kiwify webhook]', e);
    // erro do nosso lado: a Kiwify tenta de novo
    return NextResponse.json({ error: 'falha ao registrar' }, { status: 500 });
  }
}
