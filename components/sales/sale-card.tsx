import { ArrowRight } from 'lucide-react';
import Link from 'next/link';
import { Logo } from '@/components/logo';
import { brl, categoryLabel, type SaleClass } from '@/lib/sales';

/** Menor preço da turma, para o cartão ("a partir de") */
export function cheapest(c: SaleClass) {
  const opts = [
    c.checkout_monthly && c.price_monthly != null ? { v: c.price_monthly, per: '/mês' } : null,
    c.checkout_yearly && c.price_yearly != null ? { v: c.price_yearly, per: '/ano' } : null,
    c.checkout_lifetime && c.price_lifetime != null ? { v: c.price_lifetime, per: ' vitalício' } : null,
  ].filter((x): x is { v: number; per: string } => Boolean(x));
  const monthly = opts.find((o) => o.per === '/mês');
  return monthly ?? opts.sort((a, b) => a.v - b.v)[0] ?? null;
}

/** Cartão da vitrine: capa, categoria, nome e o menor preço; abre a página de vendas. */
export function SaleCard({ c }: { c: SaleClass }) {
  const low = cheapest(c);
  return (
    <Link href={`/comprar/${c.id}`} className="group flex flex-col overflow-hidden rounded-xl border border-line bg-surface transition hover:border-line-strong">
      <div className="relative aspect-video overflow-hidden bg-surface-2">
        {c.cover_url ? (
          // eslint-disable-next-line @next/next/no-img-element
          <img src={c.cover_url} alt="" className="size-full object-cover transition duration-500 group-hover:scale-[1.03]" loading="lazy" />
        ) : (
          <div className="hero-fallback grid size-full place-items-center">
            <Logo className="size-12 text-white/80" />
          </div>
        )}
      </div>
      <div className="flex flex-1 flex-col gap-1.5 p-4">
        <span className="font-mono text-[10.5px] tracking-[0.06em] text-muted uppercase">{categoryLabel(c.category)}</span>
        <span className="line-clamp-2 font-semibold text-ink">{c.name}</span>
        {c.description && <span className="line-clamp-2 text-xs text-muted">{c.description}</span>}
        <span className="mt-auto flex items-center justify-between gap-2 pt-2 text-sm">
          <span className="num text-ink">{low ? <>a partir de <b>{brl(low.v)}</b>{low.per}</> : 'Ver planos'}</span>
          <ArrowRight className="size-4 text-brand transition group-hover:translate-x-0.5" />
        </span>
      </div>
    </Link>
  );
}
