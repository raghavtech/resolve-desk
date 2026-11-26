import { Component, OnDestroy, computed, inject, signal } from '@angular/core';
import { DatePipe, DecimalPipe, PercentPipe } from '@angular/common';
import { RouterLink } from '@angular/router';
import { Api, Dashboard, PRIORITY_LABELS, Priority, RUN_STATUS_LABELS, RunStatus, errorMessage } from './api';

interface Tip {
  x: number;
  y: number;
  title: string;
  rows: { label: string; value: string; swatch?: string }[];
}

const W = 640;
const H = 220;
const PAD = { l: 34, r: 74, t: 12, b: 26 };

/** Service desk overview: ticket states, flow over time, and how the AI specialist is doing. */
@Component({
  selector: 'app-dashboard-page',
  imports: [DatePipe, DecimalPipe, PercentPipe, RouterLink],
  styles: [`
    :host {
      --series-1: #257de0; --series-2: #f47230; --series-3: #00b894;
      --grid: #ecebe7; --axis: #8a908e;
    }
    @media (prefers-color-scheme: dark) {
      :host { --series-1: #338ced; --series-2: #e76624; --series-3: #00a888; --grid: #2a2f2d; --axis: #7f8784; }
    }
    .tiles { display: grid; grid-template-columns: repeat(auto-fit, minmax(150px, 1fr)); gap: 12px; margin-bottom: 16px; }
    .tile { background: var(--surface); border: 1px solid var(--line); border-radius: var(--radius); padding: 14px 16px; text-decoration: none; color: var(--ink); }
    a.tile:hover { border-color: var(--accent); }
    .tile .k { color: var(--muted); font-size: 13px; display: flex; align-items: center; gap: 6px; }
    .tile .v { font-size: 30px; font-weight: 650; font-variant-numeric: tabular-nums; margin-top: 4px; }
    .tile .s { color: var(--muted); font-size: 12px; margin-top: 2px; }
    .sw { width: 10px; height: 10px; border-radius: 3px; display: inline-block; flex: none; }
    .grid2 { display: grid; grid-template-columns: minmax(0, 3fr) minmax(0, 2fr); gap: 16px; }
    @media (max-width: 960px) { .grid2 { grid-template-columns: 1fr; } }
    .chart { position: relative; }
    .chart svg { width: 100%; height: auto; display: block; overflow: visible; }
    .chart text { font-size: 11px; fill: var(--muted); font-variant-numeric: tabular-nums; }
    .chart .lbl { fill: var(--ink); font-size: 12px; }
    .legend { display: flex; gap: 14px; flex-wrap: wrap; font-size: 13px; color: var(--ink); margin: 2px 0 8px; }
    .legend span { display: inline-flex; align-items: center; gap: 6px; }
    .tip { position: absolute; pointer-events: none; background: var(--surface); border: 1px solid var(--line); border-radius: 6px;
           padding: 6px 9px; font-size: 12px; box-shadow: 0 4px 14px rgb(0 0 0 / 0.12); white-space: nowrap; z-index: 2; transform: translate(-50%, calc(-100% - 10px)); }
    .tip b { display: block; margin-bottom: 3px; }
    .tip div { display: flex; align-items: center; gap: 6px; justify-content: space-between; }
    .tip .num { margin-left: 12px; }
    .bars { display: grid; gap: 8px; }
    .bar-row { display: grid; grid-template-columns: 120px 1fr 44px; align-items: center; gap: 10px; font-size: 13px; }
    .bar-track { display: flex; gap: 2px; height: 18px; }
    .bar-track span { display: block; height: 100%; min-width: 0; }
    .bar-track span:first-child { border-radius: 4px 0 0 4px; }
    .bar-track span:last-child { border-radius: 0 4px 4px 0; }
    .bar-track span:only-child { border-radius: 4px; }
    .bar-row .num { text-align: right; color: var(--muted); }
    .runs { list-style: none; margin: 0; padding: 0; }
    .runs li { display: grid; grid-template-columns: 96px 1fr auto; gap: 10px; padding: 7px 0; border-top: 1px solid var(--line); font-size: 13px; align-items: baseline; }
    .runs li:first-child { border-top: 0; }
    .score-pill { font-variant-numeric: tabular-nums; border: 1px solid var(--line); border-radius: 10px; padding: 0 7px; font-size: 12px; }
    details.table-view { margin-top: 8px; font-size: 13px; }
    details.table-view table { margin-top: 6px; }
    .ai-head { display: flex; align-items: baseline; justify-content: space-between; gap: 12px; flex-wrap: wrap; }
  `],
  template: `
    <div class="page wide">
      <div class="card-head">
        <div>
          <h1>Service desk dashboard</h1>
          <p class="muted lead">All IT, HR and customer service tickets. Updates every 15 seconds.</p>
        </div>
        <div class="row">
          <select #rng aria-label="Time range" (change)="days.set(+rng.value); load()">
            <option value="14">Last 14 days</option>
            <option value="30">Last 30 days</option>
            <option value="90">Last 90 days</option>
          </select>
        </div>
      </div>

      @if (error(); as e) {
        <div class="notice bad" role="alert">{{ e }}</div>
      }

      @if (data(); as d) {
        <div class="tiles">
          <a class="tile" routerLink="/tickets" [queryParams]="{ state: 'NEW' }">
            <div class="k"><span class="sw" style="background: var(--series-1)"></span>New</div>
            <div class="v">{{ d.counts.NEW }}</div>
            <div class="s">Waiting to be picked up</div>
          </a>
          <a class="tile" routerLink="/tickets" [queryParams]="{ state: 'IN_PROGRESS' }">
            <div class="k"><span class="sw" style="background: var(--series-2)"></span>In progress</div>
            <div class="v">{{ d.counts.IN_PROGRESS }}</div>
            <div class="s">{{ aiWorking() }} with the AI specialist</div>
          </a>
          <a class="tile" routerLink="/tickets" [queryParams]="{ state: 'RESOLVED' }">
            <div class="k"><span class="sw" style="background: var(--series-3)"></span>Resolved</div>
            <div class="v">{{ d.counts.DONE }}</div>
            <div class="s">{{ d.counts.RESOLVED }} resolved, {{ d.counts.CLOSED }} closed</div>
          </a>
          <div class="tile">
            <div class="k">Resolved by AI</div>
            <div class="v">{{ d.ai.resolvedByAi }}</div>
            <div class="s">{{ d.ai.resolutionRate === null ? 'No finished AI runs yet' : (d.ai.resolutionRate | percent) + ' of the tickets it finished' }}</div>
          </div>
        </div>

        <div class="grid2">
          <section class="card">
            <h2>Opened and resolved per day</h2>
            <div class="legend">
              <span><span class="sw" style="background: var(--series-1)"></span>Opened</span>
              <span><span class="sw" style="background: var(--series-3)"></span>Resolved</span>
            </div>
            <div class="chart" (mouseleave)="tip.set(null); hover.set(null)">
              <svg [attr.viewBox]="'0 0 ' + W + ' ' + H" role="img" [attr.aria-label]="'Tickets opened and resolved per day, last ' + d.daily.length + ' days'">
                @for (t of yTicks(); track t) {
                  <line [attr.x1]="PAD.l" [attr.x2]="W - PAD.r" [attr.y1]="y(t)" [attr.y2]="y(t)" stroke="var(--grid)" />
                  <text [attr.x]="PAD.l - 6" [attr.y]="y(t) + 4" text-anchor="end">{{ t }}</text>
                }
                @for (p of d.daily; track p.date; let i = $index) {
                  @if (i % labelEvery() === 0 || i === d.daily.length - 1) {
                    <text [attr.x]="x(i)" [attr.y]="H - 6" text-anchor="middle">{{ p.date | date: 'MMM d' }}</text>
                  }
                }
                <path [attr.d]="line('opened')" fill="none" stroke="var(--series-1)" stroke-width="2" stroke-linejoin="round" />
                <path [attr.d]="line('resolved')" fill="none" stroke="var(--series-3)" stroke-width="2" stroke-linejoin="round" />
                <text class="lbl" [attr.x]="W - PAD.r + 8" [attr.y]="endY('opened')">Opened {{ last('opened') }}</text>
                <text class="lbl" [attr.x]="W - PAD.r + 8" [attr.y]="endY('resolved')">Resolved {{ last('resolved') }}</text>
                @if (hover() !== null) {
                  <line [attr.x1]="x(hover()!)" [attr.x2]="x(hover()!)" [attr.y1]="PAD.t" [attr.y2]="H - PAD.b" stroke="var(--axis)" stroke-dasharray="3 3" />
                  <circle [attr.cx]="x(hover()!)" [attr.cy]="y(d.daily[hover()!].opened)" r="4.5" fill="var(--series-1)" stroke="var(--surface)" stroke-width="2" />
                  <circle [attr.cx]="x(hover()!)" [attr.cy]="y(d.daily[hover()!].resolved)" r="4.5" fill="var(--series-3)" stroke="var(--surface)" stroke-width="2" />
                }
                @for (p of d.daily; track p.date; let i = $index) {
                  <rect [attr.x]="x(i) - step() / 2" [attr.y]="PAD.t" [attr.width]="step()" [attr.height]="H - PAD.t - PAD.b"
                        fill="transparent" (mouseenter)="dayTip(i, $event)" />
                }
              </svg>
              @if (tipKind() === 'day' && tip(); as t) {
                <div class="tip" [style.left.px]="t.x" [style.top.px]="t.y">
                  <b>{{ t.title }}</b>
                  @for (r of t.rows; track r.label) {
                    <div><span><span class="sw" [style.background]="r.swatch"></span> {{ r.label }}</span><span class="num">{{ r.value }}</span></div>
                  }
                </div>
              }
            </div>
            <details class="table-view">
              <summary>Show as table</summary>
              <div class="table-wrap">
                <table>
                  <thead><tr><th>Day</th><th>Opened</th><th>Resolved</th></tr></thead>
                  <tbody>
                    @for (p of d.daily; track p.date) {
                      <tr><td>{{ p.date | date: 'mediumDate' }}</td><td class="num">{{ p.opened }}</td><td class="num">{{ p.resolved }}</td></tr>
                    }
                  </tbody>
                </table>
              </div>
            </details>
          </section>

          <section class="card">
            <h2>Tickets by category</h2>
            <div class="legend">
              <span><span class="sw" style="background: var(--series-1)"></span>New</span>
              <span><span class="sw" style="background: var(--series-2)"></span>In progress</span>
              <span><span class="sw" style="background: var(--series-3)"></span>Resolved</span>
            </div>
            <div class="bars chart" (mouseleave)="tip.set(null)">
              @for (c of d.byCategory; track c.key) {
                <div class="bar-row">
                  <span>{{ c.label }}</span>
                  <div class="bar-track" (mousemove)="catTip(c, $event)">
                    @if (c.newCount) { <span [style.flex]="c.newCount" style="background: var(--series-1)"></span> }
                    @if (c.inProgress) { <span [style.flex]="c.inProgress" style="background: var(--series-2)"></span> }
                    @if (c.resolved) { <span [style.flex]="c.resolved" style="background: var(--series-3)"></span> }
                    @if (!c.newCount && !c.inProgress && !c.resolved) { <span style="flex: 1; background: var(--grid)"></span> }
                  </div>
                  <span class="num">{{ c.newCount + c.inProgress + c.resolved }}</span>
                </div>
              }
              @if (tip(); as t) {
                @if (tipKind() === 'cat') {
                  <div class="tip" [style.left.px]="t.x" [style.top.px]="t.y">
                    <b>{{ t.title }}</b>
                    @for (r of t.rows; track r.label) {
                      <div><span><span class="sw" [style.background]="r.swatch"></span> {{ r.label }}</span><span class="num">{{ r.value }}</span></div>
                    }
                  </div>
                }
              }
            </div>
            <details class="table-view">
              <summary>Show as table</summary>
              <table>
                <thead><tr><th>Category</th><th>New</th><th>In progress</th><th>Resolved</th></tr></thead>
                <tbody>
                  @for (c of d.byCategory; track c.key) {
                    <tr><td>{{ c.label }}</td><td class="num">{{ c.newCount }}</td><td class="num">{{ c.inProgress }}</td><td class="num">{{ c.resolved }}</td></tr>
                  }
                </tbody>
              </table>
            </details>

            <h2 style="margin-top: 20px">Open tickets by priority</h2>
            <div class="bars">
              @for (p of priorities; track p) {
                <div class="bar-row" [title]="p + ' ' + priorityLabels[p] + ': ' + d.openByPriority[p] + ' open'">
                  <span>{{ p }} {{ priorityLabels[p] }}</span>
                  <div class="bar-track">
                    <span [style.width.%]="pct(d.openByPriority[p], maxPriority())" [style.background]="d.openByPriority[p] ? 'var(--series-1)' : 'transparent'"></span>
                  </div>
                  <span class="num">{{ d.openByPriority[p] }}</span>
                </div>
              }
            </div>
          </section>
        </div>

        <section class="card">
          <div class="ai-head">
            <h2>AI specialist</h2>
            <span class="muted small">Explorer → critic → remediation, run by the resolver. Hands off to the group's people when it can't resolve.</span>
          </div>
          <div class="tiles" style="margin-top: 12px">
            <div class="tile"><div class="k">Tickets worked</div><div class="v">{{ d.ai.tickets }}</div></div>
            <div class="tile"><div class="k">Handed off</div><div class="v">{{ d.ai.byStatus.HANDED_OFF + d.ai.byStatus.FAILED }}</div></div>
            <a class="tile" routerLink="/tickets" [queryParams]="{ assignedTo: 'ai' }">
              <div class="k">Waiting for approval</div><div class="v">{{ d.ai.byStatus.AWAITING_APPROVAL }}</div>
              <div class="s">{{ d.ai.byStatus.AWAITING_REQUESTER }} waiting for the requester</div>
            </a>
            <div class="tile">
              <div class="k">Average critic score</div>
              <div class="v">{{ d.ai.averageScore === null ? '–' : (d.ai.averageScore | number: '1.1-1') }}<span class="muted" style="font-size: 16px"> / 5</span></div>
            </div>
          </div>
          <div class="grid2">
            <div>
              <h3 class="small-title muted">Latest runs</h3>
              @if (d.ai.recent.length) {
                <ul class="runs">
                  @for (r of d.ai.recent; track r.ticket) {
                    <li>
                      <a class="num" [routerLink]="['/tickets', r.ticket]">{{ r.ticket }}</a>
                      <span>{{ r.shortDescription }}<span class="muted"> · {{ statusLabel(r.status) }}{{ r.handedTo ? ' to ' + r.handedTo : '' }}</span></span>
                      <span class="row" style="gap: 6px">
                        @if (r.score !== null) { <span class="score-pill" title="Critic score">{{ r.score }}/5</span> }
                        <span class="muted small">{{ r.at | date: 'MMM d, HH:mm' }}</span>
                      </span>
                    </li>
                  }
                </ul>
              } @else {
                <p class="muted">No runs yet. File a ticket and the AI specialist picks it up.</p>
              }
            </div>
            <div>
              <h3 class="small-title muted">Critic scores</h3>
              <div class="bars">
                @for (s of [5, 4, 3, 2, 1]; track s) {
                  <div class="bar-row" [title]="d.ai.scores[s] + ' plans scored ' + s + '/5'">
                    <span>{{ s }} / 5</span>
                    <div class="bar-track">
                      <span [style.width.%]="pct(d.ai.scores[s], maxScore())" [style.background]="d.ai.scores[s] ? 'var(--series-1)' : 'transparent'"></span>
                    </div>
                    <span class="num">{{ d.ai.scores[s] }}</span>
                  </div>
                }
              </div>
              <h3 class="small-title muted" style="margin-top: 16px">Actions taken and verified</h3>
              @if (actionRows().length) {
                <table>
                  <tbody>
                    @for (a of actionRows(); track a[0]) {
                      <tr><td>{{ a[0] }}</td><td class="num">{{ a[1] }}</td></tr>
                    }
                  </tbody>
                </table>
              } @else {
                <p class="muted small">None yet.</p>
              }
            </div>
          </div>
        </section>

        <div class="grid2">
          <section class="card">
            <h2>Oldest open tickets</h2>
            @if (d.oldestOpen.length) {
              <table>
                <thead><tr><th>Ticket</th><th>Short description</th><th>Group</th><th>Opened</th></tr></thead>
                <tbody>
                  @for (t of d.oldestOpen; track t.number) {
                    <tr>
                      <td><a class="num" [routerLink]="['/tickets', t.number]">{{ t.number }}</a></td>
                      <td class="file-cell">{{ t.shortDescription }}</td>
                      <td>{{ t.assignmentGroup ?? 'Unassigned' }}</td>
                      <td class="num">{{ t.openedAt | date: 'mediumDate' }}</td>
                    </tr>
                  }
                </tbody>
              </table>
            } @else {
              <p class="muted">Nothing open.</p>
            }
          </section>
          <section class="card">
            <h2>Open work by group</h2>
            <table>
              <thead><tr><th>Group</th><th>Open</th></tr></thead>
              <tbody>
                @for (g of groupRows(); track g[0]) {
                  <tr><td>{{ g[0] }}</td><td class="num">{{ g[1] }}</td></tr>
                }
              </tbody>
            </table>
            <h3 class="small-title muted" style="margin-top: 14px">By assignee</h3>
            <table>
              <tbody>
                @for (g of assigneeRows(); track g[0]) {
                  <tr><td>{{ g[0] }}</td><td class="num">{{ g[1] }}</td></tr>
                }
              </tbody>
            </table>
          </section>
        </div>
      } @else if (!error()) {
        <p class="muted">Loading…</p>
      }
    </div>
  `,
})
export class DashboardPage implements OnDestroy {
  private readonly api = inject(Api);
  readonly W = W;
  readonly H = H;
  readonly PAD = PAD;
  readonly priorities: Priority[] = ['P1', 'P2', 'P3', 'P4'];
  readonly priorityLabels = PRIORITY_LABELS;

  readonly data = signal<Dashboard | null>(null);
  readonly error = signal<string | null>(null);
  readonly days = signal(14);
  readonly tip = signal<Tip | null>(null);
  readonly tipKind = signal<'day' | 'cat'>('day');
  readonly hover = signal<number | null>(null);
  private timer = setInterval(() => void this.load(), 15000);

  readonly maxY = computed(() => Math.max(4, ...(this.data()?.daily ?? []).flatMap((d) => [d.opened, d.resolved])));
  readonly yTicks = computed(() => {
    const m = this.maxY();
    const stepV = Math.max(1, Math.ceil(m / 4));
    const out: number[] = [];
    for (let v = 0; v <= m; v += stepV) out.push(v);
    return out;
  });
  readonly step = computed(() => (W - PAD.l - PAD.r) / Math.max(1, (this.data()?.daily.length ?? 1) - 1));
  readonly labelEvery = computed(() => Math.ceil((this.data()?.daily.length ?? 14) / 7));
  readonly maxPriority = computed(() => Math.max(1, ...Object.values(this.data()?.openByPriority ?? {})));
  readonly maxScore = computed(() => Math.max(1, ...Object.values(this.data()?.ai.scores ?? {})));
  readonly actionRows = computed(() => Object.entries(this.data()?.ai.actions ?? {}));
  readonly groupRows = computed(() => Object.entries(this.data()?.openByGroup ?? {}).sort((a, b) => b[1] - a[1]));
  readonly assigneeRows = computed(() => Object.entries(this.data()?.openByAssignee ?? {}).sort((a, b) => b[1] - a[1]));
  readonly aiWorking = computed(() => this.data()?.openByAssignee['AI Specialist'] ?? 0);

  constructor() {
    void this.load();
  }

  ngOnDestroy() {
    clearInterval(this.timer);
  }

  async load() {
    try {
      this.data.set(await this.api.dashboard(this.days()));
      this.error.set(null);
    } catch (err) {
      this.error.set(errorMessage(err));
    }
  }

  x(i: number) {
    return PAD.l + i * this.step();
  }

  y(v: number) {
    return PAD.t + (H - PAD.t - PAD.b) * (1 - v / this.maxY());
  }

  line(key: 'opened' | 'resolved') {
    return (this.data()?.daily ?? []).map((d, i) => `${i ? 'L' : 'M'}${this.x(i).toFixed(1)},${this.y(d[key]).toFixed(1)}`).join('');
  }

  last(key: 'opened' | 'resolved') {
    const d = this.data()?.daily ?? [];
    return d.length ? d[d.length - 1][key] : 0;
  }

  /** End labels, nudged apart when the two lines finish close together. */
  endY(key: 'opened' | 'resolved') {
    const a = this.y(this.last('opened'));
    const b = this.y(this.last('resolved'));
    const gap = 14;
    if (Math.abs(a - b) >= gap) return (key === 'opened' ? a : b) + 4;
    const mid = (a + b) / 2;
    const upper = key === 'opened' ? a <= b : b < a;
    return mid + (upper ? -gap / 2 : gap / 2) + 4;
  }

  dayTip(i: number, e: MouseEvent) {
    const d = this.data()!.daily[i];
    const box = (e.currentTarget as SVGElement).ownerSVGElement!.getBoundingClientRect();
    const scale = box.width / W;
    this.hover.set(i);
    this.tipKind.set('day');
    this.tip.set({
      x: this.x(i) * scale,
      y: Math.min(this.y(d.opened), this.y(d.resolved)) * scale,
      title: new Date(d.date + 'T00:00:00Z').toLocaleDateString(undefined, { month: 'short', day: 'numeric', timeZone: 'UTC' }),
      rows: [
        { label: 'Opened', value: String(d.opened), swatch: 'var(--series-1)' },
        { label: 'Resolved', value: String(d.resolved), swatch: 'var(--series-3)' },
      ],
    });
  }

  catTip(c: Dashboard['byCategory'][number], e: MouseEvent) {
    const host = (e.currentTarget as HTMLElement).closest('.chart')!.getBoundingClientRect();
    this.hover.set(null);
    this.tipKind.set('cat');
    this.tip.set({
      x: e.clientX - host.left,
      y: (e.currentTarget as HTMLElement).getBoundingClientRect().top - host.top,
      title: c.label,
      rows: [
        { label: 'New', value: String(c.newCount), swatch: 'var(--series-1)' },
        { label: 'In progress', value: String(c.inProgress), swatch: 'var(--series-2)' },
        { label: 'Resolved', value: String(c.resolved), swatch: 'var(--series-3)' },
      ],
    });
  }

  pct(v: number, max: number) {
    return (100 * v) / max;
  }

  statusLabel(s: RunStatus) {
    return RUN_STATUS_LABELS[s];
  }
}
