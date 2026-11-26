import { Component, OnDestroy, computed, effect, inject, input, signal, untracked } from '@angular/core';
import { DatePipe, DecimalPipe, JsonPipe } from '@angular/common';
import { RouterLink } from '@angular/router';
import { AgentTrace, Api, TraceEntry, TraceKind, errorMessage } from './api';

const KIND_LABELS: Record<TraceKind, string> = {
  LLM: 'Model call',
  SEARCH: 'RAG search',
  DECISION: 'Decision',
  ACTION: 'Action',
  NOTE: 'Note',
};

/**
 * The AI specialist's execution trace, for support staff: every step it took, in order, with what went in and what
 * came out. Model calls show the exact prompt and raw reply; searches show every query, stage and scored result.
 */
@Component({
  selector: 'app-trace-panel',
  imports: [DatePipe, DecimalPipe, JsonPipe, RouterLink],
  styles: [`
    .trace-totals { display: flex; gap: 10px; align-items: center; flex-wrap: wrap; margin-bottom: 12px; }
    .totals { display: flex; gap: 16px; flex-wrap: wrap; font-size: 13px; color: var(--muted); }
    .totals b { color: var(--ink); font-variant-numeric: tabular-nums; }
    .stage-head { margin: 18px 0 6px; font-size: 11px; font-weight: 700; letter-spacing: 0.05em; text-transform: uppercase; color: var(--muted);
                  display: flex; align-items: center; gap: 8px; }
    .stage-head::after { content: ''; flex: 1; border-top: 1px solid var(--line); }
    .entry { border: 1px solid var(--line); border-radius: 6px; margin-bottom: 6px; background: var(--surface); }
    .entry > button { all: unset; box-sizing: border-box; width: 100%; cursor: pointer; display: grid;
                      grid-template-columns: 34px 92px minmax(0, 1fr) auto; gap: 10px; align-items: baseline; padding: 8px 10px; }
    .entry > button:focus-visible { outline: 2px solid var(--accent); outline-offset: -2px; border-radius: 6px; }
    .seq { color: var(--muted); font-size: 12px; font-variant-numeric: tabular-nums; }
    .kind { font-size: 11px; font-weight: 650; border-radius: 8px; padding: 1px 7px; justify-self: start; border: 1px solid var(--line); color: var(--muted); }
    .kind.LLM { border-color: var(--accent); color: var(--accent); }
    .kind.SEARCH { background: var(--accent-soft); border-color: transparent; color: var(--ink); }
    .kind.ACTION { border-color: var(--ok); color: var(--ok); }
    .kind.DECISION { border-color: var(--warn-ink); color: var(--warn-ink); }
    .title b { font-weight: 600; }
    .title .sum { display: block; color: var(--muted); font-size: 12.5px; margin-top: 2px; overflow-wrap: anywhere; }
    .meta { color: var(--muted); font-size: 12px; font-variant-numeric: tabular-nums; white-space: nowrap; }
    .body { border-top: 1px solid var(--line); padding: 10px 12px 12px; font-size: 13px; }
    .body h4 { margin: 12px 0 4px; font-size: 12px; color: var(--muted); text-transform: uppercase; letter-spacing: 0.04em; }
    .body h4:first-child { margin-top: 0; }
    pre.block { white-space: pre-wrap; overflow-wrap: anywhere; font: 12px/1.45 var(--mono); background: var(--surface-2);
                border-radius: 6px; padding: 8px 10px; margin: 0; max-height: 420px; overflow: auto; }
    .scroll { overflow-x: auto; max-width: 100%; }
    table.t { width: 100%; font-size: 12.5px; border-collapse: collapse; }
    table.t td { white-space: normal; }
    table.t td.n { white-space: nowrap; }
    table.t .wrap { overflow-wrap: anywhere; max-width: 560px; }
    table.t th, table.t td { text-align: left; padding: 3px 6px; border-bottom: 1px solid var(--line); vertical-align: top; }
    table.t td.n, table.t th.n { text-align: right; font-variant-numeric: tabular-nums; }
    .chips { display: flex; flex-wrap: wrap; gap: 6px; }
    .q { border: 1px solid var(--line); border-radius: 12px; padding: 1px 9px; font-size: 12.5px; }
    .q.extra { border-color: var(--accent); }
    .q .lbl { color: var(--muted); font-size: 11px; margin-right: 4px; }
    .ok { color: var(--ok); } .bad { color: var(--bad-ink); }
    .kv { display: grid; grid-template-columns: 150px 1fr; gap: 2px 10px; }
    .kv dt { color: var(--muted); } .kv dd { margin: 0; overflow-wrap: anywhere; }
    .in { font-size: 11px; border-radius: 8px; padding: 0 6px; background: var(--accent-soft); white-space: nowrap; }
    .out { font-size: 11px; color: var(--muted); white-space: nowrap; }
  `],
  template: `
    <section class="card">
      <div class="card-head">
        <h2>Execution trace</h2>
        <div class="row">
          @if (traces().length > 1) {
            <select #rs aria-label="Run" (change)="selected.set(+rs.value)">
              @for (t of traces(); track t.runId; let i = $index) {
                <option [value]="i" [selected]="selected() === i">
                  Run {{ traces().length - i }} · {{ t.startedAt | date: 'MMM d, HH:mm:ss' }}{{ t.trigger ? ' · ' + t.trigger : '' }}
                </option>
              }
            </select>
          }
          <button type="button" class="link" (click)="expandAll()">Expand all</button>
          <button type="button" class="link" (click)="collapseAll()">Collapse all</button>
          <button type="button" class="link" [disabled]="!trace()" (click)="download()">Download JSON</button>
          <button type="button" class="link" (click)="load()">Refresh</button>
        </div>
      </div>
      <p class="muted small">Every step the AI specialist took, with its input and output. Model calls show the exact prompt and
        the raw reply. Searches show each query, pipeline stage and scored result. Visible to support staff only.</p>

      @if (error(); as e) {
        <div class="notice bad" role="alert">{{ e }}</div>
      }

      @if (trace(); as tr) {
        <div class="trace-totals">
          <div class="totals">
            <span><b>{{ tr.entries.length }}</b> steps</span>
            <span><b>{{ counts().llm }}</b> model calls, <b>{{ (counts().llmMillis / 1000) | number: '1.1-1' }} s</b></span>
            <span><b>{{ counts().search }}</b> searches, <b>{{ (counts().searchMillis / 1000) | number: '1.1-1' }} s</b></span>
            <span><b>{{ counts().chars | number }}</b> prompt chars</span>
            <span>started {{ tr.startedAt | date: 'medium' }}</span>
          </div>
        </div>

        @for (e of tr.entries; track e.seq; let i = $index) {
          @if (i === 0 || tr.entries[i - 1].stage !== e.stage) {
            <div class="stage-head">{{ e.stage }}</div>
          }
          <div class="entry">
            <button type="button" (click)="toggle(e.seq)" [attr.aria-expanded]="open().has(e.seq)">
              <span class="seq">#{{ e.seq }}</span>
              <span class="kind" [class]="'kind ' + e.kind">{{ kindLabels[e.kind] }}</span>
              <span class="title"><b>{{ e.title }}</b>@if (e.summary) {<span class="sum">{{ e.summary }}</span>}</span>
              <span class="meta">{{ e.millis ? (e.millis / 1000 | number: '1.1-2') + ' s · ' : '' }}{{ e.at | date: 'HH:mm:ss' }}</span>
            </button>

            @if (open().has(e.seq)) {
              <div class="body">
                @switch (e.kind) {
                  @case ('LLM') {
                    <dl class="kv">
                      <dt>Model</dt><dd>{{ e.data['model'] }}</dd>
                      <dt>Token limit</dt><dd>{{ e.data['maxTokens'] }}</dd>
                      <dt>Size</dt><dd>{{ e.data['promptChars'] | number }} chars in, {{ e.data['responseChars'] | number }} chars out</dd>
                    </dl>
                    @if (e.data['error']) {
                      <div class="notice bad" style="margin-top: 8px">{{ e.data['error'] }}</div>
                    }
                    <h4>System prompt</h4>
                    <pre class="block">{{ e.data['system'] }}</pre>
                    <h4>Prompt</h4>
                    <pre class="block">{{ e.data['prompt'] }}</pre>
                    <h4>Response</h4>
                    <pre class="block">{{ pretty(e.data['response']) }}</pre>
                  }
                  @case ('SEARCH') {
                    <h4>Input</h4>
                    <dl class="kv">
                      <dt>Short description</dt><dd>{{ e.data['input'].shortDescription }}</dd>
                      <dt>Description</dt><dd>{{ e.data['input'].description || '–' }}</dd>
                      <dt>Category · product · location</dt><dd>{{ e.data['input'].category || '–' }} · {{ e.data['input'].product || '–' }} · {{ e.data['input'].location || '–' }}</dd>
                      <dt>Excluded</dt><dd>{{ e.data['input'].excludeNumber || '–' }} (the ticket itself)</dd>
                    </dl>
                    <h4>Queries ({{ e.data['queries'].length }})</h4>
                    <div class="chips">
                      @for (q of e.data['queries']; track $index; let qi = $index) {
                        <span class="q" [class.extra]="isExtra(e, q)"><span class="lbl">{{ queryLabel(e, q, qi) }}</span>{{ qi === 0 ? short(q) : q }}</span>
                      }
                    </div>
                    @if (e.data['expansions'].length) {
                      <h4>Expansion terms</h4>
                      <div class="chips">@for (x of e.data['expansions']; track x) {<span class="q">{{ x }}</span>}</div>
                    }
                    <h4>Pipeline</h4>
                    <div class="scroll"><table class="t">
                      <thead><tr><th>Stage</th><th class="n">Results</th><th class="n">ms</th><th>Detail</th></tr></thead>
                      <tbody>
                        @for (st of e.data['stages']; track $index) {
                          <tr><td>{{ st.name }}</td><td class="n">{{ st.results }}</td><td class="n">{{ st.millis }}</td><td><div class="wrap">{{ st.detail }}</div></td></tr>
                        }
                      </tbody>
                    </table></div>
                    <p class="small" style="margin: 6px 0 0">
                      Coverage:
                      @if (e.data['coverage'].covered) {
                        <span class="ok">{{ e.data['coverage'].bestArticle }} covers it</span>
                      } @else {
                        <span class="bad">no article covers it</span>
                      }
                      (best {{ e.data['coverage'].bestRelevance === null ? '–' : (e.data['coverage'].bestRelevance | number: '1.2-2') }}, needs {{ e.data['coverage'].threshold }})
                      · reranker {{ e.data['scoring'].rerank ? 'on' : 'off' }} · recency {{ e.data['scoring'].recency ? 'half-life ' + e.data['scoring'].halfLifeDays + ' d, weight ' + e.data['scoring'].weight : 'off' }}
                      · metadata {{ e.data['scoring'].metadataMode }}
                    </p>
                    @for (w of e.data['warnings']; track w) {
                      <div class="notice warn" style="margin-top: 6px">{{ w }}</div>
                    }

                    <h4>Knowledge articles ({{ e.data['articles'].length }})</h4>
                    @if (e.data['articles'].length) {
                      <div class="scroll"><table class="t">
                        <thead><tr><th class="n">#</th><th>Article</th><th class="n">BM25</th><th class="n">Vector</th><th class="n">Rerank</th><th class="n">Relevance</th><th class="n">Recency</th><th class="n">Score</th><th></th></tr></thead>
                        <tbody>
                          @for (a of e.data['articles']; track a.number) {
                            <tr>
                              <td class="n">{{ a.rank }}</td>
                              <td><a [routerLink]="['/kb', a.number]">{{ a.number }}</a> {{ a.title }}</td>
                              <td class="n">{{ a.keywordRank ?? '–' }}</td>
                              <td class="n">{{ a.vectorRank ?? '–' }}</td>
                              <td class="n">{{ a.rerankScore ?? '–' }}</td>
                              <td class="n">{{ a.relevance | number: '1.3-3' }}</td>
                              <td class="n">{{ a.recency | number: '1.2-2' }}</td>
                              <td class="n"><b>{{ a.score | number: '1.3-3' }}</b></td>
                              <td>@if (a.inContext) {<span class="in">in context</span>} @else {<span class="out">not used</span>}</td>
                            </tr>
                          }
                        </tbody>
                      </table></div>
                    } @else {
                      <p class="muted small">None.</p>
                    }

                    <h4>Past incidents ({{ e.data['incidents'].length }})</h4>
                    @if (e.data['incidents'].length) {
                      <div class="scroll"><table class="t">
                        <thead><tr><th class="n">#</th><th>Incident</th><th class="n">Age</th><th class="n">BM25</th><th class="n">Vector</th><th class="n">Rerank</th><th class="n">Relevance</th><th class="n">Recency</th><th class="n">Score</th><th></th></tr></thead>
                        <tbody>
                          @for (h of e.data['incidents']; track h.number) {
                            <tr>
                              <td class="n" [title]="'By relevance alone: #' + h.relevanceRank">{{ h.rank }}{{ h.relevanceRank !== h.rank ? (h.relevanceRank > h.rank ? ' ↑' : ' ↓') : '' }}</td>
                              <td><a [routerLink]="['/tickets', h.number]">{{ h.number }}</a> {{ h.shortDescription }}</td>
                              <td class="n">{{ h.ageDays | number: '1.0-0' }} d</td>
                              <td class="n">{{ h.keywordRank ?? '–' }}</td>
                              <td class="n">{{ h.vectorRank ?? '–' }}</td>
                              <td class="n">{{ h.rerankScore ?? '–' }}</td>
                              <td class="n">{{ h.relevance | number: '1.3-3' }}</td>
                              <td class="n">{{ h.recency | number: '1.2-2' }}</td>
                              <td class="n"><b>{{ h.score | number: '1.3-3' }}</b></td>
                              <td>
                                @if (h.inContext) { <span class="in">in context</span> }
                                @else if (h.supersededBy) { <span class="out">superseded by {{ h.supersededBy }}</span> }
                                @else if (h.sameFixAs) { <span class="out">same fix as {{ h.sameFixAs }}</span> }
                                @else if (h.heldBack) { <span class="out">held back</span> }
                                @else { <span class="out">not used</span> }
                              </td>
                            </tr>
                          }
                        </tbody>
                      </table></div>
                    } @else {
                      <p class="muted small">None.</p>
                    }

                    <h4>Context sent to the model ({{ e.data['context'].chars | number }} chars{{ e.data['context'].charsBefore ? ', ' + (e.data['context'].charsBefore | number) + ' before compression' : '' }})</h4>
                    <pre class="block">Ticket:
{{ e.data['context'].ticket }}

Knowledge articles:
{{ e.data['context'].articles }}

Past incidents:
{{ e.data['context'].incidents }}</pre>
                  }
                  @default {
                    @if (e.data['critique']; as c) {
                      <p><b>Score {{ c.score }}/5</b> · evidence allows {{ c.evidenceCap }} · model said {{ c.llmScore ?? '–' }}</p>
                      <ul class="checks" style="padding-left: 18px; margin: 4px 0">
                        @for (s of c.signals; track $index) {
                          <li><span [class.ok]="s.ok" [class.bad]="!s.ok">{{ s.ok ? '✓' : '✗' }}</span> {{ s.name }}: {{ s.detail }}{{ !s.ok && s.cap ? ' (caps at ' + s.cap + ')' : '' }}</li>
                        }
                      </ul>
                      @if (c.issues.length) { <h4>Issues</h4><ul>@for (x of c.issues; track $index) {<li>{{ x }}</li>}</ul> }
                      @if (c.strengths.length) { <h4>Strengths</h4><ul>@for (x of c.strengths; track $index) {<li>{{ x }}</li>}</ul> }
                      @if (c.gaps?.length) { <h4>Gaps</h4><ul>@for (x of c.gaps; track $index) {<li>{{ x }}</li>}</ul> }
                      @if (c.searchFor?.length) { <h4>Suggested searches</h4><div class="chips">@for (x of c.searchFor; track $index) {<span class="q">{{ x }}</span>}</div> }
                    } @else if (e.data['plan']; as plan) {
                      <dl class="kv">
                        <dt>Interpretation</dt><dd>{{ plan.interpretation || '–' }}</dd>
                        <dt>Summary</dt><dd>{{ plan.summary || '–' }}</dd>
                        <dt>Question</dt><dd>{{ plan.question || '–' }}</dd>
                        <dt>Source</dt><dd>{{ plan.source }}{{ plan.unknownCites?.length ? ' · unknown citations: ' + plan.unknownCites.join(', ') : '' }}</dd>
                      </dl>
                      <h4>Steps</h4>
                      <ol style="margin: 0; padding-left: 20px">
                        @for (s of plan.steps; track $index) {
                          <li>[{{ s.type.toLowerCase() }}{{ s.action ? ' ' + s.action : '' }}] {{ s.text }} <span class="muted">{{ s.cites.join(', ') }}</span></li>
                        } @empty { <li class="muted">No steps</li> }
                      </ol>
                      @if (e.data['feedbackFromCritic']?.length) {
                        <h4>Feedback it was given</h4>
                        <ul>@for (x of e.data['feedbackFromCritic']; track $index) {<li>{{ x }}</li>}</ul>
                      }
                    } @else if (e.data['checks']; as checks) {
                      <p><b>{{ e.data['outcome'] }}</b> · score {{ e.data['score'] }} · target {{ e.data['target'] }}</p>
                      <ul style="padding-left: 18px; margin: 4px 0">
                        @for (ck of checks; track ck.name) {
                          <li><span [class.ok]="ck.ok" [class.bad]="!ck.ok">{{ ck.ok ? '✓' : '✗' }}</span> {{ ck.name }}: {{ ck.detail }}</li>
                        }
                      </ul>
                    } @else if (e.data['text']) {
                      <pre class="block">{{ e.data['text'] }}</pre>
                    }
                    <details style="margin-top: 8px">
                      <summary class="muted small">Raw data</summary>
                      <pre class="block">{{ e.data | json }}</pre>
                    </details>
                  }
                }
              </div>
            }
          </div>
        }
      } @else if (!error()) {
        <p class="muted">{{ loaded() ? 'The AI specialist hasn\\'t worked on this ticket yet.' : 'Loading…' }}</p>
      }
    </section>
  `,
})
export class TracePanel implements OnDestroy {
  private readonly api = inject(Api);
  readonly number = input.required<string>();
  /** Bumped by the page when the run changes, to refresh straight away. */
  readonly refresh = input(0);

  readonly kindLabels = KIND_LABELS;
  readonly traces = signal<AgentTrace[]>([]);
  readonly selected = signal(0);
  readonly open = signal(new Set<number>());
  readonly loaded = signal(false);
  readonly error = signal<string | null>(null);
  readonly trace = computed(() => this.traces()[this.selected()] ?? null);
  readonly counts = computed(() => {
    const es = this.trace()?.entries ?? [];
    const llm = es.filter((e) => e.kind === 'LLM');
    const search = es.filter((e) => e.kind === 'SEARCH');
    return {
      llm: llm.length,
      llmMillis: llm.reduce((s, e) => s + e.millis, 0),
      search: search.length,
      searchMillis: search.reduce((s, e) => s + e.millis, 0),
      chars: llm.reduce((s, e) => s + (e.data['promptChars'] ?? 0), 0),
    };
  });
  private timer: ReturnType<typeof setInterval> = setInterval(() => void this.load(true), 4000);
  private lastSize = -1;

  constructor() {
    effect(() => {
      this.number();
      this.refresh();
      untracked(() => void this.load());
    });
  }

  ngOnDestroy() {
    clearInterval(this.timer);
  }

  /** While polling, only re-render when the trace grew, so open entries and scroll position stay put. */
  async load(quiet = false) {
    try {
      const t = await this.api.agentTrace(this.number());
      const size = t.reduce((s, x) => s + x.entries.length, 0) + t.length * 1000;
      if (!quiet || size !== this.lastSize) {
        const runsBefore = this.traces().length;
        this.traces.set(t);
        if (t.length !== runsBefore) this.selected.set(0);
      }
      this.lastSize = size;
      this.loaded.set(true);
      if (!quiet) this.error.set(null);
    } catch (err) {
      if (!quiet) this.error.set(errorMessage(err));
    }
  }

  toggle(seq: number) {
    const s = new Set(this.open());
    if (s.has(seq)) s.delete(seq);
    else s.add(seq);
    this.open.set(s);
  }

  collapseAll() {
    this.open.set(new Set());
  }

  expandAll() {
    this.open.set(new Set((this.trace()?.entries ?? []).map((e) => e.seq)));
  }

  isExtra(e: TraceEntry, q: string) {
    return (e.data['input']?.extraQueries ?? []).includes(q);
  }

  queryLabel(e: TraceEntry, q: string, i: number) {
    if (i === 0) return 'ticket';
    return this.isExtra(e, q) ? 'research' : 'rewrite';
  }

  short(q: string) {
    return q.length > 140 ? q.slice(0, 140) + '…' : q;
  }

  /** Model replies are JSON, so indent them when they parse. */
  pretty(v: unknown) {
    if (typeof v !== 'string') return v ?? '(no reply)';
    try {
      return JSON.stringify(JSON.parse(v), null, 2);
    } catch {
      return v;
    }
  }

  download() {
    const t = this.trace();
    if (!t) return;
    const blob = new Blob([JSON.stringify(t, null, 2)], { type: 'application/json' });
    const a = document.createElement('a');
    a.href = URL.createObjectURL(blob);
    a.download = `${t.ticket}-trace-${t.startedAt.slice(0, 19).replace(/[:T]/g, '-')}.json`;
    a.click();
    URL.revokeObjectURL(a.href);
  }

}
