import { ArrowDownRight, CalendarClock, Infinity as InfinityIcon, Repeat, TrendingUp, Wallet } from 'lucide-react';
import type { Metadata } from 'next';
import { redirect } from 'next/navigation';
import { Badge, Card, EmptyState, PageHeader, Stat } from '@/components/ui';
import { sql } from '@/lib/db';
import { brl, revokeExpired } from '@/lib/sales';
import { requireViewer } from '@/lib/session';
import { formatDateTime } from '@/lib/utils';

export const metadata: Metadata = { title: 'Faturamento' };

const EVENT: Record<string, { label: string; tone: 'success' | 'warning' | 'danger' | 'neutral' | 'brand' }> = {
  approved: { label: 'Compra aprovada', tone: 'success' },
  renewed: { label: 'Renovação', tone: 'brand' },
  late: { label: 'Atrasada', tone: 'warning' },
  canceled: { label: 'Cancelada', tone: 'neutral' },
  refunded: { label: 'Reembolso', tone: 'danger' },
  chargeback: { label: 'Chargeback', tone: 'danger' },
};
const PLAN: Record<string, string> = { monthly: 'Mensal', yearly: 'Anual', lifetime: 'Vitalício' };

/** Faturamento das vendas (Asaas ou Kiwify): receita, assinaturas, cancelamentos e reembolsos. Admin e equipe do faturamento. */
export default async function Faturamento() {
  const viewer = await requireViewer();
  if (!viewer.canBilling) redirect('/');
  await revokeExpired().catch(() => 0);
  const [money, subs, months, byClass, recent] = await Promise.all([
    sql.one<{ month: number; year: number; lost_month: number; refunds_month: number; cancels_month: number }>(
      `select
         coalesce(sum(amount) filter (where event in ('approved','renewed') and created_at >= date_trunc('month', now())), 0)::int
           - coalesce(sum(amount) filter (where event in ('refunded','chargeback') and created_at >= date_trunc('month', now())), 0)::int as month,
         coalesce(sum(amount) filter (where event in ('approved','renewed') and created_at >= date_trunc('year', now())), 0)::int
           - coalesce(sum(amount) filter (where event in ('refunded','chargeback') and created_at >= date_trunc('year', now())), 0)::int as year,
         coalesce(sum(amount) filter (where event in ('refunded','chargeback') and created_at >= date_trunc('month', now())), 0)::int as lost_month,
         count(*) filter (where event in ('refunded','chargeback') and created_at >= date_trunc('month', now()))::int as refunds_month,
         count(*) filter (where event = 'canceled' and created_at >= date_trunc('month', now()))::int as cancels_month
       from payment_events`,
    ),
    sql.one<{ active: number; mrr: number; lifetime: number; late: number }>(
      `select count(*) filter (where plan in ('monthly','yearly') and status in ('active','past_due'))::int as active,
              coalesce(sum(case when plan = 'monthly' then amount when plan = 'yearly' then amount / 12 else 0 end)
                filter (where status in ('active','past_due')), 0)::int as mrr,
              count(*) filter (where plan = 'lifetime' and status = 'active')::int as lifetime,
              count(*) filter (where status = 'past_due')::int as late
         from purchases`,
    ),
    sql.query<{ m: string; total: number }>(
      `select to_char(date_trunc('month', created_at), 'YYYY-MM') as m,
              (coalesce(sum(amount) filter (where event in ('approved','renewed')), 0) - coalesce(sum(amount) filter (where event in ('refunded','chargeback')), 0))::int as total
         from payment_events where created_at >= date_trunc('month', now()) - interval '11 months' group by 1 order by 1`,
    ),
    sql.query<{ name: string; total: number; active: number }>(
      `select coalesce(c.name, 'Produto sem turma') as name,
              (coalesce(sum(e.amount) filter (where e.event in ('approved','renewed') and e.created_at >= date_trunc('month', now())), 0)
                - coalesce(sum(e.amount) filter (where e.event in ('refunded','chargeback') and e.created_at >= date_trunc('month', now())), 0))::int as total,
              (select count(*) from purchases p where p.class_id = coalesce(c.id, '') and p.status in ('active','past_due'))::int as active
         from payment_events e left join classes c on c.id = e.class_id group by c.id, c.name order by 2 desc limit 30`,
    ),
    sql.query<{ created_at: string; email: string; class_name: string | null; plan: string; event: string; amount: number }>(
      `select e.created_at, e.email, c.name as class_name, e.plan, e.event, e.amount
         from payment_events e left join classes c on c.id = e.class_id order by e.created_at desc limit 60`,
    ),
  ]);
  const max = Math.max(1, ...months.map((m) => m.total));
  const monthName = (m: string) => new Date(`${m}-15T12:00:00Z`).toLocaleDateString('pt-BR', { month: 'short' }).replace('.', '');

  return (
    <>
      <PageHeader eyebrow="Vendas" title="Faturamento" />
      <div className="grid grid-cols-2 gap-3 lg:grid-cols-4">
        <Stat label="Receita do mês" value={brl(money?.month ?? 0)} hint={money?.lost_month ? `${brl(money.lost_month)} em reembolsos` : 'já descontados reembolsos'} icon={<Wallet className="size-4" />} />
        <Stat label="Receita do ano" value={brl(money?.year ?? 0)} icon={<TrendingUp className="size-4" />} />
        <Stat label="Assinaturas ativas" value={subs?.active ?? 0} hint={`${brl(subs?.mrr ?? 0)} por mês`} icon={<Repeat className="size-4" />} />
        <Stat label="Vitalícios" value={subs?.lifetime ?? 0} icon={<InfinityIcon className="size-4" />} />
        <Stat label="Atrasadas" value={subs?.late ?? 0} hint="o gateway tenta cobrar de novo" icon={<CalendarClock className="size-4" />} />
        <Stat label="Cancelamentos no mês" value={money?.cancels_month ?? 0} icon={<ArrowDownRight className="size-4" />} />
        <Stat label="Reembolsos no mês" value={money?.refunds_month ?? 0} icon={<ArrowDownRight className="size-4" />} />
      </div>

      <div className="mt-6 grid gap-6 lg:grid-cols-2">
        <Card className="p-5">
          <p className="mb-4 text-sm font-bold text-ink">Últimos 12 meses</p>
          {months.length ? (
            <div className="flex h-40 items-end gap-1.5">
              {months.map((m) => (
                <div key={m.m} className="flex min-w-0 flex-1 flex-col items-center gap-1">
                  <div className="w-full rounded-t bg-brand/80" style={{ height: `${Math.max(3, (Math.max(0, m.total) / max) * 120)}px` }} title={brl(m.total)} />
                  <span className="font-mono text-[10px] text-muted uppercase">{monthName(m.m)}</span>
                </div>
              ))}
            </div>
          ) : (
            <p className="text-sm text-muted">Sem vendas ainda.</p>
          )}
        </Card>
        <Card className="p-5">
          <p className="mb-3 text-sm font-bold text-ink">Por turma (este mês)</p>
          {byClass.length ? (
            <ul className="divide-y divide-line text-sm">
              {byClass.map((c) => (
                <li key={c.name} className="flex items-center justify-between gap-3 py-2">
                  <span className="min-w-0 truncate text-ink">{c.name}</span>
                  <span className="num shrink-0 text-ink-2">
                    {brl(c.total)} · {c.active} ativo{c.active === 1 ? '' : 's'}
                  </span>
                </li>
              ))}
            </ul>
          ) : (
            <p className="text-sm text-muted">Sem vendas ainda.</p>
          )}
        </Card>
      </div>

      <Card className="mt-6 overflow-hidden">
        <p className="border-b border-line p-4 text-sm font-bold text-ink sm:p-5">Movimentações</p>
        {recent.length ? (
          <ul className="divide-y divide-line">
            {recent.map((r, i) => (
              <li key={i} className="flex flex-wrap items-center gap-x-3 gap-y-1 px-4 py-3 text-sm sm:px-5">
                <Badge tone={EVENT[r.event]?.tone ?? 'neutral'}>{EVENT[r.event]?.label ?? r.event}</Badge>
                <span className="min-w-0 flex-1 truncate text-ink">{r.email}</span>
                <span className="text-xs text-muted">
                  {r.class_name ?? 'sem turma'} · {PLAN[r.plan] ?? r.plan}
                </span>
                <span className={r.event === 'refunded' || r.event === 'chargeback' ? 'num text-danger' : 'num text-ink'}>
                  {r.amount ? `${r.event === 'refunded' || r.event === 'chargeback' ? '−' : ''}${brl(r.amount)}` : '—'}
                </span>
                <span className="w-full text-[11px] text-muted sm:w-auto">{formatDateTime(r.created_at)}</span>
              </li>
            ))}
          </ul>
        ) : (
          <div className="p-6">
            <EmptyState icon={<Wallet className="size-5" />} title="Nenhuma venda ainda" description="As vendas aparecem aqui quando o Asaas ou a Kiwify avisar a plataforma." />
          </div>
        )}
      </Card>
    </>
  );
}
