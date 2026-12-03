import 'server-only';
import { revalidatePath, revalidateTag } from 'next/cache';
import { newId, sql } from '@/lib/db';
import { listChannels, markConnected, tokenFor, ytAs, type YoutubeChannel } from '@/lib/youtube';

/**
 * Lives do YouTube na plataforma, sozinhas: as que estão no ar e as gravadas desde que o canal foi conectado
 * (canal 1 ou canal 2 da conta) aparecem em Ao vivo do admin. Chegam escondidas dos alunos: o admin libera
 * escolhendo turmas ou mentoria (e põe os PDFs). Depois disso a plataforma só acompanha o status
 * (agendada → no ar → encerrada); título, público e PDFs ficam como o admin deixou.
 * Lives criadas pelo próprio Estúdio da plataforma não são mexidas aqui.
 */

/** No máximo uma busca a cada 3 minutos (a cota diária da API do YouTube é limitada). */
const EVERY_MS = 3 * 60_000;

interface Broadcast {
  id: string;
  snippet?: {
    title?: string;
    description?: string;
    scheduledStartTime?: string;
    actualStartTime?: string;
    actualEndTime?: string;
    thumbnails?: Record<string, { url?: string }>;
  };
  status?: { lifeCycleStatus?: string; privacyStatus?: string };
}

const statusOf = (b: Broadcast): 'scheduled' | 'live' | 'ended' => {
  const s = b.status?.lifeCycleStatus ?? '';
  if (s === 'live' || s === 'liveStarting') return 'live';
  if (s === 'complete' || s === 'revoked' || b.snippet?.actualEndTime) return 'ended';
  return 'scheduled';
};
const coverOf = (b: Broadcast) => {
  const t = b.snippet?.thumbnails ?? {};
  return t.maxres?.url || t.standard?.url || t.high?.url || t.medium?.url || '';
};

/**
 * Lives do canal que entram na plataforma: as que estão no ar e as já gravadas desde que o canal foi
 * conectado (as agendadas só entram quando começam; as antigas, de antes da conexão, ficam de fora).
 */
async function broadcastsOf(ch: YoutubeChannel) {
  const token = await tokenFor(ch);
  const since = ch.connected_at ?? (await markConnected(ch));
  const list = async (status: 'active' | 'completed') =>
    (
      await ytAs<{ items?: Broadcast[] }>(token, `/liveBroadcasts?part=snippet,status&broadcastStatus=${status}&broadcastType=all&maxResults=50`)
    ).items ?? [];
  const [active, completed] = await Promise.all([list('active'), list('completed')]);
  const recent = completed.filter((b) => {
    const t = Date.parse(b.snippet?.actualStartTime || b.snippet?.actualEndTime || '');
    return Number.isFinite(t) && t >= since;
  });
  return { token, items: [...active, ...recent] };
}

/** Lives já trazidas deste canal que sumiram de "no ar/agendadas": pergunta ao YouTube se terminaram. */
async function finished(token: string, ids: string[]) {
  const out = new Map<string, Broadcast | null>();
  for (let i = 0; i < ids.length; i += 50) {
    const part = ids.slice(i, i + 50);
    const j = await ytAs<{ items?: Broadcast[] }>(token, `/liveBroadcasts?part=snippet,status&id=${part.map(encodeURIComponent).join(',')}&maxResults=50`).catch(
      () => null,
    );
    if (!j) continue;
    for (const id of part) out.set(id, j.items?.find((b) => b.id === id) ?? null);
  }
  return out;
}

export interface SyncResult {
  channels: number;
  added: number;
  updated: number;
  errors: string[];
}

export async function syncYoutubeLives({ force = false, gapMs = EVERY_MS } = {}): Promise<SyncResult | null> {
  const now = Date.now();
  // neste servidor: nem consulta o banco se buscou há pouco
  const g = globalThis as { __ytSyncAt?: number };
  if (!force && g.__ytSyncAt && now - g.__ytSyncAt < Math.min(gapMs, 60_000)) return null;
  g.__ytSyncAt = now;
  // trava entre servidores: só um busca por vez, e no máximo a cada 3 minutos
  if (!force) {
    const got = await sql.one<{ key: string }>(
      `insert into _meta (key, value) values ('yt_sync', $1) on conflict (key) do update set value = excluded.value
        where _meta.value::bigint < $2 returning key`,
      [String(now), now - gapMs],
    );
    if (!got) return null;
  } else {
    await sql.exec(`insert into _meta (key, value) values ('yt_sync', $1) on conflict (key) do update set value = excluded.value`, [String(now)]);
  }
  const channels = await listChannels();
  const res: SyncResult = { channels: channels.length, added: 0, updated: 0, errors: [] };
  // agendadas não entram: as que vieram do YouTube e o admin ainda não liberou nem mexeu saem da lista
  // (voltam sozinhas quando a live começar)
  const dropped = await sql.query<{ id: string }>(
    `delete from live_sessions where yt_channel <> '' and status = 'scheduled' and not is_published
        and cardinality(audience) = 0 and jsonb_array_length(materials) = 0 returning id`,
  );
  res.updated += dropped.length;
  if (!channels.length) return res;

  for (const ch of channels) {
    try {
      const { token, items } = await broadcastsOf(ch);
      const known = new Map(
        (
          await sql.query<{ id: string; youtube_id: string; status: string; starts_at: string; yt_channel: string }>(
            `select id, youtube_id, status, starts_at::text as starts_at, yt_channel from live_sessions where youtube_id = any($1)`,
            [items.map((b) => b.id)],
          )
        ).map((r) => [r.youtube_id, r]),
      );
      for (const b of items) {
        const st = statusOf(b);
        const starts = b.snippet?.actualStartTime || b.snippet?.scheduledStartTime || new Date().toISOString();
        const row = known.get(b.id);
        if (!row) {
          await sql.exec(
            `insert into live_sessions (id, title, description, youtube_id, cover_url, starts_at, status, show_replay, chat_enabled, is_published, audience, yt_channel)
             values ($1, $2, $3, $4, $5, $6, $7, true, true, false, '{}', $8)`,
            [
              newId(),
              (b.snippet?.title || 'Live do YouTube').slice(0, 160),
              (b.snippet?.description ?? '').slice(0, 2000),
              b.id,
              coverOf(b),
              starts,
              st,
              ch.channel_id || 'canal',
            ],
          );
          res.added++;
          continue;
        }
        // criada pelo Estúdio da plataforma: o Estúdio cuida dela
        if (!row.yt_channel || row.status === 'ended') continue;
        if (row.status !== st || (st === 'scheduled' && new Date(row.starts_at).getTime() !== new Date(starts).getTime())) {
          await sql.exec(`update live_sessions set status = $2, starts_at = $3, updated_at = now() where id = $1`, [row.id, st, starts]);
          res.updated++;
        }
      }
      // as que estavam agendadas/no ar e não vieram mais: terminaram (ou foram apagadas no YouTube)
      const seen = new Set(items.map((b) => b.id));
      const gone = await sql.query<{ id: string; youtube_id: string }>(
        `select id, youtube_id from live_sessions where yt_channel = $1 and status <> 'ended' and youtube_id <> ''`,
        [ch.channel_id || 'canal'],
      );
      const check = gone.filter((g) => !seen.has(g.youtube_id));
      if (check.length) {
        const info = await finished(
          token,
          check.map((g) => g.youtube_id),
        );
        for (const g of check) {
          if (!info.has(g.youtube_id)) continue; // YouTube não respondeu: tenta na próxima
          const b = info.get(g.youtube_id);
          if (b && statusOf(b) !== 'ended') continue;
          await sql.exec(`update live_sessions set status = 'ended', updated_at = now() where id = $1`, [g.id]);
          res.updated++;
        }
      }
    } catch (e) {
      res.errors.push(`${ch.channel_title}: ${e instanceof Error ? e.message : String(e)}`);
      console.error('[youtube sync]', ch.channel_title, e);
    }
  }
  if (res.added || res.updated) {
    try {
      revalidateTag('lives', { expire: 0 });
      revalidatePath('/admin/ao-vivo');
      revalidatePath('/ao-vivo');
    } catch {
      /* fora de uma requisição (ex.: teste): o cache das lives vence sozinho em 1 minuto */
    }
  }
  return res;
}
