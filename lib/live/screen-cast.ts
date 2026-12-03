/**
 * Tela do Estúdio para aparelhos da mesma rede (TV, projetor, computador da sala).
 * Quem assiste manda a oferta pelo servidor; o Estúdio responde com a imagem do quadro (o mesmo que vai
 * para a live) e a imagem segue direto entre os aparelhos — na mesma rede Wi-Fi, sem passar pela internet.
 * Só imagem (sem som: a sala já ouve o professor).
 */

const ICE: RTCIceServer[] = [{ urls: ['stun:stun.l.google.com:19302', 'stun:stun1.l.google.com:19302'] }];
/** na rede local cabe a qualidade cheia da live */
const MAX_BITRATE = 8_000_000;

export function gathered(pc: RTCPeerConnection, ms = 2000) {
  if (pc.iceGatheringState === 'complete') return Promise.resolve();
  return new Promise<void>((r) => {
    const t = window.setTimeout(r, ms);
    pc.addEventListener('icegatheringstatechange', () => {
      if (pc.iceGatheringState === 'complete') {
        window.clearTimeout(t);
        r();
      }
    });
  });
}

type Poll = (code: string) => Promise<{ offers: { peer: string; sdp: string }[]; on: boolean }>;
type Answer = (code: string, peer: string, sdp: string) => Promise<unknown>;

export class CastHost {
  private peers = new Map<string, RTCPeerConnection>();
  private timer = 0;
  private stopped = false;
  onCount: (n: number) => void = () => {};

  constructor(
    private code: string,
    private stream: MediaStream,
    private poll: Poll,
    private answer: Answer,
  ) {}

  start() {
    const tick = async () => {
      if (this.stopped) return;
      try {
        const r = await this.poll(this.code);
        if (!r.on) return this.stop();
        for (const o of r.offers) void this.accept(o.peer, o.sdp);
      } catch {
        /* rede oscilou: tenta de novo */
      }
      if (!this.stopped) this.timer = window.setTimeout(tick, 1200);
    };
    void tick();
  }

  private count() {
    this.onCount([...this.peers.values()].filter((p) => p.connectionState === 'connected').length);
  }

  private async accept(peer: string, sdp: string) {
    this.peers.get(peer)?.close();
    const pc = new RTCPeerConnection({ iceServers: ICE });
    this.peers.set(peer, pc);
    pc.addEventListener('connectionstatechange', () => {
      if (pc.connectionState === 'failed' || pc.connectionState === 'closed') {
        if (this.peers.get(peer) === pc) this.peers.delete(peer);
        pc.close();
      }
      this.count();
    });
    for (const t of this.stream.getVideoTracks()) {
      const sender = pc.addTrack(t, this.stream);
      // qualidade da live: resolução cheia, até 30 quadros, banda da rede local
      const p = sender.getParameters();
      p.degradationPreference = 'maintain-resolution';
      p.encodings = [{ ...(p.encodings?.[0] ?? {}), maxBitrate: MAX_BITRATE, maxFramerate: 30 }];
      await sender.setParameters(p).catch(() => {});
    }
    await pc.setRemoteDescription({ type: 'offer', sdp });
    await pc.setLocalDescription(await pc.createAnswer());
    await gathered(pc);
    if (pc.localDescription) await this.answer(this.code, peer, pc.localDescription.sdp).catch(() => {});
  }

  /** troca a imagem enviada (ex.: o quadro foi recriado) sem derrubar quem assiste */
  replace(stream: MediaStream) {
    this.stream = stream;
    const t = stream.getVideoTracks()[0];
    for (const pc of this.peers.values()) for (const s of pc.getSenders()) if (s.track?.kind === 'video' && t) void s.replaceTrack(t);
  }

  stop() {
    this.stopped = true;
    window.clearTimeout(this.timer);
    for (const pc of this.peers.values()) pc.close();
    this.peers.clear();
    this.count();
  }
}
