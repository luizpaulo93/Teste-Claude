import { NextResponse, type NextRequest } from 'next/server';
import { getAsaas, validToken } from '@/lib/asaas';
import { applyAsaasEvent } from '@/lib/sales';

/**
 * Avisos do Asaas (pagamento confirmado/recebido, atraso, reembolso, chargeback, assinatura cancelada).
 * Só aceita aviso com o token do webhook que a plataforma criou (header asaas-access-token).
 */
export async function POST(req: NextRequest) {
  const cfg = await getAsaas();
  if (!validToken(req.headers.get('asaas-access-token'), cfg.webhook_token)) return NextResponse.json({ error: 'token inválido' }, { status: 401 });
  let body: Record<string, unknown>;
  try {
    body = (await req.json()) as Record<string, unknown>;
  } catch {
    return NextResponse.json({ error: 'json inválido' }, { status: 400 });
  }
  try {
    return NextResponse.json(await applyAsaasEvent(body));
  } catch (e) {
    console.error('[asaas webhook]', e);
    // erro do nosso lado: o Asaas tenta de novo
    return NextResponse.json({ error: 'falha ao registrar' }, { status: 500 });
  }
}
