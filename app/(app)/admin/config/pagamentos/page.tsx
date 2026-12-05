import { CheckCircle2, CreditCard, ExternalLink } from 'lucide-react';
import type { Metadata } from 'next';
import { headers } from 'next/headers';
import { ActionForm } from '@/components/admin/action-form';
import { Card, Field, Input, Select } from '@/components/ui';
import { ActionButton, SubmitButton } from '@/components/ui-client';
import { sql } from '@/lib/db';
import { asaasConnected, getAsaas, type AsaasLinks } from '@/lib/asaas';
import { getKiwify, kiwifyConnected } from '@/lib/kiwify';
import { requireAdmin } from '@/lib/session';
import {
  connectAsaas,
  connectKiwify,
  disconnectAsaas,
  disconnectKiwify,
  recreateAsaasWebhook,
  recreateKiwifyWebhook,
  syncAsaasClasses,
} from '../config-actions';

export const metadata: Metadata = { title: 'Pagamentos · Configurações' };

/**
 * Pagamentos: Asaas (a plataforma cria os links de pagamento sozinha) ou Kiwify (links colados à mão),
 * webhooks e quais turmas estão à venda.
 */
export default async function PaymentsConfig() {
  const [viewer, cfg, asaas, selling] = await Promise.all([
    requireAdmin(),
    getKiwify(),
    getAsaas(),
    sql.query<{ id: string; name: string; kiwify_product: string; asaas_links: AsaasLinks }>(
      `select id, name, kiwify_product, asaas_links from classes where for_sale order by name`,
    ),
  ]);
  const ok = kiwifyConnected(cfg);
  const aOk = asaasConnected(asaas);
  const h = await headers();
  const site = `${h.get('x-forwarded-proto') ?? 'https'}://${h.get('x-forwarded-host') ?? h.get('host')}`;
  const url = `${site}/api/kiwify/webhook`;
  return (
    <div className="grid gap-6 xl:grid-cols-[minmax(0,1fr)_380px]">
      <div className="space-y-6">
        <Card className="space-y-4 p-5">
          <p className="flex items-center gap-2 text-sm font-bold text-ink">
            <CreditCard className="size-4 text-brand" /> Asaas
            <span className="rounded-full bg-brand/10 px-2 py-0.5 text-[10px] font-semibold text-brand">automático</span>
            {aOk && (
              <span className="ml-auto flex items-center gap-1 text-xs font-medium text-success">
                <CheckCircle2 className="size-3.5" /> Conectado{asaas.env === 'sandbox' ? ' (testes)' : ''}
              </span>
            )}
          </p>
          <ol className="list-decimal space-y-1 pl-5 text-xs text-ink-2">
            <li>
              No Asaas, abra <b>Integrações → Chaves de API</b>, gere uma chave e copie.
            </li>
            <li>Cole aqui e toque em Conectar: a plataforma confere a chave e cria sozinha o webhook.</li>
            <li>
              Em <b>Turmas</b>, ligue &quot;Vender esta turma&quot; e ponha os preços. Ao salvar, a plataforma cria no Asaas o link de cada plano (Pix e cartão;
              mensal e anual como assinatura) e coloca na página de vendas.
            </li>
          </ol>
          <ActionForm action={connectAsaas} success="Asaas conectado e webhook criado" className="space-y-3">
            <Field label="Chave de API" hint="Fica guardada só no servidor. Chave de testes (sandbox) também funciona.">
              <Input name="api_key" type="password" placeholder={asaas.api_key ? '•••••• (já salva)' : '$aact_prod_…'} autoComplete="off" />
            </Field>
            <div className="grid gap-3 sm:grid-cols-2">
              <Field label="E-mail para avisos do Asaas" hint="Se o webhook falhar, o Asaas avisa aqui.">
                <Input name="email" type="email" defaultValue={asaas.email ?? viewer.email} autoComplete="off" />
              </Field>
              <Field label="Ambiente" hint="Descobre sozinho pela chave.">
                <Select name="env" defaultValue={asaas.env ?? 'production'}>
                  <option value="production">Produção (vendas de verdade)</option>
                  <option value="sandbox">Testes (sandbox)</option>
                </Select>
              </Field>
            </div>
            <div className="flex flex-wrap gap-2">
              <SubmitButton>{aOk ? 'Salvar e reconectar' : 'Conectar'}</SubmitButton>
              {aOk && (
                <ActionButton action={syncAsaasClasses} success="Links das turmas à venda criados/atualizados no Asaas" variant="secondary">
                  Criar links das turmas à venda
                </ActionButton>
              )}
              {aOk && (
                <ActionButton
                  action={disconnectAsaas}
                  confirm="Desconectar o Asaas? As vendas param de liberar acesso sozinhas."
                  success="Asaas desconectado"
                  variant="ghost"
                >
                  Desconectar
                </ActionButton>
              )}
            </div>
          </ActionForm>
        </Card>

        <Card className="space-y-4 p-5">
          <p className="flex items-center gap-2 text-sm font-bold text-ink">
            <CreditCard className="size-4 text-brand" /> Kiwify
            <span className="rounded-full bg-surface-2 px-2 py-0.5 text-[10px] font-semibold text-muted">links colados à mão</span>
            {ok && (
              <span className="ml-auto flex items-center gap-1 text-xs font-medium text-success">
                <CheckCircle2 className="size-3.5" /> Conectada
              </span>
            )}
          </p>
          <ol className="list-decimal space-y-1 pl-5 text-xs text-ink-2">
            <li>
              Na Kiwify, abra <b>Apps → API → Criar API Key</b> e copie o Client ID, o Client Secret e o Account ID.
            </li>
            <li>Cole aqui e toque em Conectar: a plataforma confere as chaves e cria sozinha o webhook.</li>
            <li>
              Em <b>Turmas</b>, ligue &quot;Vender esta turma&quot;, escolha o produto da Kiwify e cole o link do checkout de cada plano.
            </li>
          </ol>
          <ActionForm action={connectKiwify} success="Kiwify conectada e webhook criado" className="space-y-3">
            <Field label="Client ID">
              <Input name="client_id" placeholder={cfg.client_id ? '•••••• (já salvo)' : ''} autoComplete="off" />
            </Field>
            <Field label="Client Secret">
              <Input name="client_secret" type="password" placeholder={cfg.client_secret ? '•••••• (já salvo)' : ''} autoComplete="off" />
            </Field>
            <Field label="Account ID">
              <Input name="account_id" placeholder={cfg.account_id ? '•••••• (já salvo)' : ''} autoComplete="off" />
            </Field>
            <div className="flex flex-wrap gap-2">
              <SubmitButton>{ok ? 'Salvar e reconectar' : 'Conectar'}</SubmitButton>
              {ok && (
                <ActionButton
                  action={disconnectKiwify}
                  confirm="Desconectar a Kiwify? As vendas param de liberar acesso sozinhas."
                  success="Kiwify desconectada"
                  variant="ghost"
                >
                  Desconectar
                </ActionButton>
              )}
            </div>
          </ActionForm>
        </Card>
      </div>

      <div className="space-y-6 xl:self-start">
        <Card className="space-y-3 p-5">
          <p className="text-sm font-bold text-ink">Webhook do Asaas</p>
          <p className="text-xs text-muted">
            O Asaas avisa a plataforma quando um pagamento é confirmado, atrasa, é reembolsado ou tem chargeback, e quando a assinatura é cancelada. A
            plataforma libera ou tira o acesso à turma sozinha (atraso: mais 7 dias de acesso).
          </p>
          <p className="rounded-lg bg-surface-2 p-2.5 font-mono text-[11px] break-all text-ink-2">{asaas.webhook_url || `${site}/api/asaas/webhook`}</p>
          <p className="text-xs">
            {asaas.webhook_token ? (
              <span className="text-success">Webhook criado no Asaas.</span>
            ) : (
              <span className="text-warning">Webhook ainda não criado.</span>
            )}
          </p>
          {aOk && (
            <ActionButton action={recreateAsaasWebhook} success="Webhook criado de novo" variant="secondary" size="sm">
              Criar o webhook de novo
            </ActionButton>
          )}
        </Card>
        <Card className="space-y-3 p-5">
          <p className="text-sm font-bold text-ink">Webhook da Kiwify</p>
          <p className="text-xs text-muted">
            A Kiwify avisa a plataforma quando uma compra é aprovada, renovada, atrasada, cancelada, reembolsada ou tem chargeback. A plataforma libera ou tira
            o acesso à turma sozinha.
          </p>
          <p className="rounded-lg bg-surface-2 p-2.5 font-mono text-[11px] break-all text-ink-2">{cfg.webhook_url || url}</p>
          <p className="text-xs">
            {cfg.webhook_token ? (
              <span className="text-success">Webhook criado na Kiwify.</span>
            ) : (
              <span className="text-warning">Webhook ainda não criado.</span>
            )}
          </p>
          {ok && (
            <ActionButton action={recreateKiwifyWebhook} success="Webhook criado de novo" variant="secondary" size="sm">
              Criar o webhook de novo
            </ActionButton>
          )}
        </Card>
        <Card className="space-y-2 p-5">
          <p className="text-sm font-bold text-ink">Turmas à venda</p>
          {selling.length ? (
            <ul className="space-y-1.5 text-xs">
              {selling.map((c) => (
                <li key={c.id} className="flex items-center justify-between gap-2">
                  <span className="truncate text-ink">{c.name}</span>
                  {aOk ? (
                    Object.values(c.asaas_links ?? {}).some((l) => l?.active) ? (
                      <span className="text-success">links no Asaas</span>
                    ) : (
                      <span className="text-warning">sem link no Asaas</span>
                    )
                  ) : c.kiwify_product ? (
                    <span className="text-success">ligada</span>
                  ) : (
                    <span className="text-warning">sem produto da Kiwify</span>
                  )}
                </li>
              ))}
            </ul>
          ) : (
            <p className="text-xs text-muted">Nenhuma turma à venda ainda.</p>
          )}
          <a
            href="https://dashboard.kiwify.com.br/"
            target="_blank"
            rel="noopener noreferrer"
            className="inline-flex items-center gap-1 text-xs font-semibold text-brand"
          >
            Abrir a Kiwify <ExternalLink className="size-3" />
          </a>
        </Card>
      </div>
    </div>
  );
}
