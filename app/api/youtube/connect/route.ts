import { NextResponse, type NextRequest } from 'next/server';
import { getViewer } from '@/lib/session';
import { googleClientId, oauthConfigured, YT_SCOPE } from '@/lib/youtube';

/** Abre a tela do Google para autorizar o app a criar lives no canal. */
export async function GET(req: NextRequest) {
  const viewer = await getViewer();
  if (!viewer?.isAdmin) return NextResponse.redirect(new URL('/', req.url));
  if (!oauthConfigured()) return NextResponse.redirect(new URL('/admin/ao-vivo?yt=sem-config', req.url));
  const state = crypto.randomUUID();
  const redirect = new URL('/api/youtube/callback', req.url).toString();
  const url = new URL('https://accounts.google.com/o/oauth2/v2/auth');
  url.search = new URLSearchParams({
    client_id: googleClientId(),
    redirect_uri: redirect,
    response_type: 'code',
    scope: YT_SCOPE,
    access_type: 'offline',
    // escolher a conta e o canal (canal 1 ou canal 2 da mesma conta Google)
    prompt: 'consent select_account',
    include_granted_scopes: 'true',
    state,
  }).toString();
  const res = NextResponse.redirect(url);
  res.cookies.set('yt_state', state, { httpOnly: true, secure: true, sameSite: 'lax', maxAge: 600, path: '/' });
  return res;
}
