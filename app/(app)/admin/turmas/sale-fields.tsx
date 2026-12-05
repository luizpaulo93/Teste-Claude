'use client';

import { ExternalLink, ShoppingBag } from 'lucide-react';
import Link from 'next/link';
import { useEffect, useState } from 'react';
import { ImageUpload } from '@/components/admin/uploads';
import { Field, Input, Select, Textarea } from '@/components/ui';
import { Spinner } from '@/components/ui-client';
import { cn } from '@/lib/utils';
import { kiwifyProducts } from '../people-actions';

export interface SaleInfo {
  category: string;
  for_sale: boolean;
  kiwify_product: string;
  price_monthly: number | null;
  price_yearly: number | null;
  price_lifetime: number | null;
  checkout_monthly: string;
  checkout_yearly: string;
  checkout_lifetime: string;
  sale_text: string;
  cover_url: string;
  /** links criados no Asaas, por plano */
  asaas_links?: Partial<Record<'monthly' | 'yearly' | 'lifetime', { url: string; active: boolean }>>;
}

const CATS = [
  { key: 'enem', label: 'ENEM e vestibulares' },
  { key: 'superior', label: 'Ensino superior' },
  { key: 'concurso', label: 'Concursos públicos' },
];
const PLANS = [
  { key: 'monthly', label: 'Mensal' },
  { key: 'yearly', label: 'Anual' },
  { key: 'lifetime', label: 'Vitalício (pagamento único)' },
] as const;
const money = (c: number | null) => (c == null ? '' : (c / 100).toFixed(2).replace('.', ','));

/**
 * Venda da turma: categoria na vitrine e, se estiver à venda, o preço de cada plano.
 * Com o Asaas conectado, a plataforma cria sozinha os links de pagamento (Pix e cartão) ao salvar.
 * Com a Kiwify: escolhe o produto e cola o link do checkout de cada plano (a Kiwify não deixa criar por fora).
 */
export function SaleFields({ sale, className }: { sale?: SaleInfo; className?: string }) {
  const [on, setOn] = useState(Boolean(sale?.for_sale));
  const [products, setProducts] = useState<{ id: string; name: string }[] | null>(null);
  const [connected, setConnected] = useState(true);
  const [asaas, setAsaas] = useState(false);
  const [err, setErr] = useState('');

  useEffect(() => {
    if (!on || products) return;
    void kiwifyProducts().then((r) => {
      setConnected(r.connected !== false);
      setAsaas(Boolean(r.asaas));
      if (r.error) setErr(r.error);
      setProducts(r.products ?? []);
    });
  }, [on, products]);

  return (
    <div className={cn('space-y-4 rounded-xl border border-line p-4', className)}>
      <Field label="Categoria na vitrine">
        <Select name="category" defaultValue={sale?.category ?? 'enem'}>
          {CATS.map((c) => (
            <option key={c.key} value={c.key}>
              {c.label}
            </option>
          ))}
        </Select>
      </Field>
      <label className="flex cursor-pointer items-start justify-between gap-4">
        <span>
          <span className="flex items-center gap-1.5 text-sm font-semibold text-ink">
            <ShoppingBag className="size-4 text-brand" /> Vender esta turma
          </span>
          <span className="mt-0.5 block text-xs text-muted">
            Aparece na vitrine e ganha uma página de vendas na plataforma. O pagamento é por Pix ou cartão.
          </span>
        </span>
        <input type="hidden" name="for_sale" value={on ? 'on' : ''} />
        <button
          type="button"
          role="switch"
          aria-checked={on}
          aria-label="Vender esta turma"
          onClick={() => setOn((v) => !v)}
          className={cn('relative mt-0.5 h-6 w-11 shrink-0 rounded-full transition-colors', on ? 'bg-brand' : 'bg-surface-3')}
        >
          <span className={cn('absolute top-0.5 left-0.5 size-5 rounded-full bg-white shadow transition-transform', on && 'translate-x-5')} />
        </button>
      </label>

      <div className={cn('space-y-4', !on && 'hidden')}>
        {products === null ? (
          <div className="flex h-11 items-center gap-2 text-xs text-muted">
            <Spinner /> Conferindo a conexão de pagamentos…
          </div>
        ) : asaas ? (
          <>
            <p className="rounded-lg border border-success/40 bg-success/10 p-3 text-xs text-ink-2">
              <b className="text-ink">Asaas conectado.</b> Ao salvar, a plataforma cria sozinha no Asaas o link de pagamento de cada plano com preço (mensal e
              anual viram assinatura; vitalício é pagamento único) e atualiza quando o preço mudar. Deixe o preço vazio para não vender o plano.
            </p>
            {PLANS.map((p) => {
              const l = sale?.asaas_links?.[p.key];
              return (
                <div key={p.key} className="grid items-end gap-2 rounded-lg border border-line p-3 sm:grid-cols-[9rem_1fr]">
                  <Field label={`Preço · ${p.label} (R$)`}>
                    <Input name={`price_${p.key}`} inputMode="decimal" defaultValue={money(sale?.[`price_${p.key}`] ?? null)} placeholder="Ex.: 49,90" />
                  </Field>
                  <p className="min-w-0 pb-3 text-xs">
                    {l?.active ? (
                      <a href={l.url} target="_blank" rel="noopener noreferrer" className="inline-flex max-w-full items-center gap-1 font-semibold text-brand">
                        <span className="truncate">{l.url.replace(/^https:\/\//, '')}</span> <ExternalLink className="size-3 shrink-0" />
                      </a>
                    ) : (
                      <span className="text-muted">O link é criado no Asaas ao salvar.</span>
                    )}
                  </p>
                </div>
              );
            })}
          </>
        ) : (
          <>
            <Field label="Produto na Kiwify" hint="O aviso de compra, cancelamento e reembolso desse produto libera ou tira o acesso a esta turma.">
              {products === null ? (
                <div className="flex h-11 items-center gap-2 text-xs text-muted">
                  <Spinner /> Buscando seus produtos na Kiwify…
                </div>
              ) : !connected ? (
                <p className="rounded-lg border border-warning/40 bg-warning/10 p-3 text-xs text-ink-2">
                  Conecte a Kiwify em{' '}
                  <Link href="/admin/config/pagamentos" className="font-semibold text-brand">
                    Configurações → Pagamentos
                  </Link>{' '}
                  para escolher o produto.
                </p>
              ) : (
                <Select name="kiwify_product" defaultValue={sale?.kiwify_product ?? ''}>
                  <option value="">Escolha o produto…</option>
                  {products.map((p) => (
                    <option key={p.id} value={p.id}>
                      {p.name}
                    </option>
                  ))}
                  {sale?.kiwify_product && !products.some((p) => p.id === sale.kiwify_product) && <option value={sale.kiwify_product}>Produto atual</option>}
                </Select>
              )}
              {err && <span className="mt-1 block text-xs text-danger">{err}</span>}
            </Field>
            <p className="text-xs text-muted">
              Crie o produto na Kiwify com os planos (mensal, anual e/ou vitalício) e o checkout com cartão e Pix. Depois cole aqui o link do checkout de cada
              plano que for vender.{' '}
              <a
                href="https://dashboard.kiwify.com.br/products"
                target="_blank"
                rel="noopener noreferrer"
                className="inline-flex items-center gap-0.5 font-semibold text-brand"
              >
                Abrir a Kiwify <ExternalLink className="size-3" />
              </a>
            </p>
            {PLANS.map((p) => (
              <div key={p.key} className="grid gap-2 rounded-lg border border-line p-3 sm:grid-cols-[1fr_9rem]">
                <Field label={`Link do checkout · ${p.label}`}>
                  <Input
                    name={`checkout_${p.key}`}
                    type="url"
                    inputMode="url"
                    defaultValue={sale?.[`checkout_${p.key}`] ?? ''}
                    placeholder="https://pay.kiwify.com.br/…"
                  />
                </Field>
                <Field label="Preço (R$)">
                  <Input name={`price_${p.key}`} inputMode="decimal" defaultValue={money(sale?.[`price_${p.key}`] ?? null)} placeholder="Ex.: 49,90" />
                </Field>
              </div>
            ))}
          </>
        )}
        <Field label="Texto da página de vendas" hint="O que o aluno ganha: aulas, listas, mentoria, simulados…">
          <Textarea name="sale_text" defaultValue={sale?.sale_text} rows={4} maxLength={4000} />
        </Field>
        <div className="space-y-1.5">
          <span className="font-mono text-[11px] tracking-[0.06em] text-muted uppercase">Capa da vitrine (16:9)</span>
          <ImageUpload name="cover_url" defaultValue={sale?.cover_url} folder="turmas" aspect="aspect-video" maxSize={1600} />
        </div>
      </div>
    </div>
  );
}
