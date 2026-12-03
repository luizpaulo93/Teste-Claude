'use client';

import { Maximize2, MonitorPlay } from 'lucide-react';
import { useEffect, useRef, useState } from 'react';
import { Logo } from '@/components/logo';
import { gathered } from '@/lib/live/screen-cast';

const ICE: RTCIceServer[] = [{ urls: ['stun:stun.l.google.com:19302', 'stun:stun1.l.google.com:19302'] }];
type State = 'connecting' | 'on' | 'ended' | 'invalid';

/**
 * Recebe a imagem do Estúdio direto pela rede: manda a oferta pelo servidor, espera a resposta e mostra o vídeo.
 * Caiu a ligação: tenta de novo sozinho enquanto a transmissão estiver no ar.
 */
export function ScreenViewer({ code }: { code: string }) {
  const video = useRef<HTMLVideoElement>(null);
  const [state, setState] = useState<State>(code ? 'connecting' : 'invalid');

  useEffect(() => {
    if (!code) return;
    let alive = true;
    let pc: RTCPeerConnection | null = null;
    let retry = 0;
    const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));

    async function connect() {
      if (!alive) return;
      pc?.close();
      setState('connecting');
      const peer = crypto.randomUUID();
      const p = new RTCPeerConnection({ iceServers: ICE });
      pc = p;
      p.addTransceiver('video', { direction: 'recvonly' });
      p.addEventListener('track', (e) => {
        const v = video.current;
        if (v) {
          v.srcObject = e.streams[0] ?? new MediaStream([e.track]);
          void v.play().catch(() => {});
        }
      });
      p.addEventListener('connectionstatechange', () => {
        if (p !== pc) return;
        if (p.connectionState === 'connected') setState('on');
        if (p.connectionState === 'failed' || p.connectionState === 'disconnected') {
          window.clearTimeout(retry);
          retry = window.setTimeout(() => void connect(), 2500);
        }
      });
      await p.setLocalDescription(await p.createOffer());
      await gathered(p);
      const sent = await fetch(`/api/tela/${code}`, {
        method: 'POST',
        headers: { 'content-type': 'application/json' },
        body: JSON.stringify({ peer, sdp: p.localDescription?.sdp }),
      }).catch(() => null);
      if (sent?.status === 410 || sent?.status === 404) return setState('ended');
      // espera a resposta do Estúdio (até 20 s)
      for (let i = 0; i < 25 && alive && p === pc; i++) {
        await sleep(800);
        const r = (await fetch(`/api/tela/${code}?peer=${peer}`, { cache: 'no-store' })
          .then((x) => x.json())
          .catch(() => null)) as { on?: boolean; answer?: string | null } | null;
        if (r && !r.on) return setState('ended');
        if (r?.answer) {
          await p.setRemoteDescription({ type: 'answer', sdp: r.answer }).catch(() => {});
          return;
        }
      }
      if (alive && p === pc) retry = window.setTimeout(() => void connect(), 2000);
    }
    void connect();
    // a transmissão terminou no Estúdio: avisa aqui
    const watch = window.setInterval(async () => {
      const r = (await fetch(`/api/tela/${code}`, { cache: 'no-store' })
        .then((x) => x.json())
        .catch(() => null)) as { on?: boolean } | null;
      if (r && !r.on) {
        setState('ended');
        pc?.close();
      }
    }, 5000);
    return () => {
      alive = false;
      window.clearTimeout(retry);
      window.clearInterval(watch);
      pc?.close();
    };
  }, [code]);

  const full = () => void document.documentElement.requestFullscreen?.().catch(() => {});

  return (
    <div className="fixed inset-0 flex items-center justify-center bg-black text-white">
      <video ref={video} autoPlay playsInline muted className={state === 'on' ? 'size-full object-contain' : 'hidden'} />
      {state !== 'on' && (
        <div className="flex max-w-sm flex-col items-center gap-4 px-6 text-center">
          <Logo className="size-12 text-white" />
          <p className="text-lg font-semibold">
            {state === 'connecting' ? 'Conectando à tela do Estúdio…' : state === 'ended' ? 'A transmissão da tela terminou.' : 'Código inválido.'}
          </p>
          <p className="text-sm text-white/60">
            {state === 'connecting'
              ? 'Use a mesma rede Wi-Fi do aparelho do professor para a imagem chegar com a melhor qualidade.'
              : 'Peça ao professor o novo QR Code ou código.'}
          </p>
          {state === 'connecting' && <MonitorPlay className="size-6 animate-pulse text-white/50" />}
        </div>
      )}
      {state === 'on' && (
        <button
          type="button"
          onClick={full}
          aria-label="Tela cheia"
          className="absolute right-3 bottom-3 grid size-10 place-items-center rounded-full bg-white/10 text-white/80 backdrop-blur hover:bg-white/20"
        >
          <Maximize2 className="size-4" />
        </button>
      )}
    </div>
  );
}
