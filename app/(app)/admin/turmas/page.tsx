import type { Metadata } from 'next';
import { PageHeader } from '@/components/ui';
import { getCatalogData, sql } from '@/lib/db';
import { ClassesManager } from './classes-manager';
import type { SaleInfo } from './sale-fields';

export const metadata: Metadata = { title: 'Turmas · Admin' };

export default async function AdminClasses() {
  const [catalog, saleRows, rows, manual] = await Promise.all([
    getCatalogData(),
    sql.query<SaleInfo & { id: string }>(
      `select id, category, for_sale, kiwify_product, price_monthly, price_yearly, price_lifetime, checkout_monthly, checkout_yearly, checkout_lifetime,
              sale_text, cover_url, asaas_links from classes`,
    ),
    sql.query<{ class_id: string; n: number }>(`select class_id, count(*)::int as n from students where class_id is not null group by 1`),
    sql.query<{ class_id: string; email: string; until: string | null }>(
      `select class_id, email, current_period_end::text as until from purchases where provider = 'manual' and status = 'active' order by email`,
    ),
  ]);
  const releases: Record<string, { email: string; until: string | null }[]> = {};
  for (const m of manual) (releases[m.class_id] ??= []).push({ email: m.email, until: m.until });
  const counts: Record<string, number> = Object.fromEntries(rows.map((r) => [r.class_id, r.n]));
  const classes = [...catalog.classes].sort((a, b) => a.name.localeCompare(b.name));
  const links = classes.flatMap((c) => c.course_ids.map((course_id) => ({ class_id: c.id, course_id })));

  return (
    <>
      <PageHeader title="Turmas" />
      <ClassesManager
        classes={classes}
        links={links}
        courses={catalog.courses.map((c) => ({ id: c.id, title: c.title, is_free: c.is_free }))}
        counts={counts}
        sales={Object.fromEntries(saleRows.map(({ id, ...r }) => [id, r]))}
        releases={releases}
      />
    </>
  );
}
