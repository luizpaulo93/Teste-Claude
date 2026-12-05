import { Check, ShieldCheck } from 'lucide-react';
import type { Metadata } from 'next';
import { notFound } from 'next/navigation';
import { Logo } from '@/components/logo';
import { getCatalogData } from '@/lib/db';
import { brl, categoryLabel, classForSale, PLANS } from '@/lib/sales';
import { getViewer } from '@/lib/session';
import { cn, isDocId } from '@/lib/utils';

export const revalidate = 60;

export async function generateMetadata({ params }: { params: Promise<{ id: string }> }): Promise<Metadata> {
  const { id } = await params;
  const c = isDocId(id) ? await classForSale(id) : null;
  return { title: c?.name ?? 'Curso', description: c?.description || undefined };
}

/**
 * Página de vendas da turma, montada pela plataforma: capa, texto, o que vem junto e os planos.
 * O pagamento é no checkout do Asaas ou da Kiwify (Pix e cartão); o aviso do pagamento libera a turma para o e-mail da compra.
 */
export default async function SalesPage({ params }: { params: Promise<{ id: string }> }) {
  const { id } = await params;
  if (!isDocId(id)) notFound();
  const [c, viewer, catalog] = await Promise.all([classForSale(id), getViewer(), getCatalogData()]);
  if (!c) notFound();
  const cls = catalog.classes.find((x) => x.id === id);
  const included = cls?.access_all
    ? ['Todos os cursos da plataforma, inclusive os novos']
    : catalog.courses.filter((x) => cls?.course_ids.includes(x.id)).map((x) => x.title);
  const plans = PLANS.map((p) => ({
    ...p,
    link: c[`checkout_${p.key}`],
    price: c[`price_${p.key}`],
  })).filter((p) => p.link);
  const best = plans.find((p) => p.key === 'yearly') ? 'yearly' : plans[0]?.key;
  const paragraphs = (c.sale_text || c.description).split(/\n{2,}|\n/).filter((x) => x.trim());

  return (
    <div className="grid gap-8 lg:grid-cols-[minmax(0,1fr)_380px] lg:items-start">
      <div className="min-w-0 space-y-6">
        <div className="overflow-hidden rounded-2xl border border-line bg-surface-2">
          {c.cover_url ? (
            // eslint-disable-next-line @next/next/no-img-element
            <img src={c.cover_url} alt="" className="aspect-video w-full object-cover" />
          ) : (
            <div className="hero-fallback grid aspect-video place-items-center">
              <Logo className="size-16 text-white/80" />
            </div>
          )}
        </div>
        <div>
          <p className="font-mono text-[11px] tracking-[0.08em] text-muted uppercase">{categoryLabel(c.category)}</p>
          <h1 className="mt-1 text-3xl font-semibold tracking-tight text-ink">{c.name}</h1>
        </div>
        {paragraphs.length > 0 && (
          <div className="space-y-3 text-[15px] leading-relaxed text-ink-2">
            {paragraphs.map((t, i) => (
              <p key={i}>{t}</p>
            ))}
          </div>
        )}
        {included.length > 0 && (
          <div className="rounded-xl border border-line bg-surface p-5">
            <p className="mb-3 font-mono text-[11px] tracking-[0.06em] text-muted uppercase">O que vem junto</p>
            <ul className="space-y-2 text-sm text-ink">
              {included.map((t) => (
                <li key={t} className="flex items-start gap-2">
                  <Check className="mt-0.5 size-4 shrink-0 text-success" /> {t}
                </li>
              ))}
            </ul>
          </div>
        )}
      </div>

      <aside className="space-y-3 lg:sticky lg:top-20">
        {plans.map((p) => (
          <div key={p.key} className={cn('rounded-xl border bg-surface p-5', p.key === best ? 'border-brand/60' : 'border-line')}>
            <div className="flex items-center justify-between gap-2">
              <p className="font-mono text-[11px] tracking-[0.06em] text-muted uppercase">{p.label}</p>
              {p.key === best && plans.length > 1 && <span className="rounded-md bg-brand-soft px-1.5 py-0.5 text-[10.5px] font-semibold text-brand uppercase">Melhor opção</span>}
            </div>
            <p className="num mt-2 text-3xl font-semibold text-ink">
              {p.price != null ? brl(p.price) : '—'}
              <span className="text-sm font-normal text-muted">{p.price != null ? p.per : ''}</span>
            </p>
            <a
              href={p.link}
              className="mt-4 flex h-11 w-full items-center justify-center rounded-lg bg-brand text-sm font-semibold text-white transition hover:bg-brand-strong"
            >
              {p.key === 'lifetime' ? 'Comprar' : 'Assinar'}
            </a>
            <p className="mt-2 text-center text-[11px] text-muted">
              {p.key === 'lifetime' ? 'Pagamento único: Pix ou cartão' : `Renova ${p.key === 'yearly' ? 'todo ano' : 'todo mês'}. Cancele quando quiser.`}
            </p>
          </div>
        ))}
        <div className="flex items-start gap-2 rounded-xl border border-line bg-surface p-4 text-xs text-ink-2">
          <ShieldCheck className="mt-0.5 size-4 shrink-0 text-success" />
          <span>
            Pagamento seguro por Pix ou cartão. <b className="text-ink">Use no checkout o mesmo e-mail do Google</b> com que você entra na plataforma
            {viewer ? (
              <>
                {' '}
                (<span className="text-ink">{viewer.email}</span>)
              </>
            ) : null}
            : o acesso é liberado sozinho para esse e-mail assim que o pagamento é aprovado.
          </span>
        </div>
      </aside>
    </div>
  );
}
