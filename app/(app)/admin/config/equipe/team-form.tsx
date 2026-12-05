'use client';

import { ShieldCheck, Trash2, Wallet } from 'lucide-react';
import { ActionForm } from '@/components/admin/action-form';
import { Card, Input } from '@/components/ui';
import { ActionButton, SubmitButton } from '@/components/ui-client';
import { addAdmin, removeAdmin } from '../../misc-actions';
import { addStaff, removeStaff } from '../config-actions';

function People({ list, onRemove, empty }: { list: string[]; onRemove: (e: string) => Promise<unknown>; empty: string }) {
  if (!list.length) return <p className="mb-4 text-xs text-muted">{empty}</p>;
  return (
    <ul className="mb-4 space-y-2">
      {list.map((email) => (
        <li key={email} className="flex items-center gap-2 rounded-xl border border-line bg-surface-2/60 px-3 py-2 text-sm">
          <span className="min-w-0 flex-1 truncate text-ink">{email}</span>
          <ActionButton
            action={() => onRemove(email) as Promise<{ error?: string } | void>}
            confirm={`Tirar ${email} deste setor?`}
            success="Acesso removido"
            variant="ghost"
            size="sm"
            className="px-1.5 hover:text-danger"
            title="Remover"
          >
            <Trash2 className="size-3.5" />
          </ActionButton>
        </li>
      ))}
    </ul>
  );
}

/** Cada setor com a sua equipe: quem entra com o e-mail do Google vê só o seu setor. */
export function TeamForm({ admins, billing }: { admins: string[]; billing: string[] }) {
  return (
    <div className="grid gap-6 lg:grid-cols-2">
      <Card className="p-5">
        <p className="flex items-center gap-2 text-sm font-bold text-ink">
          <ShieldCheck className="size-4 text-brand" /> Administradores
        </p>
        <p className="mt-1 mb-4 text-xs text-muted">Acesso total ao painel. Use o e-mail do Google com que a pessoa entra.</p>
        <People list={admins} onRemove={removeAdmin} empty="Nenhum administrador." />
        <ActionForm action={addAdmin} success="Administrador adicionado" resetOnSuccess className="flex gap-2">
          <Input name="email" type="email" required placeholder="email@gmail.com" className="h-10" />
          <SubmitButton size="md" pendingText="…">
            Adicionar
          </SubmitButton>
        </ActionForm>
      </Card>
      <Card className="p-5">
        <p className="flex items-center gap-2 text-sm font-bold text-ink">
          <Wallet className="size-4 text-brand" /> Faturamento
        </p>
        <p className="mt-1 mb-4 text-xs text-muted">
          Veem só o faturamento (vendas, assinaturas, cancelamentos e reembolsos). Não mexem em alunos, cursos nem configurações.
        </p>
        <People list={billing} onRemove={(e) => removeStaff(e, 'faturamento')} empty="Ninguém além dos administradores." />
        <ActionForm action={addStaff} success="Pessoa adicionada ao faturamento" resetOnSuccess className="flex gap-2">
          <input type="hidden" name="sector" value="faturamento" />
          <Input name="email" type="email" required placeholder="email@gmail.com" className="h-10" />
          <SubmitButton size="md" pendingText="…">
            Adicionar
          </SubmitButton>
        </ActionForm>
      </Card>
    </div>
  );
}
