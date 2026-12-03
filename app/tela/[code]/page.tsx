import type { Metadata } from 'next';
import { ScreenViewer } from './viewer';

export const metadata: Metadata = { title: 'Tela do Estúdio', robots: { index: false } };

/** Aparelho da sala (TV, projetor, computador) assistindo à tela do Estúdio pelo código. */
export default async function TelaPage({ params }: { params: Promise<{ code: string }> }) {
  const { code } = await params;
  return <ScreenViewer code={/^[a-z0-9]{6}$/.test(code) ? code : ''} />;
}
