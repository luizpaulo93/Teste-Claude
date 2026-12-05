import { MentoriaTabs } from '@/app/(app)/mentoria/tabs';
import { PageHeader } from '@/components/ui';

/** Configurações separadas por setor: cada aba cuida de uma parte da plataforma. */
export default function ConfigLayout({ children }: { children: React.ReactNode }) {
  return (
    <>
      <PageHeader title="Configurações" />
      <div className="mb-6">
        <MentoriaTabs
          base="/admin/config"
          tabs={[
            { href: '', label: 'Geral' },
            { href: '/pagamentos', label: 'Pagamentos' },
            { href: '/equipe', label: 'Equipe e acessos' },
          ]}
        />
      </div>
      {children}
    </>
  );
}
