import type { Metadata } from 'next';
import { EmptyState } from '@/components/ui';
import { SaleCard } from '@/components/sales/sale-card';
import { CATEGORIES, classesForSale } from '@/lib/sales';

export const metadata: Metadata = { title: 'Cursos' };
export const revalidate = 60;

/** Vitrine pública: as turmas à venda, separadas por categoria. */
export default async function SalesCatalog() {
  const list = await classesForSale();
  return (
    <div className="space-y-10">
      <div>
        <p className="font-mono text-[11px] tracking-[0.08em] text-muted uppercase">Matrículas abertas</p>
        <h1 className="mt-1 text-3xl font-semibold tracking-tight text-ink">Escolha seu curso</h1>
      </div>
      {list.length ? (
        CATEGORIES.map((k) => {
          const items = list.filter((c) => c.category === k.key);
          if (!items.length) return null;
          return (
            <section key={k.key} className="space-y-3">
              <h2 className="text-lg font-semibold text-ink">{k.label}</h2>
              <div className="grid gap-3 sm:grid-cols-2 lg:grid-cols-3">
                {items.map((c) => (
                  <SaleCard key={c.id} c={c} />
                ))}
              </div>
            </section>
          );
        })
      ) : (
        <EmptyState title="Nenhum curso à venda no momento" description="Volte em breve." />
      )}
    </div>
  );
}
