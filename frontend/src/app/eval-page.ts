import { Component, OnDestroy, computed, inject, signal } from '@angular/core';
import { RouterLink } from '@angular/router';
import { Api, EvalCase, EvalRanked, EvalReport, EvalStatus, EvalVariant, StatusStore, errorMessage, lowerIsBetter } from './api';

interface Group {
  title: string;
  prefix: string;
}

const GROUPS: Group[] = [
  { title: 'Incident retrieval', prefix: 'incidents.' },
  { title: 'Article retrieval', prefix: 'articles.' },
  { title: 'Coverage', prefix: 'coverage.' },
  { title: 'Context sent to the model', prefix: 'context.' },
  { title: 'Answers', prefix: 'answer.' },
  { title: 'Privacy', prefix: 'privacy.' },
  { title: 'Access', prefix: 'access.' },
];

/** The metrics the ablation table shows unless "All metrics" is on. Matched by prefix, since k is in the name. */
const KEY_METRICS = ['incidents.ndcg@', 'incidents.currentFirst', 'incidents.stale@', 'articles.ndcg@', 'coverage.accuracy',
  'context.recall', 'context.precision', 'context.outdated', 'answer.stepCoverage', 'answer.judge', 'privacy.leak', 'access.leak'];

/** The golden-set evaluation: start a run, follow it, and read what each stage of the pipeline is worth. */
@Component({
  selector: 'app-eval-page',
  imports: [RouterLink],
  styles: [`
    .controls-row { display: flex; flex-wrap: wrap; gap: 10px 22px; align-items: center; }
    .controls-row label { display: inline-flex; align-items: center; gap: 7px; font-size: 14px; }
    .run-bar { display: flex; gap: 10px; align-items: center; margin-top: 14px; flex-wrap: wrap; }
    .track { height: 6px; background: var(--surface-2); border-radius: 3px; overflow: hidden; margin-top: 8px; }
    .track span { display: block; height: 100%; background: var(--accent); transition: width 0.4s; }
    .groups { display: grid; grid-template-columns: repeat(auto-fit, minmax(300px, 1fr)); gap: 16px; margin-bottom: 16px; }
    .groups .card { margin: 0; }
    .mrow { display: grid; grid-template-columns: 1fr auto; gap: 2px 12px; padding: 6px 0; border-top: 1px solid var(--line); }
    .mrow:first-of-type { border-top: 0; }
    .mrow .name { font-size: 13px; font-weight: 550; }
    .mrow .val { font-variant-numeric: tabular-nums; font-weight: 600; text-align: right; }
    .mrow .why { grid-column: 1 / -1; font-size: 12px; color: var(--muted); }
    .scroll { overflow-x: auto; }
    .abl td, .abl th { white-space: nowrap; }
    .abl td.num, .abl th.num { text-align: right; padding-left: 12px; }
    .up { color: var(--ok); }
    .down { color: var(--bad-ink); }
    .zero { color: var(--muted); }
    .src { font-family: ui-monospace, SFMono-Regular, Menlo, monospace; font-size: 12px; margin-right: 6px; }
    .src.g2 { color: var(--ok); font-weight: 650; }
    .src.g1 { color: var(--accent); }
    .src.old { color: var(--warn-ink); text-decoration: line-through; }
    .src.none { color: var(--muted); }
    .cases td { white-space: normal; }
    .cases tr.case { cursor: pointer; }
    .cases tr.case:hover td { background: var(--surface-2); }
    .cases tr.open td { background: var(--surface-2); }
    .detail { padding: 10px 4px 14px; display: grid; gap: 10px; }
    .detail pre { white-space: pre-wrap; font: inherit; font-size: 13px; background: var(--surface); border: 1px solid var(--line); border-radius: 6px; padding: 10px; margin: 0; }
    .legend { display: flex; gap: 14px; flex-wrap: wrap; font-size: 12px; color: var(--muted); margin: 0 0 8px; }
    .judge { font-variant-numeric: tabular-nums; font-weight: 600; }
  `],
  template: `
    <div class="page wide">
      <div class="card-head">
        <div>
          <h1>Evaluation</h1>
          <p class="muted lead">
            Measures the ticket pipeline against {{ caseCount() || 'the' }} golden tickets over the sample corpus, in a sandbox
            that never touches your own tickets, articles or settings. Ablations switch one stage at a time to show what it's worth.
          </p>
        </div>
        @if (report(); as r) {
          <div class="row">
            <select #pick aria-label="Report" (change)="open(pick.value)">
              @for (id of reports(); track id) {
                <option [value]="id" [selected]="id === r.id">{{ label(id) }}</option>
              }
            </select>
            <a class="btn" [href]="'/api/eval/reports/' + r.id + '.md'" target="_blank" rel="noopener">Markdown</a>
            <a class="btn" [href]="'/api/eval/reports/' + r.id" target="_blank" rel="noopener">JSON</a>
          </div>
        }
      </div>

      @if (error(); as e) {
        <div class="notice bad" role="alert">{{ e }}</div>
      }

      <section class="card">
        <h2>Run</h2>
        <div class="controls-row">
          <label><input type="checkbox" class="toggle" [checked]="ablations()" (change)="ablations.set($any($event.target).checked)" [disabled]="running()" />Ablations</label>
          <label><input type="checkbox" class="toggle" [checked]="answers()" (change)="answers.set($any($event.target).checked)" [disabled]="running()" />Generate and score answers</label>
          <label><input type="checkbox" class="toggle" [checked]="judge()" (change)="judge.set($any($event.target).checked)" [disabled]="running() || !answers()" />LLM judge</label>
          <label><input type="checkbox" class="toggle" [checked]="answerAblations()" (change)="answerAblations.set($any($event.target).checked)" [disabled]="running() || !answers() || !ablations()" />Answers for ablations too (slow)</label>
          <label>Judge model
            <select #jm (change)="judgeModel.set(jm.value)" [disabled]="running() || !answers() || !judge()">
              <option value="">Same as the answer model</option>
              @for (m of models(); track m) {
                <option [value]="m" [selected]="m === judgeModel()">{{ m }}</option>
              }
            </select>
          </label>
        </div>
        @if (!rerankerInstalled()) {
          <div class="notice warn">The reranker isn't downloaded, so relevance and coverage use keyword and vector scores only, and the reranking
            ablation is skipped. <a routerLink="/settings">Download it in Settings</a> for numbers that match production.</div>
        }
        <div class="run-bar">
          @if (running()) {
            <button type="button" class="btn danger" (click)="cancel()">Cancel</button>
          } @else {
            <button type="button" class="btn primary" [disabled]="starting()" (click)="start()">Run evaluation</button>
          }
          <span class="muted small">{{ estimate() }}</span>
        </div>
        @if (status(); as s) {
          @if (s.running) {
            <div class="progress-block">
              <div class="track"><span [style.width.%]="s.total ? (100 * s.done) / s.total : 0"></span></div>
              <div class="progress-line small muted" style="margin-top: 6px">
                <span>{{ s.phase }}</span><span>{{ s.done }} of {{ s.total }} case runs</span>
              </div>
            </div>
          } @else if (s.error) {
            <div class="notice bad">The last run failed: {{ s.error }}</div>
          } @else if (s.phase === 'Cancelled') {
            <div class="notice warn">The last run was cancelled.</div>
          }
        }
      </section>

      @if (report(); as r) {
        @for (w of r.warnings; track w) {
          <div class="notice warn">{{ w }}</div>
        }

        <section class="card">
          <h2>Run {{ label(r.id) }}</h2>
          <dl class="stats">
            <div><dt>Cases</dt><dd>{{ r.setup.cases }} (golden set v{{ r.setup.goldenSetVersion }})</dd></div>
            <div><dt>Took</dt><dd>{{ seconds(r.totalMillis) }}</dd></div>
            <div><dt>Answer model</dt><dd>{{ r.setup.answers ? r.setup.answerModel : 'Answers off' }}</dd></div>
            <div><dt>Judge</dt><dd>{{ r.setup.judge ? r.setup.judgeModel : 'Off' }}</dd></div>
            <div><dt>Embeddings</dt><dd>{{ r.setup.embeddingModel }}</dd></div>
            <div><dt>Reranker</dt><dd>{{ r.setup.rerankerAvailable ? r.setup.reranker : 'Not downloaded' }}</dd></div>
          </dl>
          <div class="chips">
            @for (st of stageList(r); track st[0]) {
              <span class="chip static" [class.on]="st[1] === 'on'">{{ stageName(st[0]) }}: {{ st[1] }}</span>
            }
          </div>
        </section>

        <h2 class="section-title">Baseline: your current settings</h2>
        <div class="groups">
          @for (g of groups; track g.prefix) {
            @if (metricsIn(r.baseline, g.prefix).length) {
              <section class="card">
                <h3 class="small-title">{{ g.title }}</h3>
                @for (k of metricsIn(r.baseline, g.prefix); track k) {
                  <div class="mrow">
                    <span class="name">{{ short(k) }}</span>
                    <span class="val">{{ value(k, r.baseline.metrics[k]) }}</span>
                    <span class="why">{{ r.glossary[k] }}</span>
                  </div>
                }
              </section>
            }
          }
        </div>

        @if (r.ablations.length) {
          <section class="card">
            <div class="card-head">
              <div>
                <h2>Ablations</h2>
                <p class="muted small">Each row switches one stage the other way and shows the change from the baseline.
                  <span class="up">Green</span> is better, <span class="down">red</span> is worse, whichever direction the metric runs.</p>
              </div>
              <label class="small"><input type="checkbox" class="toggle" [checked]="allMetrics()" (change)="allMetrics.set($any($event.target).checked)" /> All metrics</label>
            </div>
            <div class="scroll">
              <table class="abl">
                <thead>
                  <tr>
                    <th>Variant</th>
                    @for (k of ablationKeys(); track k) {
                      <th class="num" [title]="r.glossary[k] ?? ''">{{ col(k) }}</th>
                    }
                  </tr>
                </thead>
                <tbody>
                  <tr>
                    <td><b>Baseline</b></td>
                    @for (k of ablationKeys(); track k) {
                      <td class="num">{{ value(k, r.baseline.metrics[k]) }}</td>
                    }
                  </tr>
                  @for (v of r.ablations; track v.id) {
                    <tr>
                      <td>{{ v.label }}</td>
                      @if (v.skipped) {
                        <td class="muted" [attr.colspan]="ablationKeys().length">Skipped: {{ v.note }}</td>
                      } @else {
                        @for (k of ablationKeys(); track k) {
                          <td class="num" [class]="tone(k, v.delta[k])">{{ delta(k, v.delta[k]) }}</td>
                        }
                      }
                    </tr>
                  }
                </tbody>
              </table>
            </div>
          </section>
        }

        <section class="card">
          <h2>Cases</h2>
          <div class="legend">
            <span><span class="src g2">INC…</span>current fix</span>
            <span><span class="src g1">INC…</span>related</span>
            <span><span class="src old">INC…</span>outdated</span>
            <span><span class="src none">INC…</span>not relevant</span>
            <span>Click a case for the answer and the judge's reason.</span>
          </div>
          <div class="scroll">
            <table class="cases">
              <thead>
                <tr><th>Case</th><th>Top incidents</th><th>Top articles</th><th>Documented</th><th>In the prompt</th>
                  <th class="r">nDCG</th><th class="r">Steps</th><th class="r">Judge</th></tr>
              </thead>
              <tbody>
                @for (c of r.cases; track c.id) {
                  <tr class="case" [class.open]="openCase() === c.id" (click)="toggle(c.id)">
                    <td><b>{{ c.id }}</b><br /><span class="muted small">{{ c.shortDescription }}</span></td>
                    <td>@for (x of c.incidents.slice(0, 3); track x.number) { <span [class]="srcClass(x)">{{ x.number }}</span> }</td>
                    <td>@for (x of c.articles.slice(0, 2); track x.number) { <span [class]="srcClass(x)">{{ x.number }}</span> }</td>
                    <td>
                      {{ c.covered ? 'Yes' : 'No' }}
                      @if (c.covered !== c.documented) { <span class="tag bad" title="The golden set disagrees">wrong</span> }
                    </td>
                    <td>@for (n of c.context; track n) { <span [class]="contextClass(c, n)">{{ n }}</span> }</td>
                    <td class="r">{{ value('', c.metrics['incidents.ndcg@' + r.setup.kIncidents]) }}</td>
                    <td class="r">{{ c.answer ? value('', c.metrics['answer.stepCoverage']) : '–' }}</td>
                    <td class="r judge">{{ c.answer?.judgeScore ?? '–' }}</td>
                  </tr>
                  @if (openCase() === c.id) {
                    <tr>
                      <td colspan="8">
                        <div class="detail">
                          @if (c.answer; as a) {
                            <pre>{{ a.text || '(empty answer)' }}</pre>
                            <div class="chips">
                              @for (s of a.stepsFound; track s) { <span class="tag ok">has: {{ s }}</span> }
                              @for (s of a.stepsMissing; track s) { <span class="tag warn">missing: {{ s }}</span> }
                              @for (s of a.forbiddenFound; track s) { <span class="tag bad">outdated step: {{ s }}</span> }
                              @for (s of a.unknownCitations; track s) { <span class="tag bad">made-up citation: {{ s }}</span> }
                              @if (a.abstained) { <span class="tag plain">handed off to a person</span> }
                            </div>
                            @if (a.judgeReason) {
                              <div class="small"><b>Judge{{ a.judgeScore ? ' (' + a.judgeScore + '/5)' : '' }}:</b> {{ a.judgeReason }}</div>
                            }
                          } @else {
                            <p class="muted small">No answer was generated in this run.</p>
                          }
                          @for (w of c.warnings; track w) { <div class="notice warn small">{{ w }}</div> }
                        </div>
                      </td>
                    </tr>
                  }
                }
              </tbody>
            </table>
          </div>
        </section>
      } @else if (!running() && loaded()) {
        <div class="card empty">
          <h2>No evaluation yet</h2>
          <p>Run one to see how retrieval, context and answers score, and what each stage contributes.</p>
        </div>
      }
    </div>
  `,
})
export class EvalPage implements OnDestroy {
  private readonly api = inject(Api);
  private readonly store = inject(StatusStore);
  readonly groups = GROUPS;

  readonly status = signal<EvalStatus | null>(null);
  readonly reports = signal<string[]>([]);
  readonly report = signal<EvalReport | null>(null);
  readonly error = signal<string | null>(null);
  readonly loaded = signal(false);
  readonly starting = signal(false);
  readonly openCase = signal<string | null>(null);
  readonly caseCount = signal(0);

  readonly ablations = signal(true);
  readonly answers = signal(true);
  readonly judge = signal(true);
  readonly answerAblations = signal(false);
  readonly judgeModel = signal('');
  readonly allMetrics = signal(false);

  readonly running = computed(() => this.status()?.running ?? false);
  readonly models = computed(() => (this.store.status()?.ollama.models ?? []).filter((m) => !m.includes('embed')));
  readonly rerankerInstalled = computed(() => this.store.status()?.reranker.installed ?? true);

  readonly ablationKeys = computed(() => {
    const r = this.report();
    if (!r) return [];
    const keys = Object.keys(r.baseline.metrics).filter((k) => k !== 'context.chars');
    return this.allMetrics() ? keys : keys.filter((k) => KEY_METRICS.some((m) => k.startsWith(m)));
  });

  /** A rough guide from the last run's timing, or from typical numbers on a laptop. */
  readonly estimate = computed(() => {
    const n = this.caseCount() || 26;
    const variants = this.ablations() ? 8 : 0;
    let secs = n * (1 + variants) * 0.6 + 15;
    if (this.answers()) secs += n * (this.answerAblations() ? 1 + variants : 1) * (this.judge() ? 11 : 8);
    return `About ${Math.max(1, Math.round(secs / 60))} min with a 3B model.`;
  });

  private timer: ReturnType<typeof setInterval> | null = null;

  constructor() {
    void this.refresh(true);
    void this.api.goldenSet().then((g) => this.caseCount.set(g.cases.length)).catch(() => undefined);
  }

  ngOnDestroy() {
    this.stopPolling();
  }

  async refresh(loadLatest = false) {
    try {
      const { status, reports } = await this.api.evalStatus();
      const wasRunning = this.running();
      this.status.set(status);
      this.reports.set(reports);
      if (status.running) {
        this.startPolling();
      } else {
        this.stopPolling();
      }
      if ((loadLatest || (wasRunning && !status.running)) && reports.length) {
        await this.open(status.reportId ?? reports[0]);
      }
      this.error.set(null);
    } catch (err) {
      this.error.set(errorMessage(err));
    } finally {
      this.loaded.set(true);
    }
  }

  async open(id: string) {
    try {
      this.report.set(await this.api.evalReport(id));
      this.openCase.set(null);
    } catch (err) {
      this.error.set(errorMessage(err));
    }
  }

  async start() {
    this.starting.set(true);
    try {
      this.status.set(await this.api.startEval({
        ablations: this.ablations(),
        answers: this.answers(),
        judge: this.answers() && this.judge(),
        answerAblations: this.answers() && this.ablations() && this.answerAblations(),
        judgeModel: this.judgeModel(),
      }));
      this.error.set(null);
      this.startPolling();
    } catch (err) {
      this.error.set(errorMessage(err));
    } finally {
      this.starting.set(false);
    }
  }

  async cancel() {
    try {
      this.status.set(await this.api.cancelEval());
    } catch (err) {
      this.error.set(errorMessage(err));
    }
  }

  private startPolling() {
    if (!this.timer) this.timer = setInterval(() => void this.refresh(), 2000);
  }

  private stopPolling() {
    if (this.timer) {
      clearInterval(this.timer);
      this.timer = null;
    }
  }

  toggle(id: string) {
    this.openCase.set(this.openCase() === id ? null : id);
  }

  metricsIn(v: EvalVariant, prefix: string) {
    return Object.keys(v.metrics).filter((k) => k.startsWith(prefix));
  }

  stageList(r: EvalReport) {
    return Object.entries(r.setup.stages);
  }

  stageName(s: string) {
    return ({ articlePriority: 'article priority' } as Record<string, string>)[s] ?? s;
  }

  /** "incidents.ndcg@5" → "nDCG@5"; the group heading already says which source. */
  short(k: string) {
    const name = k.slice(k.indexOf('.') + 1);
    const nice: Record<string, string> = {
      'hit@1': 'Hit@1', mrr: 'MRR', currentFirst: 'Current first', unusableLeak: 'Unusable leak', accuracy: 'Accuracy',
      recall: 'Recall', precision: 'Precision', outdated: 'Outdated in prompt', chars: 'Characters',
      citationValid: 'Citations valid', citationRelevant: 'Citations relevant', citesOutdated: 'Cites outdated',
      stepCoverage: 'Step coverage', forbidden: 'Outdated steps', abstention: 'Hand-off correct', judge: 'Judge (1–5)',
      leak: k.startsWith('access.') ? 'Restricted leak' : 'PII leak',
    };
    const label = nice[name] ?? name.replace(/^ndcg/, 'nDCG').replace(/^recall/, 'Recall').replace(/^stale/, 'Stale');
    return label;
  }

  /** Column headings name the source too, since incident and article nDCG sit side by side. */
  col(k: string) {
    const group = ({ incidents: 'Incidents', articles: 'Articles', coverage: 'Coverage', context: 'Prompt', answer: 'Answer', privacy: 'Privacy', access: 'Access' } as Record<string, string>)[k.split('.')[0]] ?? '';
    return `${group} ${this.short(k).toLowerCase().replace('ndcg', 'nDCG').replace('mrr', 'MRR')}`;
  }

  value(k: string, v: number | null | undefined) {
    if (v === null || v === undefined) return '–';
    if (k === 'context.chars') return Math.round(v).toLocaleString();
    if (k === 'answer.judge') return v.toFixed(2);
    return v.toFixed(3);
  }

  delta(k: string, d: number | null | undefined) {
    if (d === null || d === undefined) return '–';
    if (Math.abs(d) < 0.0005) return '0';
    return (d > 0 ? '+' : '') + (k === 'context.chars' ? Math.round(d).toString() : d.toFixed(3));
  }

  tone(k: string, d: number | null | undefined) {
    if (d === null || d === undefined || Math.abs(d) < 0.0005) return 'num zero';
    return 'num ' + ((lowerIsBetter(k) ? d < 0 : d > 0) ? 'up' : 'down');
  }

  srcClass(x: EvalRanked) {
    return 'src ' + (x.grade >= 2 ? 'g2' : x.grade === 1 ? 'g1' : x.outdated ? 'old' : 'none');
  }

  contextClass(c: EvalCase, n: string) {
    const x = [...c.incidents, ...c.articles].find((s) => s.number === n);
    return x ? this.srcClass(x) : 'src none';
  }

  /** Report ids are UTC timestamps like 20261126-233754. */
  label(id: string) {
    const m = /^(\d{4})(\d{2})(\d{2})-(\d{2})(\d{2})(\d{2})$/.exec(id);
    if (!m) return id;
    return new Date(Date.UTC(+m[1], +m[2] - 1, +m[3], +m[4], +m[5], +m[6])).toLocaleString(undefined, {
      month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit',
    });
  }

  seconds(ms: number) {
    const s = Math.round(ms / 1000);
    return s < 90 ? `${s} s` : `${Math.floor(s / 60)} min ${s % 60} s`;
  }
}
