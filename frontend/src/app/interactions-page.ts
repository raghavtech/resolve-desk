import { Component, inject, signal } from '@angular/core';
import { DatePipe } from '@angular/common';
import { RouterLink } from '@angular/router';
import { Api, Call, errorMessage } from './api';

export const OUTCOME_LABELS: Record<string, string> = {
  RESOLVED: 'Resolved on the call', TICKET_FILED: 'Ticket filed', TRANSFERRED: 'Passed to a person', ABANDONED: 'Hung up',
};

/** Interaction records: one per call to the service desk, with the incidents it opened. For staff. */
@Component({
  selector: 'app-interactions-page',
  imports: [DatePipe, RouterLink],
  template: `
    <div class="page wide">
      <div class="page-head">
        <div>
          <h1>Interactions</h1>
          <p class="muted lead">Every call to the service desk, with its transcript and the incidents it opened. Open one to read it or get a summary.</p>
        </div>
        <button type="button" class="btn" (click)="load()">Refresh</button>
      </div>
      @if (error(); as e) {
        <div class="notice bad" role="alert">{{ e }}</div>
      }
      <section class="card">
        <div class="table-wrap">
          <table>
            <thead><tr><th>Number</th><th>Caller</th><th>Channel</th><th>Started</th><th class="r">Duration</th><th>Outcome</th><th>Related incidents</th></tr></thead>
            <tbody>
              @for (c of calls(); track c.id) {
                <tr>
                  <td><a [routerLink]="['/interactions', c.number]">{{ c.number }}</a></td>
                  <td>{{ c.verifiedName || 'Not verified' }}<div class="muted small">{{ c.verifiedBy || '' }}</div></td>
                  <td>{{ c.channel === 'PHONE' ? 'Phone' : 'Call IT (portal)' }}</td>
                  <td>{{ c.startedAt | date: 'MMM d, h:mm a' }}</td>
                  <td class="r num">{{ duration(c) }}</td>
                  <td>
                    @if (!c.endedAt) { <span class="tag ok">Live</span> }
                    @else { <span class="tag" [class.ok]="c.outcome === 'RESOLVED'" [class.warn]="c.outcome === 'TRANSFERRED'" [class.plain]="c.outcome === 'ABANDONED' || c.outcome === 'TICKET_FILED'">{{ outcomes[c.outcome ?? ''] ?? 'Ended' }}</span> }
                  </td>
                  <td>@for (n of c.tickets; track n) { <a [routerLink]="['/tickets', n]" style="margin-right: 8px">{{ n }}</a> } @empty { <span class="muted">–</span> }</td>
                </tr>
              } @empty {
                <tr><td colspan="7" class="muted">No calls yet.</td></tr>
              }
            </tbody>
          </table>
        </div>
      </section>
    </div>
  `,
})
export class InteractionsPage {
  private readonly api = inject(Api);
  readonly calls = signal<Call[]>([]);
  readonly error = signal<string | null>(null);
  readonly outcomes = OUTCOME_LABELS;

  constructor() {
    void this.load();
  }

  async load() {
    try {
      this.calls.set(await this.api.interactions());
    } catch (err) {
      this.error.set(errorMessage(err));
    }
  }

  duration(c: Call) {
    if (!c.endedAt) return '–';
    const s = Math.max(0, Math.round((Date.parse(c.endedAt) - Date.parse(c.startedAt)) / 1000));
    return `${Math.floor(s / 60)}:${String(s % 60).padStart(2, '0')}`;
  }
}
