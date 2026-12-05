import type { Metadata } from 'next';
import { sql } from '@/lib/db';
import { BOOTSTRAP_ADMIN } from '@/lib/session';
import { TeamForm } from './team-form';

export const metadata: Metadata = { title: 'Equipe · Configurações' };

/** Equipe por setor: administradores (tudo) e quem só acompanha o faturamento. */
export default async function TeamConfig() {
  const [admins, staff] = await Promise.all([
    sql.query<{ email: string }>(`select email from admins`),
    sql.query<{ email: string; sector: string }>(`select email, sector from staff_access order by email`),
  ]);
  return (
    <TeamForm
      admins={[BOOTSTRAP_ADMIN, ...admins.map((r) => r.email)].filter((v, i, a) => a.indexOf(v) === i).sort()}
      billing={staff.filter((s) => s.sector === 'faturamento').map((s) => s.email)}
    />
  );
}
