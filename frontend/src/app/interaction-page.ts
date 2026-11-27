import { Component, effect, inject, input, signal, untracked } from '@angular/core';
import { DatePipe } from '@angular/common';
import { RouterLink } from '@angular/router';
import { Api, Call, CallSummary, PRIORITY_LABELS, RelatedIncident, STATE_LABELS, errorMessage } from './api';
import { OUTCOME_LABELS } from './interactions-page';

/** One interaction record: the call's details, the incidents it opened as related records, and its transcript. */
@Component({
  selector: 'app-interaction-page',
  imports: [DatePipe, RouterLink],
  styles: [`
    .layout { display: grid; grid-template-columns: minmax(0, 1fr) 300px; gap: 20px; align-items: start; }
    .layout > div > .card:first-child, .layout aside .card { margin-top: 0; }
    .label { font-size: 13px; font-weight: 600; color: var(--muted); text-transform: uppercase; letter-spacing: 0.05em; margin: 0 0 8px; }
    .facts { display: grid; grid-template-columns: 100px minmax(0, 1fr); gap: 8px 10px; margin: 0; font-size: 14px; }
    .facts dt { color: var(--muted); font-size: 13px; }
    .facts dd { margin: 0; }
    .summary { border-left: 3px solid var(--ai-ink); background: var(--ai-bg); padding: 12px 14px; border-radius: 6px; margin-top: 10px; }
    .turns { display: flex; flex-direction: column; gap: 8px; }
    .turn { max-width: 80%; padding: 8px 12px; border-radius: 12px; font-size: 14px; white-space: pre-wrap; }
    .turn.AI { align-self: flex-start; background: var(--ai-bg); border: 1px solid var(--ai-line); }
    .turn.CALLER { align-self: flex-end; background: var(--accent-soft); }
    .turn.SYSTEM { align-self: center; color: var(--muted); font-style: italic; font-size: 13px; }
    .who { display: block; font-size: 11px; font-weight: 650; color: var(--muted); margin-bottom: 2px; }
    .turn.AI .who { color: var(--ai-ink); }
    @media (max-width: 980px) { .layout { grid-template-columns: minmax(0, 1fr); } }
  `],
  template: `
    <div class="page wide">
      <p class="crumbs"><a routerLink="/interactions">Interactions</a> / {{ number() }}</p>
      @if (error(); as e) {
        <div class="notice bad" role="alert">{{ e }}</div>
      }
      @if (call(); as c) {
        <div class="page-head">
          <div>
            <div class="row small"><span class="num muted">{{ c.number }}</span>
              <span class="tag" [class.ok]="c.outcome === 'RESOLVED'" [class.warn]="c.outcome === 'TRANSFERRED'" [class.plain]="c.outcome !== 'RESOLVED' && c.outcome !== 'TRANSFERRED'">{{ c.endedAt ? (outcomes[c.outcome ?? ''] ?? 'Ended') : 'Live' }}</span></div>
            <h1 style="margin-top: 6px">Call from {{ c.verifiedName || 'an unverified caller' }}</h1>
          </div>
          <button type="button" class="btn primary" [disabled]="summarizing()" (click)="summarize()">{{ summarizing() ? 'Summarizing…' : 'Summarize' }}</button>
        </div>

        <div class="layout">
          <div>
            @if (summary() || c.summaryText) {
              <section class="card">
                <h2 class="label">Summary</h2>
                <div class="summary">
                  <div>{{ summary()?.summary ?? c.summaryText }}</div>
                  <div class="muted small" style="margin-top: 6px">AI-generated {{ (summary()?.at ?? c.summaryAt) | date: 'MMM d, h:mm a' }}{{ summary() ? ' · ' + summary()!.model : '' }}. Incident states below are live from the tickets.</div>
                </div>
              </section>
            }

            <section class="card">
              <h2 class="label">Related incidents</h2>
              @if (related().length) {
                <div class="table-wrap">
                  <table>
                    <thead><tr><th>Number</th><th>Short description</th><th>State</th><th>Priority</th><th>Assigned to</th></tr></thead>
                    <tbody>
                      @for (r of related(); track r.number) {
                        <tr>
                          <td><a [routerLink]="['/tickets', r.number]">{{ r.number }}</a></td>
                          <td style="white-space: normal">{{ r.shortDescription }}</td>
                          <td><span class="tag" [class.ok]="r.state === 'RESOLVED'" [class.warn]="r.state === 'IN_PROGRESS' || r.state === 'NEW'" [class.plain]="r.state === 'CLOSED'">{{ r.state ? states[r.state] : '–' }}</span></td>
                          <td>{{ priorityText(r.priority) }}</td>
                          <td>{{ r.assignee || '–' }}<div class="muted small">{{ r.group || '' }}</div></td>
                        </tr>
                      }
                    </tbody>
                  </table>
                </div>
              } @else {
                <p class="muted">No incidents were opened on this call.</p>
              }
            </section>

            <section class="card">
              <h2 class="label">Transcript</h2>
              @if (c.transcriptPurged) {
                <p class="muted">The transcript was deleted under the retention setting.</p>
              } @else {
                <div class="turns">
                  @for (t of c.turns; track $index) {
                    <div [class]="'turn ' + t.speaker">
                      @if (t.speaker !== 'SYSTEM') { <span class="who">{{ t.speaker === 'AI' ? 'AI assistant' : (c.verifiedName || 'Caller') }} · {{ t.at | date: 'h:mm:ss a' }}</span> }{{ t.text }}
                    </div>
                  }
                </div>
              }
            </section>
          </div>

          <aside>
            <section class="card">
              <h2 class="label">Details</h2>
              <dl class="facts">
                <dt>Number</dt><dd>{{ c.number }}</dd>
                <dt>Caller</dt><dd>{{ c.verifiedName || 'Not verified' }}{{ c.verifiedEmployeeId ? ' (' + c.verifiedEmployeeId + ')' : '' }}</dd>
                <dt>Verified by</dt><dd>{{ c.verifiedBy || '–' }}</dd>
                <dt>Channel</dt><dd>{{ c.channel === 'PHONE' ? 'Phone line' : 'Call IT (portal)' }}</dd>
                <dt>Started</dt><dd>{{ c.startedAt | date: 'MMM d, y, h:mm a' }}</dd>
                <dt>Duration</dt><dd>{{ duration(c) }}</dd>
                <dt>Outcome</dt><dd>{{ c.endedAt ? (outcomes[c.outcome ?? ''] ?? 'Ended') : 'Live' }}</dd>
                @if (c.transferReason) { <dt>Passed on</dt><dd>{{ c.transferReason }}</dd> }
                @if (c.actions.length) { <dt>Done on the call</dt><dd>@for (a of c.actions; track $index) { <div class="small">{{ a }}</div> }</dd> }
              </dl>
            </section>
          </aside>
        </div>
      } @else if (!error()) {
        <p class="muted">Loading…</p>
      }
    </div>
  `,
})
export class InteractionPage {
  private readonly api = inject(Api);
  /** Bound from the route: the interaction number, like IMS0010001. */
  readonly number = input.required<string>();
  readonly call = signal<Call | null>(null);
  readonly related = signal<RelatedIncident[]>([]);
  readonly summary = signal<CallSummary | null>(null);
  readonly summarizing = signal(false);
  readonly error = signal<string | null>(null);
  readonly outcomes = OUTCOME_LABELS;
  readonly states = STATE_LABELS;
  readonly priorities = PRIORITY_LABELS;

  constructor() {
    effect(() => {
      const n = this.number();
      untracked(() => void this.load(n));
    });
  }

  private async load(n: string) {
    try {
      const [c, r] = await Promise.all([this.api.call(n), this.api.callRelated(n)]);
      this.call.set(c);
      this.related.set(r);
    } catch (err) {
      this.error.set(errorMessage(err));
    }
  }

  async summarize() {
    this.summarizing.set(true);
    try {
      const s = await this.api.summarizeCall(this.number());
      this.summary.set(s);
      this.related.set(s.incidents);
    } catch (err) {
      this.error.set(errorMessage(err));
    } finally {
      this.summarizing.set(false);
    }
  }

  priorityText(p: string | null) {
    return p ? `${p} ${this.priorities[p as keyof typeof this.priorities] ?? ''}`.trim() : '–';
  }

  duration(c: Call) {
    if (!c.endedAt) return 'Live';
    const s = Math.max(0, Math.round((Date.parse(c.endedAt) - Date.parse(c.startedAt)) / 1000));
    return `${Math.floor(s / 60)} min ${s % 60} s`;
  }
}
