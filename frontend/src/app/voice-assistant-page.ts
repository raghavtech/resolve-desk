import { Component, computed, inject, signal } from '@angular/core';
import { RouterLink } from '@angular/router';
import { Api, Settings, StatusStore, errorMessage } from './api';
import { VOICE_OPTIONS } from './settings-schema';

interface Line { key: string; label: string; when: string; placeholders: string }

/** Every line the assistant says, in call order, with when it's said and what it can mention. */
const LINES: Line[] = [
  { key: 'greeting', label: 'Greeting (portal)', when: 'A signed-in employee calls from the portal.', placeholders: '{firstName} {company} {assistantName} {disclosure}' },
  { key: 'greetingPhone', label: 'Greeting (phone line)', when: 'A phone caller, before verification. Ask for the employee ID here.', placeholders: '{company} {assistantName} {disclosure}' },
  { key: 'verified', label: 'Verified', when: 'A phone caller typed the right PIN.', placeholders: '{firstName}' },
  { key: 'ticketOpened', label: 'Ticket opened', when: 'The problem is understood and filed; the AI starts working.', placeholders: '{ticket}' },
  { key: 'resolved', label: 'Fixed on the call', when: 'An account action fixed it during the call.', placeholders: '{ticket}' },
  { key: 'stepsIntro', label: 'Start of a walk-through', when: 'There are steps for the caller to do.', placeholders: '{stepCount} {step}' },
  { key: 'nextStep', label: 'Next step', when: 'The caller finished a step.', placeholders: '{cheer} {step}' },
  { key: 'allStepsDone', label: 'All steps done', when: 'After the last step.', placeholders: '' },
  { key: 'fixed', label: 'It works', when: 'The caller says the steps worked.', placeholders: '{ticket}' },
  { key: 'stuck', label: 'Stuck', when: 'The caller is stuck on a step.', placeholders: '' },
  { key: 'anythingElse', label: 'Something else', when: 'The caller has another problem.', placeholders: '' },
  { key: 'goodbye', label: 'Goodbye', when: 'The caller is done.', placeholders: '' },
  { key: 'transfer', label: 'Passing to a person', when: 'The caller asks for a person, is stuck, or the AI can\'t help.', placeholders: '{ticket}' },
];

/**
 * The voice assistant's set-up for admins: persona, how it talks, its tools and behaviour. Verification, the policy
 * gate and the disclosure aren't here: they stay on whatever is configured.
 */
@Component({
  selector: 'app-voice-assistant-page',
  imports: [RouterLink],
  styles: [`
    .grid2 { display: grid; grid-template-columns: 220px minmax(0, 1fr); gap: 12px 18px; align-items: start; }
    .grid2 > label { font-weight: 550; font-size: 14px; padding-top: 6px; }
    .help { font-size: 13px; color: var(--muted); margin: 4px 0 0; }
    .line { padding: 12px 0; border-bottom: 1px solid var(--line); }
    .line:last-child { border-bottom: 0; }
    .line-head { display: flex; justify-content: space-between; gap: 12px; align-items: baseline; flex-wrap: wrap; }
    .line textarea, .card textarea { font: inherit; font-size: 14px; min-height: 52px; }
    .ph { font: 12px var(--mono); color: var(--muted); }
    .tool { display: flex; gap: 12px; align-items: flex-start; padding: 10px 0; border-bottom: 1px solid var(--line); }
    .tool:last-child { border-bottom: 0; }
    .tool .t { flex: 1; }
    .lock { font-size: 12px; color: var(--muted); }
    .redirect { display: grid; grid-template-columns: 240px minmax(0, 1fr) auto; gap: 8px; align-items: start; margin-bottom: 8px; }
    .preview { background: var(--ai-bg); border: 1px solid var(--ai-line); border-radius: 10px; padding: 10px 12px; font-size: 14px; }
    .savebar2 { position: sticky; bottom: 0; display: flex; gap: 10px; align-items: center; padding: 12px 0; background: var(--bg); border-top: 1px solid var(--line); margin-top: 16px; }
    @media (max-width: 760px) { .grid2, .redirect { grid-template-columns: minmax(0, 1fr); } }
  `],
  template: `
    <div class="page">
      <div class="page-head">
        <div>
          <h1>Voice assistant</h1>
          <p class="muted lead">How the AI assistant on Call IT sounds and behaves: its persona, instructions, what it says, the tools it
            may use, and how it handles callers. Identity checks, the policy gate and the AI disclosure always apply.</p>
        </div>
        <a class="btn" routerLink="/call">Try a call</a>
      </div>
      @if (error(); as e) { <div class="notice bad" role="alert">{{ e }}</div> }
      @if (saved()) { <div class="notice ok">Saved. New calls use it straight away.</div> }

      @if (phone(); as d) {
        <section class="card">
          <h2>Persona</h2>
          <div class="grid2" style="margin-top: 12px">
            <label for="va-name">Name</label>
            <div><input id="va-name" type="text" maxlength="40" style="width: 340px; max-width: 100%" placeholder="Leave blank for “your AI assistant”" [value]="d.assistantName" (input)="set('assistantName', $any($event.target).value)" />
              <p class="help">How it introduces itself, like “I'm Ava, an AI assistant.”</p></div>
            <label for="va-voice">Voice</label>
            <div class="row">
              <select id="va-voice" (change)="set('voiceName', $any($event.target).value)">
                @for (o of voices; track o[0]) { <option [value]="o[0]" [selected]="d.voiceName === o[0]">{{ o[1] }}</option> }
              </select>
              <input type="number" min="0.7" max="1.4" step="0.05" [value]="d.voiceSpeed" (change)="set('voiceSpeed', +$any($event.target).value)" aria-label="Speaking speed" style="width: 90px" />
              <span class="unit">× speed</span>
              <button type="button" class="btn" [disabled]="playing()" (click)="play()">{{ playing() ? 'Playing…' : 'Play sample' }}</button>
            </div>
            <label>Greeting preview</label>
            <div class="preview">{{ preview() }}</div>
          </div>
        </section>

        <section class="card">
          <h2>How it talks</h2>
          <div class="grid2" style="margin-top: 12px">
            <label for="va-instr">Instructions</label>
            <div>
              <textarea id="va-instr" rows="6" maxlength="4000" class="plain" [value]="d.instructions" (input)="set('instructions', $any($event.target).value)"
                        placeholder="For example: Be upbeat and concise. Use plain words, no jargon. Before filing a printer problem, ask which printer and the error on its screen."></textarea>
              <p class="help">Guidance for the model when it reads a caller's problem and asks clarifying questions: tone, and what to ask about.
                It can't change identity checks, account rules or what the assistant may reveal. The lines below are spoken as written.</p>
            </div>
          </div>
          <h3 class="small-title muted" style="margin-top: 18px">What it says</h3>
          <p class="help" style="margin-top: 0">Leave a line blank to use the built-in wording, shown greyed out. Words in braces are filled in when spoken.</p>
          @for (l of lines; track l.key) {
            <div class="line">
              <div class="line-head">
                <b class="small">{{ l.label }}</b>
                <span class="muted small">{{ l.when }}</span>
              </div>
              <textarea rows="2" class="plain" maxlength="600" [value]="d.script[l.key]" [placeholder]="defaults()[l.key] ?? ''"
                        (input)="setLine(l.key, $any($event.target).value)" [attr.aria-label]="l.label"></textarea>
              <div class="line-head">
                <span class="ph">{{ l.placeholders }}</span>
                @if (d.script[l.key]) { <button type="button" class="link small" (click)="setLine(l.key, '')">Use built-in wording</button> }
              </div>
              @if ((l.key === 'greeting' || l.key === 'greetingPhone') && d.script[l.key] && !d.script[l.key].includes('{disclosure}')) {
                <p class="small err">Include {{ '{' }}disclosure{{ '}' }}: callers must hear that it's an AI, that the call is transcribed, and that they can ask for a person.</p>
              }
            </div>
          }
        </section>

        <section class="card">
          <h2>Tools</h2>
          <p class="help">What the assistant may do during a call.</p>
          @for (t of tools; track t.key) {
            <div class="tool">
              <input type="checkbox" class="toggle" [id]="'tool-' + t.key" [checked]="d.tools[t.key]" (change)="setTool(t.key, $any($event.target).checked)" />
              <label class="t" [for]="'tool-' + t.key"><b>{{ t.label }}</b><div class="help">{{ t.help }}</div></label>
            </div>
          }
          <div class="tool"><input type="checkbox" class="toggle" checked disabled /><div class="t"><b>Verify callers</b> <span class="lock">· always on</span>
            <div class="help">Portal sign-in, or employee ID and keypad PIN on a phone line. Limits are under Settings › Call IT.</div></div></div>
          <div class="tool"><input type="checkbox" class="toggle" checked disabled /><div class="t"><b>Pass the caller to a person</b> <span class="lock">· always on</span>
            <div class="help">On request, when stuck, or when the AI can't help.</div></div></div>
        </section>

        <section class="card">
          <h2>Behaviour</h2>
          <div class="grid2" style="margin-top: 12px">
            <label for="va-rb">Read the problem back</label>
            <div>
              <select id="va-rb" (change)="set('readBack', $any($event.target).value)">
                <option value="WHEN_UNCLEAR" [selected]="d.readBack === 'WHEN_UNCLEAR'">Only when it's unclear (recommended)</option>
                <option value="ALWAYS" [selected]="d.readBack === 'ALWAYS'">Always, before filing a ticket</option>
                <option value="NEVER" [selected]="d.readBack === 'NEVER'">Never</option>
              </select>
            </div>
            <label for="va-cq">Clarifying questions</label>
            <div><input id="va-cq" type="number" min="0" max="5" [value]="d.maxClarifyingQuestions" (change)="set('maxClarifyingQuestions', +$any($event.target).value)" />
              <p class="help">At most this many before it files what it has.</p></div>
            <label for="va-tp">Phrases that mean “get me a person”</label>
            <div><input id="va-tp" type="text" class="wide" [value]="d.transferPhrases.join(', ')" (change)="setList($any($event.target).value)"
                        placeholder="escalate, supervisor, manager" />
              <p class="help">Comma-separated, on top of the built-in ones like “speak to a person”.</p></div>
          </div>
          <h3 class="small-title muted" style="margin-top: 18px">Topics it redirects</h3>
          <p class="help" style="margin-top: 0">When a caller mentions any of the keywords, the assistant says the reply instead of filing a ticket.</p>
          @for (r of d.redirects; track $index; let i = $index) {
            <div class="redirect">
              <input type="text" maxlength="300" placeholder="payroll, payslip, salary" [value]="r.keywords" (input)="setRedirect(i, 'keywords', $any($event.target).value)" aria-label="Keywords" />
              <textarea rows="2" class="plain" maxlength="600" placeholder="For payroll questions, please use the HR portal." [value]="r.reply" (input)="setRedirect(i, 'reply', $any($event.target).value)" aria-label="Reply"></textarea>
              <button type="button" class="btn" (click)="removeRedirect(i)" aria-label="Remove topic">Remove</button>
            </div>
          }
          <button type="button" class="btn" (click)="addRedirect()">Add a topic</button>
        </section>

        <div class="savebar2">
          <button type="button" class="btn primary" [disabled]="!dirty() || saving()" (click)="save()">{{ saving() ? 'Saving…' : 'Save' }}</button>
          <button type="button" class="btn" [disabled]="!dirty() || saving()" (click)="discard()">Discard changes</button>
          @if (dirty()) { <span class="muted small">Unsaved changes</span> }
        </div>
      } @else if (!error()) {
        <p class="muted">Loading…</p>
      }
    </div>
  `,
})
export class VoiceAssistantPage {
  private readonly api = inject(Api);
  private readonly store = inject(StatusStore);
  readonly voices = VOICE_OPTIONS;
  readonly lines = LINES;
  readonly tools = [
    { key: 'accountActions', label: 'Fix account problems on the call', help: 'Unlock the caller\'s account or send a password reset link, through the policy gate. Off: those go to a person.' },
    { key: 'fileTickets', label: 'File tickets', help: 'Open a ticket for the caller\'s problem and let the AI specialist work on it. Off: the caller is passed to a person.' },
    { key: 'walkThrough', label: 'Walk through steps', help: 'Guide the caller one step at a time and wait for each. Off: the steps are read once and left on the ticket.' },
    { key: 'ticketStatus', label: 'Tell callers about their tickets', help: 'Answer “what\'s the status of my tickets?” with the caller\'s own open tickets.' },
  ];
  readonly saved_ = signal<Settings | null>(null);
  readonly draft = signal<Settings | null>(null);
  readonly defaults = signal<Record<string, string>>({});
  readonly saving = signal(false);
  readonly saved = signal(false);
  readonly playing = signal(false);
  readonly error = signal<string | null>(null);
  /** The phone settings being edited, typed loosely like the rest of the settings. */
  readonly phone = computed<any>(() => this.draft()?.['phone'] ?? null);
  readonly dirty = computed(() => JSON.stringify(this.draft()?.['phone']) !== JSON.stringify(this.saved_()?.['phone']));
  readonly preview = computed(() => {
    const p = this.draft()?.['phone'];
    if (!p) return '';
    const name = (p.assistantName ?? '').trim();
    const disclosure = (name ? `I'm ${name}, an AI assistant.` : "I'm your AI assistant.")
      + ' Just so you know, this call is transcribed but not recorded, and you can ask for a person at any time.';
    const template = p.script.greeting || this.defaults()['greeting'] || '';
    return template.replaceAll('{firstName}', 'Maya').replaceAll('{company}', 'Acme').replaceAll('{disclosure}', disclosure)
      .replaceAll('{assistantName}', name || 'your AI assistant').replace(/\{[a-zA-Z]+}/g, '');
  });

  constructor() {
    void this.load();
  }

  private async load() {
    try {
      const [s, script] = await Promise.all([this.api.settings(), this.api.callScript()]);
      this.saved_.set(s);
      this.draft.set(structuredClone(s));
      this.defaults.set(script.defaults);
    } catch (err) {
      this.error.set(errorMessage(err));
    }
  }

  private change(fn: (phone: any) => void) {
    const next = structuredClone(this.draft()!);
    fn(next['phone']);
    this.draft.set(next);
    this.saved.set(false);
  }

  set(key: string, value: unknown) { this.change((p) => (p[key] = value)); }
  setLine(key: string, value: string) { this.change((p) => (p.script[key] = value)); }
  setTool(key: string, on: boolean) { this.change((p) => (p.tools[key] = on)); }
  setList(text: string) { this.change((p) => (p.transferPhrases = text.split(',').map((x) => x.trim()).filter((x) => x))); }
  setRedirect(i: number, field: 'keywords' | 'reply', value: string) { this.change((p) => (p.redirects[i][field] = value)); }
  addRedirect() { this.change((p) => p.redirects.push({ keywords: '', reply: '' })); }
  removeRedirect(i: number) { this.change((p) => p.redirects.splice(i, 1)); }

  discard() {
    this.draft.set(structuredClone(this.saved_()!));
    this.error.set(null);
  }

  async save() {
    this.saving.set(true);
    this.error.set(null);
    try {
      // Only the voice assistant's part changes; the rest is saved as it is now on the server.
      const latest = await this.api.settings();
      latest['phone'] = this.draft()!['phone'];
      const s = await this.api.saveSettings(latest);
      this.saved_.set(s);
      this.draft.set(structuredClone(s));
      this.store.settings.set(s);
      this.saved.set(true);
    } catch (err) {
      this.error.set(errorMessage(err));
    } finally {
      this.saving.set(false);
    }
  }

  async play() {
    const p = this.draft()!['phone'];
    this.playing.set(true);
    try {
      const ctx = new AudioContext();
      const buffer = await ctx.decodeAudioData(await this.api.voiceSample(p.voiceName, p.voiceSpeed));
      const src = ctx.createBufferSource();
      src.buffer = buffer;
      src.connect(ctx.destination);
      src.onended = () => { this.playing.set(false); void ctx.close(); };
      src.start();
    } catch (err) {
      this.playing.set(false);
      this.error.set(`Couldn't play the sample: ${errorMessage(err)}. Is the voice service running?`);
    }
  }
}
