import type { Metadata } from 'next';
import { Compass } from 'lucide-react';
import { CourseCard } from '@/components/course/course-card';
import { EmptyState, PageHeader } from '@/components/ui';
import { courseProgress, getCatalog, getMyProgress } from '@/lib/data';
import { getCatalogData } from '@/lib/db';
import { canAccessCourse, getSettings, requireViewer } from '@/lib/session';
import { CategoryFilter } from './category-filter';
import Link from 'next/link';
import { SaleCard } from '@/components/sales/sale-card';
import { CATEGORIES, classesForSale } from '@/lib/sales';
import { cn } from '@/lib/utils';

export const metadata: Metadata = { title: 'Vitrine' };

export default async function CoursesPage({ searchParams }: { searchParams: Promise<{ c?: string; v?: string }> }) {
  const viewer = await requireViewer();
  const [{ c, v }, settings, { courses, lessonCount, courseLessons }, progress, forSale] = await Promise.all([
    searchParams,
    getSettings(),
    getCatalog(),
    getMyProgress(viewer.userId),
    classesForSale(),
  ]);
  // vitrine: turmas à venda por categoria (ENEM e vestibulares, Ensino superior, Concursos públicos)
  const cats = CATEGORIES.filter((k) => forSale.some((x) => x.category === k.key));
  const shelf = v ? forSale.filter((x) => x.category === v) : forSale;
  // Curso gratuito só aparece para quem não está em nenhuma turma
  const visible = courses.filter((x) => !(x.is_free && viewer.classGroup && !viewer.isAdmin));
  // Filtro: as tags que o admin criou (na ordem dele), só as que têm curso
  const { tags } = await getCatalogData();
  const used = new Set(visible.flatMap((x) => x.tag_ids ?? []));
  const categories = tags.filter((t) => used.has(t.id)).map((t) => ({ id: t.id, name: t.name }));
  const list = c ? visible.filter((x) => (x.tag_ids ?? []).includes(c)) : visible;

  return (
    <>
      <PageHeader eyebrow="Cursos à venda" title="Vitrine" />
      {forSale.length > 0 ? (
        <section className="mb-10 space-y-4">
          {cats.length > 1 && (
            <nav className="rail -mx-4 flex gap-1.5 overflow-x-auto px-4 sm:mx-0 sm:px-0" aria-label="Categorias">
              {[{ key: '', label: 'Todos' }, ...cats].map((k) => (
                <Link
                  key={k.key}
                  href={k.key ? `/cursos?v=${k.key}` : '/cursos'}
                  scroll={false}
                  aria-current={(v ?? '') === k.key ? 'page' : undefined}
                  className={cn(
                    'shrink-0 rounded-lg border px-3 py-1.5 text-sm font-medium transition',
                    (v ?? '') === k.key ? 'border-ink bg-ink text-bg' : 'border-line text-ink-2 hover:bg-surface-2',
                  )}
                >
                  {k.label}
                </Link>
              ))}
            </nav>
          )}
          {(v ? CATEGORIES.filter((k) => k.key === v) : cats).map((k) => {
            const items = shelf.filter((x) => x.category === k.key);
            if (!items.length) return null;
            return (
              <div key={k.key} className="space-y-3">
                <h2 className="text-base font-semibold text-ink">{k.label}</h2>
                <div className="grid gap-3 sm:grid-cols-2 xl:grid-cols-3">
                  {items.map((x) => (
                    <SaleCard key={x.id} c={x} />
                  ))}
                </div>
              </div>
            );
          })}
        </section>
      ) : null}
      <h2 className="mb-3 text-base font-semibold text-ink">{viewer.isMember ? 'Seus cursos' : 'Cursos'}</h2>
      {categories.length > 0 && <CategoryFilter categories={categories} active={c} />}
      {list.length ? (
        <div className="grid grid-cols-2 gap-x-3 gap-y-6 sm:grid-cols-3 sm:gap-x-4 md:grid-cols-4 xl:grid-cols-5">
          {list.map((course, i) => {
            const locked = !canAccessCourse(viewer, course, settings.restrict_to_student_list);
            const total = lessonCount.get(course.id) ?? 0;
            return (
              <div key={course.id} className="animate-slide-up" style={{ animationDelay: `${Math.min(i, 10) * 30}ms` }}>
                <CourseCard
                  course={course}
                  locked={locked}
                  lessons={total}
                  progress={locked ? 0 : courseProgress(courseLessons.get(course.id), progress)}
                  priority={i < 6}
                />
              </div>
            );
          })}
        </div>
      ) : (
        <EmptyState icon={<Compass className="size-6" />} title="Nenhum curso por aqui" />
      )}
    </>
  );
}
