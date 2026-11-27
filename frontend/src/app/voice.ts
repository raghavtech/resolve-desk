/**
 * Microphone and speaker for Call IT. Listens with echo cancellation, detects when the caller starts and stops
 * talking, and hands each utterance over as 16 kHz mono WAV. Plays the assistant's replies, and stops them when the
 * caller talks over it. Audio stays in memory; nothing is recorded to disk.
 */
export type MicState = 'off' | 'listening' | 'hearing' | 'muted';

export class CallAudio {
  private ctx: AudioContext | null = null;
  private stream: MediaStream | null = null;
  private proc: ScriptProcessorNode | null = null;
  private playing: AudioBufferSourceNode | null = null;
  private queue: Promise<ArrayBuffer>[] = [];
  private draining = false;
  private preroll: Float32Array[] = [];
  private speech: Float32Array[] = [];
  private loudFrames = 0;
  private quietFrames = 0;
  private floor = 0.004;
  muted = false;
  /** False while the app can't take speech, for example while the assistant is working. */
  accepting = true;

  constructor(
    private readonly onUtterance: (wav: Blob) => void,
    private readonly onState: (s: MicState, assistantSpeaking: boolean) => void,
  ) {}

  /** Must run inside a click, so the browser lets the page play sound. */
  async start() {
    // Created before any await, while the click still counts, so replies can play even before the mic is ready.
    this.ctx = new AudioContext();
    this.state();
    this.stream = await navigator.mediaDevices.getUserMedia({
      audio: { echoCancellation: true, noiseSuppression: true, autoGainControl: true, channelCount: 1 },
    });
    const source = this.ctx.createMediaStreamSource(this.stream);
    // ScriptProcessor is old but needs no separate module file, which the app's script policy would have to allow.
    this.proc = this.ctx.createScriptProcessor(2048, 1, 1);
    this.proc.onaudioprocess = (e) => this.frame(new Float32Array(e.inputBuffer.getChannelData(0)));
    source.connect(this.proc);
    this.proc.connect(this.ctx.destination);
    this.state();
  }

  stop() {
    this.stopSpeaking();
    this.proc?.disconnect();
    this.stream?.getTracks().forEach((t) => t.stop());
    void this.ctx?.close();
    this.ctx = null;
    this.stream = null;
    this.onState('off', false);
  }

  setMuted(m: boolean) {
    this.muted = m;
    this.speech = [];
    this.state();
  }

  /**
   * Queues audio to play after anything before it. Pass the request already started, so the next sentence is made
   * while this one plays.
   */
  say(audio: Promise<ArrayBuffer>) {
    audio.catch(() => undefined);
    this.queue.push(audio);
    void this.drain();
  }

  /** Stops the current reply and drops the queued ones; their words stay on screen as captions. */
  stopSpeaking() {
    this.queue = [];
    try {
      this.playing?.stop();
    } catch {
      // already stopped
    }
    this.playing = null;
    this.state();
  }

  private async drain() {
    if (this.draining || !this.ctx) return;
    this.draining = true;
    try {
      while (this.queue.length && this.ctx) {
        const next = this.queue.shift()!;
        let data: ArrayBuffer;
        try {
          data = await next;
        } catch {
          continue; // a sentence that failed to synthesise is skipped; the caption is on screen
        }
        if (!this.ctx) break;
        const buffer = await this.ctx.decodeAudioData(data);
        if (!this.ctx) break;
        await new Promise<void>((done) => {
          const src = this.ctx!.createBufferSource();
          src.buffer = buffer;
          src.connect(this.ctx!.destination);
          src.onended = () => {
            if (this.playing === src) this.playing = null;
            this.state();
            done();
          };
          this.playing = src;
          this.state();
          src.start();
        });
      }
    } finally {
      this.draining = false;
    }
  }

  private frame(data: Float32Array) {
    const rate = this.ctx?.sampleRate ?? 48000;
    const frameSec = data.length / rate;
    let sum = 0;
    for (const v of data) sum += v * v;
    const rms = Math.sqrt(sum / data.length);
    // Talking over the assistant needs to be clearly louder than its echo.
    const threshold = Math.max(0.012, this.floor * 3) * (this.playing ? 3 : 1);
    const listening = !this.muted && this.accepting;

    if (!this.speech.length) {
      this.floor = Math.max(0.002, this.floor * 0.97 + rms * 0.03);
      this.preroll.push(data);
      if (this.preroll.length * frameSec > 0.4) this.preroll.shift();
      this.loudFrames = listening && rms > threshold ? this.loudFrames + 1 : 0;
      if (this.loudFrames >= 2) {
        this.stopSpeaking();
        this.speech = [...this.preroll];
        this.preroll = [];
        this.quietFrames = 0;
        this.state();
      }
      return;
    }
    this.speech.push(data);
    this.quietFrames = rms < threshold ? this.quietFrames + 1 : 0;
    const seconds = this.speech.length * frameSec;
    if (this.quietFrames * frameSec > 0.8 || seconds > 30) {
      const frames = this.speech;
      this.speech = [];
      this.state();
      if (seconds - this.quietFrames * frameSec > 0.35) {
        this.onUtterance(wav(frames, rate));
      }
    }
  }

  private state() {
    const s: MicState = !this.ctx ? 'off' : this.muted ? 'muted' : this.speech.length ? 'hearing' : 'listening';
    this.onState(s, !!this.playing);
  }
}

/** Joins the frames, resamples to 16 kHz mono and wraps them as 16-bit PCM WAV, which is what speech-to-text wants. */
function wav(frames: Float32Array[], rate: number): Blob {
  const total = frames.reduce((n, f) => n + f.length, 0);
  const all = new Float32Array(total);
  let o = 0;
  for (const f of frames) {
    all.set(f, o);
    o += f.length;
  }
  const ratio = rate / 16000;
  const n = Math.floor(total / ratio);
  const pcm = new Int16Array(n);
  for (let i = 0; i < n; i++) {
    // Average the source samples in each step: a cheap low-pass before dropping the rate.
    const a = Math.floor(i * ratio), b = Math.min(total, Math.floor((i + 1) * ratio));
    let s = 0;
    for (let j = a; j < b; j++) s += all[j];
    const v = Math.max(-1, Math.min(1, s / Math.max(1, b - a)));
    pcm[i] = v < 0 ? v * 0x8000 : v * 0x7fff;
  }
  const buf = new ArrayBuffer(44 + pcm.length * 2);
  const d = new DataView(buf);
  const text = (at: number, t: string) => [...t].forEach((c, i) => d.setUint8(at + i, c.charCodeAt(0)));
  text(0, 'RIFF');
  d.setUint32(4, 36 + pcm.length * 2, true);
  text(8, 'WAVE');
  text(12, 'fmt ');
  d.setUint32(16, 16, true);
  d.setUint16(20, 1, true);
  d.setUint16(22, 1, true);
  d.setUint32(24, 16000, true);
  d.setUint32(28, 32000, true);
  d.setUint16(32, 2, true);
  d.setUint16(34, 16, true);
  text(36, 'data');
  d.setUint32(40, pcm.length * 2, true);
  new Int16Array(buf, 44).set(pcm);
  return new Blob([buf], { type: 'audio/wav' });
}
