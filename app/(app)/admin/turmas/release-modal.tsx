'use client';

import { KeyRound, Trash2 } from 'lucide-react';
import { useState } from 'react';
import { ActionForm } from '@/components/admin/action-form';
import { toast } from '@/components/toast';
import { Field, Input, Textarea } from '@/components/ui';
import { ActionButton, Modal, SubmitButton } from '@/components/ui-client';
import { cn, formatDate } from '@/lib/utils';
import { endRelease, releaseClass } from '../people-actions';

export interface Release {
  email: string;
  until: string | null;
}

/** Liberar a turma sem pagamento: e-mails (um por linha), sem prazo ou até uma data; e quem já foi liberado. */
export function ReleaseModal({ cls, releases, onClose }: { cls: { id: string; name: string } | null; releases: Release[]; onClose: () => void }) {
  const [limited, setLimited] = useState(false);
  return (
    <Modal open={Boolean(cls)} onClose={onClose} title={cls ? `Liberar · ${cls.name}` : ''} size="md">
      {cls && (
        <div className="space-y-5">
          <ActionForm
            action={async (fd) => {
              const r = await releaseClass(fd);
              if (r.ok) toast(`${r.count} ${r.count === 1 ? 'pessoa liberada' : 'pessoas liberadas'}`);
              return r.ok ? { ok: true } : r;
            }}
            resetOnSuccess
            className="space-y-4"
          >
            <input type="hidden" name="class_id" value={cls.id} />
            <Field label="E-mails do Google" hint="Um por linha (ou separados por vírgula). Sem pagamento: não entra no faturamento.">
              <Textarea name="emails" rows={4} required placeholder={'maria@gmail.com\njoao@gmail.com'} />
            </Field>
            <div className="space-y-2">
              <span className="font-mono text-[11px] tracking-[0.06em] text-muted uppercase">Validade</span>
              <div className="grid grid-cols-2 gap-2">
                {[
                  { v: false, label: 'Sem prazo' },
                  { v: true, label: 'Até uma data' },
                ].map((o) => (
                  <button
                    key={o.label}
                    type="button"
                    onClick={() => setLimited(o.v)}
                    aria-pressed={limited === o.v}
                    className={cn('h-10 rounded-lg border text-sm font-medium', limited === o.v ? 'border-ink bg-ink text-bg' : 'border-line text-ink-2 hover:bg-surface-2')}
                  >
                    {o.label}
                  </button>
                ))}
              </div>
              {limited && <Input name="until" type="date" required min={new Date(Date.now() + 86400000).toISOString().slice(0, 10)} />}
            </div>
            <SubmitButton>
              <KeyRound className="size-4" /> Liberar acesso
            </SubmitButton>
          </ActionForm>

          <div className="space-y-2 border-t border-line pt-4">
            <p className="font-mono text-[11px] tracking-[0.06em] text-muted uppercase">Liberados manualmente ({releases.length})</p>
            {releases.length ? (
              <ul className="space-y-1.5">
                {releases.map((r) => (
                  <li key={r.email} className="flex items-center gap-2 rounded-lg border border-line px-3 py-2 text-sm">
                    <span className="min-w-0 flex-1 truncate text-ink">{r.email}</span>
                    <span className="shrink-0 text-xs text-muted">{r.until ? `até ${formatDate(r.until)}` : 'sem prazo'}</span>
                    <ActionButton
                      action={() => endRelease(cls.id, r.email)}
                      confirm={`Tirar o acesso de ${r.email} a esta turma?`}
                      success="Acesso retirado"
                      variant="ghost"
                      size="sm"
                      className="px-1.5 hover:text-danger"
                      title="Tirar acesso"
                    >
                      <Trash2 className="size-3.5" />
                    </ActionButton>
                  </li>
                ))}
              </ul>
            ) : (
              <p className="text-xs text-muted">Ninguém liberado manualmente nesta turma.</p>
            )}
          </div>
        </div>
      )}
    </Modal>
  );
}
