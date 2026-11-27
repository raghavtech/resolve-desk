import { Component, computed, inject, signal } from '@angular/core';
import { RouterLink } from '@angular/router';
import { Api, Settings, StatusStore, bytes, errorMessage } from './api';
import { EMBEDDING_PREFIXES, Field, GROUPS, Group } from './settings-schema';

@Component({
  selector: 'app-settings-page',
  imports: [RouterLink],
  template: `
    <div class="page settings">
      <aside class="side" aria-label="Settings sections">
        @for (g of groups; track g.id) {
          <button type="button" [class.on]="active().id === g.id" [attr.aria-current]="active().id === g.id" (click)="activeId.set(g.id)">
            {{ g.title }}
            @if (groupDirty(g)) {
              <span class="dot-small" aria-label="unsaved changes"></span>
            }
          </button>
        }
      </aside>

      <section class="panel">
        <div class="panel-head">
          <div>
            <h1>{{ active().title }}</h1>
            <p class="muted">{{ active().intro }}</p>
          </div>
          <button type="button" class="link" (click)="resetGroup(active())" [disabled]="!defaults()">Restore defaults</button>
        </div>

        @if (active().reindex) {
          <div class="notice warn">Saving a change on this page means <a routerLink="/library">reindexing</a> before it takes effect. Search keeps using the current index until then.</div>
        }
        @if (active().id === 'rerank') {
          @if (store.status(); as s) {
            <div class="model-box" [class.ok]="s.reranker.installed && !dirtyRepo()">
              @if (s.reranker.download.running) {
                <span>Downloading {{ s.reranker.repo }}: {{ fmt(s.reranker.download.bytesDone) }}
                  @if (s.reranker.download.bytesTotal) { of {{ fmt(s.reranker.download.bytesTotal) }} }
                </span>
              } @else if (dirtyRepo()) {
                <span>Save your changes before downloading this model.</span>
              } @else if (s.reranker.installed) {
                <span><b>{{ s.reranker.repo }}</b> is installed and runs locally.</span>
              } @else {
                <span><b>{{ s.reranker.repo }}</b> isn't downloaded yet. This is the one step that uses the internet, and it fetches the model from Hugging Face once.</span>
                <button type="button" class="btn primary" (click)="downloadReranker()">Download model</button>
              }
              @if (s.reranker.download.error) {
                <div class="err">Download failed: {{ s.reranker.download.error }}</div>
              }
            </div>
          }
        }

        @if (draft(); as d) {
          <div class="fields">
            @for (f of visibleFields(); track f.path) {
              <div class="field" [class.wide-field]="f.type === 'textarea'" [class.changed]="isChanged(f)">
                <label [attr.for]="f.path">{{ f.label }}</label>
                <div class="control">
                  @switch (f.type) {
                    @case ('toggle') {
                      <input [id]="f.path" type="checkbox" class="toggle" [checked]="value(f)" (change)="set(f, $any($event.target).checked)" />
                    }
                    @case ('select') {
                      <select [id]="f.path" (change)="set(f, $any($event.target).value)">
                        @for (o of f.options; track o.value) {
                          <option [value]="o.value" [selected]="value(f) === o.value">{{ o.label }}</option>
                        }
                      </select>
                      @if (f.preview === 'voice') {
                        <button type="button" class="btn" [disabled]="playing()" (click)="playVoice(value(f))">{{ playing() ? 'Playing…' : 'Play sample' }}</button>
                      }
                    }
                    @case ('number') {
                      <input [id]="f.path" type="number" [min]="f.min" [max]="f.max" [step]="f.step" [value]="value(f)" (change)="setNumber(f, $any($event.target).value)" />
                      @if (f.unit) {
                        <span class="unit">{{ f.unit }}</span>
                      }
                    }
                    @case ('textarea') {
                      <textarea [id]="f.path" rows="6" [value]="value(f)" (input)="set(f, $any($event.target).value)"></textarea>
                    }
                    @case ('list') {
                      <input [id]="f.path" type="text" class="wide" [value]="value(f).join(', ')" (change)="setList(f, $any($event.target).value)" />
                    }
                    @case ('model') {
                      <input [id]="f.path" type="text" list="ollama-models" [value]="value(f)" (input)="set(f, $any($event.target).value)" />
                    }
                    @default {
                      <input [id]="f.path" type="text" class="wide" [value]="value(f)" (input)="set(f, $any($event.target).value)" />
                    }
                  }
                </div>
                <p class="help">{{ f.help }}</p>
              </div>
            }
          </div>
          <datalist id="ollama-models">
            @for (m of store.status()?.ollama?.models ?? []; track m) {
              <option [value]="m"></option>
            }
          </datalist>
        }
      </section>

      <div class="savebar" [class.show]="dirty() || saved() || saveError()" role="status">
        @if (saveError(); as e) {
          <span class="err">{{ e }}</span>
        } @else if (dirty()) {
          <span>Unsaved changes{{ willNeedReindex() ? '. These will require a reindex.' : '' }}</span>
        } @else if (saved()) {
          <span>Saved</span>
        }
        <span class="grow"></span>
        @if (dirty()) {
          <button type="button" class="btn" (click)="discard()">Discard</button>
          <button type="button" class="btn primary" (click)="save()" [disabled]="saving()">Save</button>
        }
      </div>
    </div>
  `,
})
export class SettingsPage {
  private readonly api = inject(Api);
  readonly store = inject(StatusStore);
  readonly groups = GROUPS;
  readonly fmt = bytes;

  readonly activeId = signal(GROUPS[0].id);
  readonly active = computed(() => GROUPS.find((g) => g.id === this.activeId())!);
  readonly saved_ = signal<Settings | null>(null);
  readonly draft = signal<Settings | null>(null);
  readonly defaults = signal<Settings | null>(null);
  readonly saving = signal(false);
  readonly playing = signal(false);

  /** Plays the greeting in a voice, at the speed in the form, before it's saved. */
  async playVoice(voice: string) {
    this.playing.set(true);
    try {
      const speed = this.read(this.draft(), 'phone.voiceSpeed') ?? 1;
      const ctx = new AudioContext();
      const buffer = await ctx.decodeAudioData(await this.api.voiceSample(voice, speed));
      const src = ctx.createBufferSource();
      src.buffer = buffer;
      src.connect(ctx.destination);
      src.onended = () => {
        this.playing.set(false);
        void ctx.close();
      };
      src.start();
    } catch (err) {
      this.playing.set(false);
      alert(`Couldn't play the sample: ${errorMessage(err)}. Is the voice service running (voice/voice.sh start)?`);
    }
  }
  readonly saved = signal(false);
  readonly saveError = signal<string | null>(null);

  readonly dirty = computed(() => JSON.stringify(this.draft()) !== JSON.stringify(this.saved_()));
  readonly visibleFields = computed(() => {
    const d = this.draft();
    return d ? this.active().fields.filter((f) => !f.when || f.when(d)) : [];
  });
  readonly dirtyRepo = computed(() => {
    const a = this.draft()?.['rerank'];
    const b = this.saved_()?.['rerank'];
    return !!a && !!b && (a.huggingFaceRepo !== b.huggingFaceRepo || a.onnxFile !== b.onnxFile);
  });
  readonly willNeedReindex = computed(() => {
    const spec = this.store.status()?.activeSpec;
    return !!spec && JSON.stringify(spec) !== JSON.stringify(this.draft()?.['index']);
  });

  constructor() {
    void this.load();
  }

  private async load() {
    try {
      const [cur, def] = await Promise.all([this.api.settings(), this.api.defaults()]);
      this.saved_.set(cur);
      this.draft.set(structuredClone(cur));
      this.defaults.set(def);
    } catch (e) {
      this.saveError.set(errorMessage(e));
    }
  }

  private read(obj: any, path: string) {
    return path.split('.').reduce((o, k) => o?.[k], obj);
  }

  value(f: Field) {
    return this.read(this.draft(), f.path);
  }

  isChanged(f: Field) {
    return JSON.stringify(this.value(f)) !== JSON.stringify(this.read(this.saved_(), f.path));
  }

  groupDirty(g: Group) {
    return g.fields.some((f) => this.isChanged(f));
  }

  set(f: Field, v: unknown) {
    const next = structuredClone(this.draft()!);
    const keys = f.path.split('.');
    const leaf = keys.pop()!;
    keys.reduce((o: any, k) => o[k], next)[leaf] = v;
    if (f.path === 'index.embeddingModel') {
      const prefixes = EMBEDDING_PREFIXES[String(v).split(':')[0]];
      if (prefixes) {
        next['index'].documentPrefix = prefixes[0];
        next['index'].queryPrefix = prefixes[1];
      }
    }
    this.draft.set(next);
    this.saved.set(false);
    this.saveError.set(null);
  }

  setNumber(f: Field, raw: string) {
    const n = Number(raw);
    if (raw !== '' && Number.isFinite(n)) this.set(f, n);
  }

  setList(f: Field, raw: string) {
    this.set(f, raw.split(',').map((x) => x.trim()).filter(Boolean));
  }

  resetGroup(g: Group) {
    for (const f of g.fields) {
      this.set(f, structuredClone(this.read(this.defaults(), f.path)));
    }
  }

  discard() {
    this.draft.set(structuredClone(this.saved_()!));
    this.saveError.set(null);
  }

  async save() {
    this.saving.set(true);
    this.saveError.set(null);
    try {
      // Sources are edited in the Library, so take the latest list rather than a possibly stale copy.
      const latest = await this.api.settings();
      const saved = await this.api.saveSettings({ ...this.draft()!, sources: latest.sources });
      this.saved_.set(saved);
      this.draft.set(structuredClone(saved));
      this.store.settings.set(saved);
      this.saved.set(true);
      await this.store.refresh();
    } catch (e) {
      this.saveError.set(errorMessage(e));
    } finally {
      this.saving.set(false);
    }
  }

  async downloadReranker() {
    try {
      await this.api.downloadReranker();
      await this.store.refresh();
    } catch (e) {
      this.saveError.set(errorMessage(e));
    }
  }
}
