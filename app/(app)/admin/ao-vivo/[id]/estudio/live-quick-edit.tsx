'use client';

import { ActionForm } from '@/components/admin/action-form';
import { Field, Input } from '@/components/ui';
import { SubmitButton } from '@/components/ui-client';
import { saveLiveBasics } from '../../../live-actions';
import { AudiencePicker, type AudienceOptions } from '../../lives-manager';

/** Editar pelo Estúdio: o nome da live e quem pode assistir (os PDFs ficam logo abaixo, no mesmo menu). */
export function LiveQuickEdit({
  id,
  title,
  audience,
  options,
  fromYoutube,
}: {
  id: string;
  title: string;
  audience: string[];
  options: AudienceOptions;
  fromYoutube: boolean;
}) {
  return (
    <ActionForm action={saveLiveBasics} success="Live atualizada" className="space-y-4">
      <input type="hidden" name="id" value={id} />
      <Field label="Nome da live">
        <Input name="title" defaultValue={title} required maxLength={160} />
      </Field>
      <AudiencePicker
        options={options}
        initial={audience}
        title="Liberar para"
        empty={fromYoutube ? 'Ninguém ainda: escolha as turmas ou a mentoria para liberar a live.' : 'Todos os alunos liberados (escolha abaixo para limitar).'}
      />
      <SubmitButton>Salvar</SubmitButton>
    </ActionForm>
  );
}
