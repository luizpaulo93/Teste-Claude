import { CheckCircle2, CreditCard, ExternalLink } from 'lucide-react';
import type { Metadata } from 'next';
import { headers } from 'next/headers';
import { ActionForm } from '@/components/admin/action-form';
import { Card, Field, Input } from '@/components/ui';
import { ActionButton, SubmitButton } from '@/components/ui-client';
import { sql } from '@/lib/db';
import { getKiwify, kiwifyConnected } from '@/lib/kiwify';
import { connectKiwify, disconnectKiwify, recreateKiwifyWebhook } from '../config-actions';

export const metadata: Metadata = { title: 'Pagamentos · Configurações' };

/** Pagamentos: conexão com a Kiwify (chaves, webhook) e quais turmas estão à venda. */
export default async function PaymentsConfig() {
  const [cfg, selling] = await Promise.all([
    getKiwify(),
    sql.query<{ id: string; name: string; kiwify_product: string }>(`select id, name, kiwify_product from classes where for_sale order by name`),
  ]);
  const ok = kiwifyConnected(cfg);
  const h = await headers();
  const url = `${h.get('x-forwarded-proto') ?? 'https'}://${h.get('x-forwarded-host') ?? h.get('host')}/api/kiwify/webhook`;
  return (
    <div className="grid gap-6 xl:grid-cols-[minmax(0,1fr)_380px]">
      <Card className="space-y-4 p-5">
        <p className="flex items-center gap-2 text-sm font-bold text-ink">
          <CreditCard className="size-4 text-brand" /> Kiwify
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
              <ActionButton action={disconnectKiwify} confirm="Desconectar a Kiwify? As vendas param de liberar acesso sozinhas." success="Kiwify desconectada" variant="ghost">
                Desconectar
              </ActionButton>
            )}
          </div>
        </ActionForm>
      </Card>

      <div className="space-y-6 xl:self-start">
        <Card className="space-y-3 p-5">
          <p className="text-sm font-bold text-ink">Webhook</p>
          <p className="text-xs text-muted">
            A Kiwify avisa a plataforma quando uma compra é aprovada, renovada, atrasada, cancelada, reembolsada ou tem chargeback. A plataforma libera ou tira
            o acesso à turma sozinha.
          </p>
          <p className="rounded-lg bg-surface-2 p-2.5 font-mono text-[11px] break-all text-ink-2">{cfg.webhook_url || url}</p>
          <p className="text-xs">{cfg.webhook_token ? <span className="text-success">Webhook criado na Kiwify.</span> : <span className="text-warning">Webhook ainda não criado.</span>}</p>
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
                  {c.kiwify_product ? <span className="text-success">ligada</span> : <span className="text-warning">sem produto da Kiwify</span>}
                </li>
              ))}
            </ul>
          ) : (
            <p className="text-xs text-muted">Nenhuma turma à venda ainda.</p>
          )}
          <a href="https://dashboard.kiwify.com.br/" target="_blank" rel="noopener noreferrer" className="inline-flex items-center gap-1 text-xs font-semibold text-brand">
            Abrir a Kiwify <ExternalLink className="size-3" />
          </a>
        </Card>
      </div>
    </div>
  );
}
