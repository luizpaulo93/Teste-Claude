import Link from 'next/link';
import { Logo } from '@/components/logo';
import { getSettings, getViewer } from '@/lib/session';

/** Páginas de venda (abertas a qualquer pessoa, sem login) */
export default async function SalesLayout({ children }: { children: React.ReactNode }) {
  const [settings, viewer] = await Promise.all([getSettings(), getViewer()]);
  return (
    <div className="min-h-dvh bg-bg">
      <header className="sticky top-0 z-30 border-b border-line bg-bg/85 backdrop-blur-xl">
        <div className="mx-auto flex h-14 max-w-6xl items-center justify-between gap-3 px-4 sm:px-6">
          <Link href="/" className="flex min-w-0 items-center gap-2.5">
            <Logo className="size-7 text-ink" />
            <span className="truncate text-sm font-semibold tracking-wide text-ink uppercase">{settings.brand_name}</span>
          </Link>
          <nav className="flex items-center gap-1 text-sm">
            <Link href="/comprar" className="rounded-lg px-3 py-1.5 text-ink-2 hover:bg-surface-2 hover:text-ink">
              Cursos
            </Link>
            <Link href={viewer ? '/' : '/login'} className="rounded-lg bg-ink px-3 py-1.5 font-semibold text-bg">
              {viewer ? 'Plataforma' : 'Entrar'}
            </Link>
          </nav>
        </div>
      </header>
      <main className="mx-auto w-full max-w-6xl px-4 py-8 sm:px-6 sm:py-12">{children}</main>
    </div>
  );
}
