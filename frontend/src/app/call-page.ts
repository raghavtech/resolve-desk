import { Component, ElementRef, OnDestroy, computed, inject, signal, viewChild } from '@angular/core';
import { RouterLink } from '@angular/router';
import { Api, AuthStore, Call, MailStore, errorMessage } from './api';
import { CallAudio, MicState } from './voice';

/**
 * Call IT, step 1: the call conversation as text. The caller types what they would say; the voice service will later
 * turn speech into the same messages. "Simulate a phone line" makes the caller give an employee ID and keypad PIN,
 * as a real phone line will.
 */
@Component({
  selector: 'app-call-page',
  imports: [RouterLink],
  styles: [`
    .call { display: flex; flex-direction: column; height: calc(100vh - 190px); min-height: 460px;
      background: var(--surface); border: 1px solid var(--line); border-radius: var(--radius); box-shadow: var(--shadow); overflow: hidden; }
    .callbar, .input, .pinrow { flex: none; }
    .callbar { display: flex; align-items: center; gap: 12px; padding: 12px 16px; border-bottom: 1px solid var(--line); flex-wrap: wrap; }
    .live { display: inline-flex; align-items: center; gap: 6px; font-weight: 600; font-size: 14px; }
    .live .dot { width: 9px; height: 9px; border-radius: 50%; background: var(--ok); }
    .live.ended .dot { background: var(--muted); }
    .turns { flex: 1; min-height: 0; overflow-y: auto; padding: 18px 16px; display: flex; flex-direction: column; gap: 10px; }
    .turn { max-width: 78%; padding: 9px 13px; border-radius: 12px; font-size: 15px; line-height: 1.5; white-space: pre-wrap; }
    .turn.AI { align-self: flex-start; background: var(--ai-bg); border: 1px solid var(--ai-line); border-bottom-left-radius: 4px; }
    .turn.CALLER { align-self: flex-end; background: var(--accent-soft); border-bottom-right-radius: 4px; }
    .turn.SYSTEM { align-self: center; color: var(--muted); font-size: 13px; font-style: italic; }
    .who { display: block; font-size: 11px; font-weight: 650; color: var(--ai-ink); margin-bottom: 2px; }
    .typing { align-self: flex-start; color: var(--muted); font-size: 13px; }
    .input { display: flex; gap: 8px; padding: 12px 16px; border-top: 1px solid var(--line); align-items: center; }
    .input input { flex: 1; }
    .keypad { display: grid; grid-template-columns: repeat(3, 56px); gap: 8px; }
    .keypad button { height: 44px; font-size: 18px; font-weight: 600; }
    .pinrow { display: flex; gap: 16px; align-items: center; padding: 12px 16px; border-top: 1px solid var(--line); flex-wrap: wrap; }
    .dots { font-size: 22px; letter-spacing: 6px; min-width: 120px; }
    .start { max-width: 620px; }
    .start label { display: flex; gap: 10px; align-items: flex-start; margin: 14px 0; }
    .mic { display: inline-flex; align-items: center; gap: 6px; font-size: 13px; padding: 2px 10px; border-radius: 99px;
      background: var(--surface-2); color: var(--muted); }
    .mic.hearing { background: var(--accent-soft); color: var(--accent); font-weight: 600; }
    .mic.ai { background: var(--ai-bg); color: var(--ai-ink); font-weight: 600; }
    .mic .pulse { width: 8px; height: 8px; border-radius: 50%; background: currentColor; }
    .mic.hearing .pulse, .mic.ai .pulse { animation: pulse 1s infinite; }
  `],
  template: `
    <div class="page">
      <div class="page-head">
        <div>
          <h1>Call IT</h1>
          <p class="muted lead">Talk to the AI assistant on the service desk line. It can fix common problems during the call,
            file a ticket, or pass you to a person. Speech is handled on this computer; only the transcript is kept.</p>
        </div>
      </div>
      @if (error(); as e) {
        <div class="notice bad" role="alert">{{ e }}</div>
      }

      @if (call(); as c) {
        <div class="call">
          <div class="callbar">
            <span class="live" [class.ended]="ended()"><span class="dot" aria-hidden="true"></span>{{ ended() ? 'Call ended' : 'On a call' }}</span>
            <span class="muted small">{{ c.channel === 'PHONE' ? 'Simulated phone line' : 'Call IT from the portal' }}
              · {{ c.verifiedName ? 'Verified as ' + c.verifiedName + ' (' + c.verifiedBy + ')' : 'Not verified yet' }}</span>
            @for (n of c.tickets; track n) { <a class="small" [routerLink]="['/tickets', n]">{{ n }}</a> }
            <span class="grow"></span>
            @if (mic() !== 'off' && !ended()) {
              <span class="mic" [class.hearing]="mic() === 'hearing'" [class.ai]="aiSpeaking() && mic() !== 'hearing'" aria-live="polite">
                <span class="pulse" aria-hidden="true"></span>{{ micLabel() }}
              </span>
              <button type="button" class="btn" (click)="toggleMute()">{{ mic() === 'muted' ? 'Unmute' : 'Mute' }}</button>
            }
            @if (!ended()) {
              <button type="button" class="btn danger" (click)="hangUp()">Hang up</button>
            } @else {
              <button type="button" class="btn primary" (click)="reset()">New call</button>
            }
          </div>
          <div class="turns" #turnsBox aria-live="polite">
            @for (t of c.turns; track $index) {
              <div [class]="'turn ' + t.speaker">
                @if (t.speaker === 'AI') { <span class="who">AI assistant</span> }{{ t.text }}
              </div>
            }
            @if (sending()) { <div class="typing" style="align-self: flex-end">Transcribing…</div> }
            @if (c.busy) { <div class="typing">The assistant is {{ c.stage === 'WORKING' ? 'working on your ticket' : 'thinking' }}…</div> }
            @if (note(); as n) { <div class="typing">{{ n }}</div> }
            @if (ended()) {
              <div class="turn SYSTEM">{{ outcomeText(c) }}</div>
            }
          </div>
          @if (!ended()) {
            @if (c.stage === 'PIN') {
              <div class="pinrow">
                <div class="keypad" role="group" aria-label="Keypad">
                  @for (k of keys; track k) {
                    <button type="button" class="btn" [disabled]="c.busy" (click)="press(k)">{{ k }}</button>
                  }
                </div>
                <div>
                  <div class="dots" aria-label="Digits typed">{{ dots() || '–' }}</div>
                  <div class="row" style="margin-top: 8px">
                    <button type="button" class="btn primary" [disabled]="pin().length < 4 || c.busy" (click)="sendPin()">Enter</button>
                    <button type="button" class="btn" [disabled]="!pin().length" (click)="pin.set('')">Clear</button>
                  </div>
                  <p class="muted small" style="margin: 8px 0 0">The keypad is how a phone sends your PIN. It never appears in the transcript.</p>
                </div>
              </div>
            } @else {
              <form class="input" (submit)="send($event)">
                <input #box type="text" maxlength="2000" [value]="text()" (input)="text.set(box.value)" [disabled]="c.busy"
                       [placeholder]="mic() === 'off' ? 'Type what you would say to the assistant' : 'Speak, or type here'" aria-label="What you say" />
                <button type="submit" class="btn primary" [disabled]="!text().trim() || c.busy">Send</button>
              </form>
            }
          }
        </div>
      } @else {
        <section class="card start">
          <h2>Start a call</h2>
          <p class="muted small">You're signed in, so the assistant already knows who you are.</p>
          <label class="small">
            <input #vo type="checkbox" class="toggle" [checked]="voiceOn() && voiceOk()" [disabled]="!voiceOk()" (change)="voiceOn.set(vo.checked)" />
            <span><b>Use your microphone and speaker.</b>
              @if (voiceOk()) { Speech is turned into text on this computer; audio is never stored. Use headphones if the assistant hears itself. }
              @else { Voice isn't available right now: the voice service isn't running (<code>voice/voice.sh start</code>). You can type instead. }
            </span>
          </label>
          <label class="small">
            <input #ph type="checkbox" class="toggle" [checked]="phone()" (change)="phone.set(ph.checked)" />
            <span><b>Simulate a phone line.</b> The assistant asks for your employee ID and your phone PIN, as it will on a real
              phone line. Set your PIN on <a routerLink="/account">My account</a> first.</span>
          </label>
          <button type="button" class="btn primary" [disabled]="starting()" (click)="start()">{{ starting() ? 'Calling…' : 'Call IT' }}</button>
        </section>
      }
    </div>
  `,
})
export class CallPage implements OnDestroy {
  private readonly api = inject(Api);
  private readonly mail = inject(MailStore);
  readonly auth = inject(AuthStore);
  readonly call = signal<Call | null>(null);
  readonly phone = signal(false);
  readonly starting = signal(false);
  readonly text = signal('');
  readonly pin = signal('');
  readonly error = signal<string | null>(null);
  readonly keys = ['1', '2', '3', '4', '5', '6', '7', '8', '9', '0'];
  readonly dots = computed(() => '•'.repeat(this.pin().length));
  readonly ended = computed(() => ['ENDED', 'TRANSFERRED'].includes(this.call()?.stage ?? ''));
  private readonly turnsBox = viewChild<ElementRef<HTMLElement>>('turnsBox');
  private timer: ReturnType<typeof setTimeout> | null = null;
  readonly voiceOk = signal(false);
  readonly voiceOn = signal(true);
  readonly mic = signal<MicState>('off');
  readonly aiSpeaking = signal(false);
  readonly sending = signal(false);
  readonly note = signal<string | null>(null);
  private audio: CallAudio | null = null;
  /** The last AI turn already queued to be spoken. */
  private spokenUpTo = -1;
  /** Keeps turns in order while each is split into sentences. */
  private speechChain: Promise<void> = Promise.resolve();

  constructor() {
    this.api.voiceAvailable().then((v) => this.voiceOk.set(v.available)).catch(() => this.voiceOk.set(false));
  }

  ngOnDestroy() {
    if (this.timer) clearTimeout(this.timer);
    this.audio?.stop();
  }

  micLabel() {
    if (this.mic() === 'muted') return 'Muted';
    if (this.mic() === 'hearing') return 'Hearing you…';
    return this.aiSpeaking() ? 'Assistant speaking' : 'Listening';
  }

  toggleMute() {
    this.audio?.setMuted(this.mic() !== 'muted');
  }

  private async heard(wav: Blob) {
    const c = this.call();
    if (!c || c.busy || this.ended()) return;
    this.sending.set(true);
    this.note.set(null);
    try {
      const r = await this.api.callAudio(c.id, wav);
      if (!r.heard) {
        this.note.set("Sorry, I didn't catch that.");
      } else {
        this.update(r.call);
      }
    } catch (err) {
      this.note.set(errorMessage(err));
    } finally {
      this.sending.set(false);
    }
  }

  outcomeText(c: Call) {
    switch (c.outcome) {
      case 'RESOLVED': return 'Call ended: fixed during the call.';
      case 'TRANSFERRED': return `Call passed to a person: ${c.transferReason ?? ''} Live hand-over to staff comes in a later step; someone will follow up.`;
      case 'TICKET_FILED': return 'Call ended: a ticket was filed and the support team will follow up.';
      default: return 'Call ended.';
    }
  }

  async start() {
    this.starting.set(true);
    this.error.set(null);
    this.spokenUpTo = -1;
    let micReady: Promise<void> = Promise.resolve();
    if (this.voiceOk() && this.voiceOn()) {
      // Inside the click, so the browser allows the microphone prompt and sound. The call starts without waiting for
      // the microphone, so the greeting plays at once.
      const audio = new CallAudio((w) => void this.heard(w), (s, ai) => { this.mic.set(s); this.aiSpeaking.set(ai); });
      this.audio = audio;
      micReady = audio.start().catch((err) => {
        audio.stop();
        if (this.audio === audio) this.audio = null;
        this.error.set(`The microphone isn't available (${errorMessage(err)}). You can type instead.`);
      });
    }
    try {
      this.update(await this.api.startCall(this.phone()));
      await micReady;
    } catch (err) {
      this.error.set(errorMessage(err));
    } finally {
      this.starting.set(false);
    }
  }

  async send(e: Event) {
    e.preventDefault();
    const c = this.call();
    const words = this.text().trim();
    if (!c || !words) return;
    this.text.set('');
    await this.act(() => this.api.callSay(c.id, words));
  }

  press(k: string) {
    if (this.pin().length < 6) this.pin.update((p) => p + k);
  }

  async sendPin() {
    const c = this.call();
    if (!c) return;
    const digits = this.pin();
    this.pin.set('');
    await this.act(() => this.api.callKeypad(c.id, digits));
  }

  async hangUp() {
    const c = this.call();
    this.audio?.stop();
    this.audio = null;
    if (c) await this.act(() => this.api.hangUp(c.id));
  }

  reset() {
    this.audio?.stop();
    this.audio = null;
    this.call.set(null);
    this.error.set(null);
    this.note.set(null);
  }

  private async act(fn: () => Promise<Call>) {
    this.error.set(null);
    try {
      this.update(await fn());
    } catch (err) {
      this.error.set(errorMessage(err));
    }
  }

  /** Shows the call, and polls while the assistant is working on a reply. */
  private update(c: Call) {
    this.call.set(c);
    if (this.audio) {
      this.audio.accepting = !c.busy && !['ENDED', 'TRANSFERRED'].includes(c.stage);
      const audio = this.audio;
      for (let i = this.spokenUpTo + 1; i < c.turns.length; i++) {
        if (c.turns[i].speaker === 'AI') {
          const turn = i;
          // Sentence by sentence: the first plays while the rest are made.
          this.speechChain = this.speechChain.then(async () => {
            try {
              const { parts } = await this.api.callSpeechParts(c.id, turn);
              for (let k = 0; k < parts; k++) audio.say(this.api.callSpeech(c.id, turn, k));
            } catch {
              audio.say(this.api.callSpeech(c.id, turn));
            }
          });
        }
      }
      this.spokenUpTo = c.turns.length - 1;
    }
    setTimeout(() => {
      const el = this.turnsBox()?.nativeElement;
      if (el) el.scrollTop = el.scrollHeight;
    });
    if (this.timer) clearTimeout(this.timer);
    if (c.busy) {
      this.timer = setTimeout(async () => {
        try {
          this.update(await this.api.call(c.id));
        } catch (err) {
          this.error.set(errorMessage(err));
        }
      }, 800);
    } else {
      void this.mail.refresh();
    }
  }
}
