import 'server-only';
import { sql } from '@/lib/db';

/**
 * Integração com o YouTube (só servidor).
 * - Conta conectada (OAuth do Google): o app cria a live no canal sozinho.
 * - Sem conta conectada: usa a chave HLS copiada do YouTube Studio.
 */

// Endereços do Google (podem ser trocados só para testes locais)
const TOKEN_URL = process.env.GOOGLE_TOKEN_URL || 'https://oauth2.googleapis.com/token';
const API = process.env.YOUTUBE_API_BASE || 'https://www.googleapis.com/youtube/v3';
export const YT_SCOPE = 'https://www.googleapis.com/auth/youtube';

export interface YoutubeAccount {
  refresh_token?: string;
  access_token?: string;
  expires_at?: number;
  channel_id?: string;
  channel_title?: string;
  /** Chave HLS do YouTube Studio (modo sem conta conectada) */
  stream_key?: string;
  /** outros canais conectados (ex.: canal 2 da mesma conta Google); o principal fica nos campos acima */
  channels?: YoutubeChannel[];
  /** quando o canal principal foi conectado (lives gravadas antes disso não entram) */
  connected_at?: number;
}

/** Um canal conectado (cada canal do YouTube tem a sua autorização) */
export interface YoutubeChannel {
  channel_id: string;
  channel_title: string;
  refresh_token: string;
  access_token?: string;
  expires_at?: number;
  /** principal: onde o Estúdio cria as lives */
  main?: boolean;
  /** quando foi conectado: lives gravadas antes disso não entram na plataforma */
  connected_at?: number;
}

// Tira espaços e aspas colados por engano junto com as chaves na Vercel
const envClean = (v?: string) =>
  (v ?? '')
    .trim()
    .replace(/^["']|["']$/g, '')
    .trim();
export const googleClientId = () => envClean(process.env.GOOGLE_CLIENT_ID);
const googleClientSecret = () => envClean(process.env.GOOGLE_CLIENT_SECRET);
export const oauthConfigured = () => Boolean(googleClientId() && googleClientSecret());

export async function getAccount(): Promise<YoutubeAccount> {
  const row = await sql.one<{ data: YoutubeAccount }>(`select data from integrations where id = 'youtube'`);
  return row?.data ?? {};
}

export async function saveAccount(patch: Partial<YoutubeAccount>) {
  const cur = await getAccount();
  const next = { ...cur, ...patch };
  for (const k of Object.keys(next) as (keyof YoutubeAccount)[]) if (next[k] === undefined || next[k] === '') delete next[k];
  await sql.exec(`insert into integrations (id, data) values ('youtube', $1) on conflict (id) do update set data = excluded.data, updated_at = now()`, [
    JSON.stringify(next),
  ]);
  return next;
}

/** Aceita a chave sozinha ou a URL HLS completa copiada do YouTube Studio. */
// Endereço HLS do YouTube (pode ser trocado só para testes locais)
const HLS_BASE = process.env.YOUTUBE_HLS_BASE || 'https://a.upload.youtube.com/http_upload_hls';

export function ingestFromKey(keyOrUrl: string) {
  const v = keyOrUrl.trim();
  if (/^https:\/\/[ab]\.upload\.youtube\.com\/http_upload_hls\?/.test(v)) {
    const u = new URL(v);
    const cid = u.searchParams.get('cid');
    return cid ? `${HLS_BASE}?cid=${encodeURIComponent(cid)}&copy=0&file=` : '';
  }
  if (/^[\w-]{8,80}$/.test(v)) return `${HLS_BASE}?cid=${encodeURIComponent(v)}&copy=0&file=`;
  return '';
}

export async function exchangeCode(code: string, redirectUri: string) {
  const res = await fetch(TOKEN_URL, {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: new URLSearchParams({
      code,
      client_id: googleClientId(),
      client_secret: googleClientSecret(),
      redirect_uri: redirectUri,
      grant_type: 'authorization_code',
    }),
  });
  const j = (await res.json().catch(() => ({}))) as {
    access_token?: string;
    refresh_token?: string;
    expires_in?: number;
    error?: string;
    error_description?: string;
  };
  if (!res.ok || !j.access_token) throw new Error(`token:${j.error ?? res.status}:${j.error_description ?? ''}`);
  return j;
}

async function refresh(refresh_token: string) {
  const res = await fetch(TOKEN_URL, {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: new URLSearchParams({ client_id: googleClientId(), client_secret: googleClientSecret(), refresh_token, grant_type: 'refresh_token' }),
  });
  const j = (await res.json().catch(() => ({}))) as { access_token?: string; expires_in?: number };
  if (!res.ok || !j.access_token) throw new Error('A conexão com o YouTube expirou. Conecte a conta de novo.');
  return { access_token: j.access_token, expires_at: Date.now() + (j.expires_in ?? 3600) * 1000 };
}

async function accessToken(): Promise<string> {
  const acc = await getAccount();
  if (!acc.refresh_token) throw new Error('Conecte a conta do YouTube primeiro.');
  if (acc.access_token && acc.expires_at && acc.expires_at > Date.now() + 60_000) return acc.access_token;
  const t = await refresh(acc.refresh_token);
  await saveAccount(t);
  return t.access_token;
}

/** Todos os canais conectados (o principal primeiro). */
export async function listChannels(): Promise<YoutubeChannel[]> {
  const acc = await getAccount();
  const out: YoutubeChannel[] = [];
  if (acc.refresh_token)
    out.push({
      channel_id: acc.channel_id ?? '',
      channel_title: acc.channel_title || 'Seu canal',
      refresh_token: acc.refresh_token,
      access_token: acc.access_token,
      expires_at: acc.expires_at,
      connected_at: acc.connected_at,
      main: true,
    });
  for (const c of acc.channels ?? []) if (c.refresh_token && !out.some((o) => o.channel_id === c.channel_id)) out.push({ ...c, main: false });
  return out;
}

/** Token de acesso de um canal (renova quando vence e guarda no lugar certo). */
export async function tokenFor(ch: YoutubeChannel): Promise<string> {
  if (ch.main) return accessToken();
  if (ch.access_token && ch.expires_at && ch.expires_at > Date.now() + 60_000) return ch.access_token;
  const t = await refresh(ch.refresh_token);
  const acc = await getAccount();
  await saveAccount({ channels: (acc.channels ?? []).map((c) => (c.channel_id === ch.channel_id ? { ...c, ...t } : c)) });
  return t.access_token;
}

/**
 * Guarda a autorização de um canal. O primeiro conectado vira o principal (o Estúdio cria as lives nele);
 * os outros (ex.: canal 2 da mesma conta) entram na lista e as lives deles também aparecem na plataforma.
 */
export async function addChannel(tok: { refresh_token?: string; access_token: string; expires_in?: number }, ch: { channel_id: string; channel_title: string }) {
  const acc = await getAccount();
  const t = { access_token: tok.access_token, expires_at: Date.now() + (tok.expires_in ?? 3600) * 1000 };
  if (!acc.refresh_token || acc.channel_id === ch.channel_id) {
    // canal novo: conta a partir de agora; o mesmo canal de novo mantém a data da primeira conexão
    const since = acc.refresh_token && acc.connected_at ? acc.connected_at : Date.now();
    await saveAccount({ ...(tok.refresh_token ? { refresh_token: tok.refresh_token } : {}), ...t, ...ch, connected_at: since });
    return 'main' as const;
  }
  const others = (acc.channels ?? []).filter((c) => c.channel_id !== ch.channel_id);
  const old = (acc.channels ?? []).find((c) => c.channel_id === ch.channel_id);
  const refresh_token = tok.refresh_token || old?.refresh_token;
  if (!refresh_token) throw new Error('token:sem-refresh:Conecte de novo e aceite todas as permissões.');
  await saveAccount({ channels: [...others, { ...ch, refresh_token, ...t, connected_at: old?.connected_at ?? Date.now() }] });
  return 'extra' as const;
}

/** Tira um canal conectado (o principal: o próximo da lista vira principal). */
export async function removeChannel(channelId: string) {
  const acc = await getAccount();
  const others = (acc.channels ?? []).filter((c) => c.channel_id !== channelId);
  if (acc.channel_id === channelId || (!channelId && acc.refresh_token)) {
    const [next, ...rest] = others;
    await saveAccount({
      refresh_token: next?.refresh_token ?? '',
      access_token: next?.access_token ?? '',
      expires_at: next?.expires_at,
      connected_at: next?.connected_at,
      channel_id: next?.channel_id ?? '',
      channel_title: next?.channel_title ?? '',
      channels: rest,
    });
  } else await saveAccount({ channels: others });
}

/** Canal conectado antes desta regra (sem data): passa a contar a partir de agora. */
export async function markConnected(ch: YoutubeChannel) {
  const at = Date.now();
  const acc = await getAccount();
  if (ch.main) await saveAccount({ connected_at: at });
  else await saveAccount({ channels: (acc.channels ?? []).map((c) => (c.channel_id === ch.channel_id ? { ...c, connected_at: at } : c)) });
  return at;
}

/** Chamada à API com o token de um canal específico. */
export const ytAs = <T>(token: string, path: string) => yt<T>(path, { token });

async function yt<T>(path: string, init: RequestInit & { token?: string } = {}): Promise<T> {
  const token = init.token ?? (await accessToken());
  const res = await fetch(`${API}${path}`, {
    ...init,
    headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json', ...(init.headers ?? {}) },
  });
  const j = (await res.json().catch(() => ({}))) as T & { error?: { message?: string; errors?: { reason?: string }[] } };
  if (!res.ok) {
    const reason = j.error?.errors?.[0]?.reason;
    if (reason === 'youtubeSignupRequired') throw new Error('youtubeSignupRequired');
    if (reason === 'liveStreamingNotEnabled')
      throw new Error('Ative a transmissão ao vivo no seu canal (YouTube Studio → Transmitir). A liberação pode levar até 24 h.');
    throw new Error(j.error?.message || 'O YouTube recusou o pedido.');
  }
  return j;
}

export async function channelOf(token: string) {
  const j = await yt<{ items?: { id: string; snippet: { title: string } }[] }>('/channels?part=snippet&mine=true', { token });
  const ch = j.items?.[0];
  return { channel_id: ch?.id ?? '', channel_title: ch?.snippet.title ?? 'Seu canal' };
}

/** Cria a live (não listada) no canal e devolve o ID do vídeo e o endereço HLS. */
export async function createBroadcast(title: string, description: string) {
  const stream = await yt<{ id: string; cdn: { ingestionInfo: { ingestionAddress: string; streamName: string } } }>(
    '/liveStreams?part=snippet,cdn,contentDetails',
    {
      method: 'POST',
      body: JSON.stringify({
        snippet: { title: title.slice(0, 100) },
        cdn: { ingestionType: 'hls', resolution: 'variable', frameRate: 'variable' },
        contentDetails: { isReusable: false },
      }),
    },
  );
  const broadcast = await yt<{ id: string }>('/liveBroadcasts?part=snippet,status,contentDetails', {
    method: 'POST',
    body: JSON.stringify({
      snippet: { title: title.slice(0, 100), description: description.slice(0, 4000), scheduledStartTime: new Date().toISOString() },
      status: { privacyStatus: 'unlisted', selfDeclaredMadeForKids: false },
      contentDetails: { enableAutoStart: true, enableAutoStop: true, enableDvr: true, latencyPreference: 'low', monitorStream: { enableMonitorStream: false } },
    }),
  });
  await yt(`/liveBroadcasts/bind?id=${broadcast.id}&part=id,contentDetails&streamId=${stream.id}`, { method: 'POST' });
  const info = stream.cdn.ingestionInfo;
  // Para HLS o endereço já vem com cid=...&file=
  const ingest = info.ingestionAddress.includes('cid=') ? info.ingestionAddress : ingestFromKey(info.streamName);
  return { videoId: broadcast.id, ingest };
}

/**
 * Live para um app externo (celular/tablet espelhando a tela, ou OBS): chave RTMPS exclusiva desta live.
 * enableAutoStop desligado: se a internet do celular cair por alguns segundos, a live NÃO termina sozinha;
 * o app reconecta com a mesma chave e só o professor encerra.
 */
export async function createExternalBroadcast(title: string, description: string) {
  const stream = await yt<{
    id: string;
    cdn: { ingestionInfo: { ingestionAddress: string; rtmpsIngestionAddress?: string; streamName: string } };
  }>('/liveStreams?part=snippet,cdn,contentDetails', {
    method: 'POST',
    body: JSON.stringify({
      snippet: { title: title.slice(0, 100) },
      cdn: { ingestionType: 'rtmp', resolution: 'variable', frameRate: 'variable' },
      contentDetails: { isReusable: false },
    }),
  });
  const broadcast = await yt<{ id: string }>('/liveBroadcasts?part=snippet,status,contentDetails', {
    method: 'POST',
    body: JSON.stringify({
      snippet: { title: title.slice(0, 100), description: description.slice(0, 4000), scheduledStartTime: new Date().toISOString() },
      status: { privacyStatus: 'unlisted', selfDeclaredMadeForKids: false },
      contentDetails: {
        enableAutoStart: true,
        enableAutoStop: false,
        enableDvr: true,
        latencyPreference: 'low',
        monitorStream: { enableMonitorStream: false },
      },
    }),
  });
  await yt(`/liveBroadcasts/bind?id=${broadcast.id}&part=id,contentDetails&streamId=${stream.id}`, { method: 'POST' });
  const info = stream.cdn.ingestionInfo;
  return {
    videoId: broadcast.id,
    streamId: stream.id,
    server: info.rtmpsIngestionAddress || 'rtmps://a.rtmps.youtube.com/live2',
    serverRtmp: info.ingestionAddress,
    key: info.streamName,
  };
}

/** O YouTube está recebendo o vídeo do app? (active = recebendo; health = qualidade da conexão) */
export async function streamHealth(streamId: string) {
  const j = await yt<{ items?: { status?: { streamStatus?: string; healthStatus?: { status?: string } } }[] }>(
    `/liveStreams?part=status&id=${encodeURIComponent(streamId)}`,
  );
  const st = j.items?.[0]?.status;
  return { stream: st?.streamStatus ?? 'unknown', health: st?.healthStatus?.status ?? 'noData' };
}

/** Apaga a chave no YouTube (depois do fim, ninguém mais consegue transmitir com ela). */
export async function deleteStream(streamId: string) {
  await yt(`/liveStreams?id=${encodeURIComponent(streamId)}`, { method: 'DELETE' }).catch(() => {});
}

export interface ExternalIngest {
  videoId: string;
  streamId: string;
  server: string;
  serverRtmp: string;
  key: string;
}
export async function setExternal(liveId: string, data: ExternalIngest) {
  await sql.exec(`insert into integrations (id, data) values ($1, $2) on conflict (id) do update set data = excluded.data, updated_at = now()`, [
    `ext:${liveId}`,
    JSON.stringify(data),
  ]);
}
export async function getExternal(liveId: string) {
  const row = await sql.one<{ data: ExternalIngest }>(`select data from integrations where id = $1`, [`ext:${liveId}`]);
  return row?.data ?? null;
}

export async function endBroadcast(videoId: string) {
  await yt(`/liveBroadcasts/transition?broadcastStatus=complete&id=${videoId}&part=status`, { method: 'POST' }).catch(() => {});
}

// ---------- endereço de envio de cada live (guardado só no servidor)
export async function setIngest(liveId: string, ingest: string) {
  await sql.exec(`insert into integrations (id, data) values ($1, $2) on conflict (id) do update set data = excluded.data, updated_at = now()`, [
    `ingest:${liveId}`,
    JSON.stringify({ ingest }),
  ]);
}
export async function getIngest(liveId: string) {
  const row = await sql.one<{ data: { ingest?: string } }>(`select data from integrations where id = $1`, [`ingest:${liveId}`]);
  return row?.data.ingest ?? '';
}

/** Traduz o erro do Google num código curto que a tela Ao vivo explica em português. */
export function youtubeReason(msg: string) {
  if (/invalid_client|unauthorized_client/.test(msg)) return 'cliente';
  if (/redirect_uri_mismatch/.test(msg)) return 'redirect';
  if (/invalid_grant/.test(msg)) return 'expirou';
  if (/has not been used|is disabled|accessNotConfigured|SERVICE_DISABLED/i.test(msg)) return 'api';
  if (/youtubeSignupRequired|channelNotFound/i.test(msg)) return 'canal';
  if (/insufficient|scope/i.test(msg)) return 'permissao';
  return msg.replace(/^token:/, '').slice(0, 160);
}
