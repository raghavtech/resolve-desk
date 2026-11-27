import { Component, OnDestroy, inject, signal } from '@angular/core';
import { DatePipe, DecimalPipe, PercentPipe } from '@angular/common';
import { RouterLink } from '@angular/router';
import { Api, AuthStore, Lesson, Playbook, PlaybookDetail, PlaybookOverview, errorMessage } from './api';

/**
 * What the AI specialist has learned. Resolved tickets become lessons with a verdict, lessons about the same problem
 * become playbooks, and each playbook earns trust (Learning, Assisted, Reflex) from its record. In shadow mode the
 * AI records which playbook it would have used, but still runs the full pipeline, so recognition can be checked
 * against what actually fixed each ticket before it is trusted to skip anything.
 */
@Component({
  selector: 'app-playbooks-page',
  imports: [DatePipe, DecimalPipe, PercentPipe, RouterLink],
  styles: [`
    .tiles { display: grid; grid-template-columns: repeat(auto-fit, minmax(170px, 1fr)); gap: 12px; margin-bottom: 16px; }
    .tile { background: var(--surface); border: 1px solid var(--line); border-radius: var(--radius); padding: 14px 16px; }
    .tile .k { color: var(--muted); font-size: 13px; }
    .tile .v { font-size: 28px; font-weight: 650; font-variant-numeric: tabular-nums; margin-top: 4px; }
    .tile .s { color: var(--muted); font-size: 12px; margin-top: 2px; }
    td.title { white-space: normal; }
    td.title b { font-weight: 600; }
    tr.pick { cursor: pointer; }
    tr.pick:hover td { background: var(--surface-2); }
    tr.open td { background: var(--surface-2); }
    .detail { padding: 8px 4px 16px; white-space: normal; }
    .detail h3 { font-size: 14px; margin: 16px 0 6px; }
    .detail ol { margin: 0; padding-left: 20px; }
    .detail li { margin: 4px 0; }
    .cues { display: flex; flex-wrap: wrap; gap: 4px; }
    .actions { display: flex; gap: 8px; flex-wrap: wrap; }
    .level.REFLEX { background: var(--accent); color: white; }
    .lessons td { white-space: normal; vertical-align: top; font-size: 13px; }
  `],
  template: `
    <div class="page">
      <div class="card-head">
        <div>
          <h1>Playbooks</h1>
          <p class="muted lead">
            What the AI specialist has learned from resolved tickets. Each fix becomes a lesson once it is confirmed or
            holds for {{ o()?.settings?.holdDays ?? 7 }} days. Fixes for the same problem become a playbook, which earns
            trust from its record. <b>Shadow mode:</b> the AI records which playbook it would use, but still runs its full
            search, so you can see how often it would have been right.
          </p>
        </div>
        <div class="actions">
          <button type="button" class="btn" [disabled]="busy() || o()?.consolidating" (click)="history()">Learn from past tickets</button>
          <button type="button" class="btn primary" [disabled]="busy() || o()?.consolidating" (click)="consolidate()">
            {{ o()?.consolidating ? 'Consolidating…' : 'Consolidate now' }}
          </button>
        </div>
      </div>

      @if (error(); as e) {
        <div class="notice bad" role="alert">{{ e }}</div>
      }
      @if (note(); as n) {
        <div class="notice ok">{{ n }}</div>
      }

      @if (o(); as o) {
        @if (!o.settings.enabled) {
          <div class="notice warn">Experience is off: no lessons are recorded and nothing is recognised. Turn it on in Settings › Playbooks.</div>
        }
        <div class="tiles">
          <div class="tile">
            <div class="k">Lessons</div>
            <div class="v">{{ o.stats.lessons }}</div>
            <div class="s">{{ o.stats.confirmed }} confirmed · {{ o.stats.held }} held · {{ o.stats.reopened }} failed · {{ o.stats.pending }} waiting</div>
          </div>
          <div class="tile">
            <div class="k">Playbooks</div>
            <div class="v">{{ o.stats.reflex + o.stats.assisted + o.stats.learning }}</div>
            <div class="s">{{ o.stats.reflex }} Reflex · {{ o.stats.assisted }} Assisted · {{ o.stats.learning }} Learning
              @if (o.stats.suspended) { · {{ o.stats.suspended }} suspended }</div>
          </div>
          <div class="tile">
            <div class="k">Solved with a playbook</div>
            <div class="v">{{ o.acted.runs }}</div>
            <div class="s">{{ o.acted.fellBack }} fell back to research ·
              {{ o.acted.successRate === null ? 'none judged yet' : (o.acted.successRate | percent) + ' of ' + o.acted.judged + ' fixed' }}</div>
          </div>
          <div class="tile">
            <div class="k">Spot checks</div>
            <div class="v">{{ o.spot.checked }}</div>
            <div class="s">{{ o.spot.agreed }} agreed · {{ o.spot.disagreed }} disagreed · {{ o.spot.inconclusive }} inconclusive
              ({{ o.settings.spotCheckRate | percent }} of Reflex runs)</div>
          </div>
          <div class="tile">
            <div class="k">Tickets recognised</div>
            <div class="v">{{ o.shadow.wouldUse }}</div>
            <div class="s">of {{ o.shadow.recognitions }} checked; {{ o.shadow.wouldReflex }} at Reflex</div>
          </div>
          <div class="tile">
            <div class="k">Recognition right</div>
            <div class="v">{{ o.shadow.agreement === null ? '–' : (o.shadow.agreement | percent) }}</div>
            <div class="s">{{ o.shadow.agreed }} of {{ o.shadow.judged }} recognised tickets were fixed by that playbook</div>
          </div>
          <div class="tile">
            <div class="k">Learned from colleagues</div>
            <div class="v">{{ o.stats.learnedFromColleagues }}</div>
            <div class="s">fixes by staff after the AI handed off</div>
          </div>
        </div>
        <p class="muted small">
          {{ o.settings.act
            ? 'Playbooks are in use: a Reflex match applies the playbook with no search and no model call; an Assisted match searches without query rewriting, plans from the playbook and skips research loops.'
            : 'Shadow mode: recognition is recorded, and every ticket runs the full pipeline.' }}
          Reflex approval is <b>{{ o.settings.reflexRequiresApproval ? 'on' : 'off' }}</b>:
          {{ o.settings.reflexRequiresApproval
            ? 'a playbook that qualifies waits for a person to approve it.'
            : 'a playbook reaches Reflex as soon as its record qualifies.' }}
          Assisted needs {{ o.settings.assistedMinSuccesses }} fixes at {{ o.settings.assistedMinRate | percent }};
          Reflex needs {{ o.settings.reflexMinSuccesses }} at {{ o.settings.reflexMinRate | percent }}.
          @if (o.lastRun; as r) {
            Last consolidated {{ r.at | date: 'medium' }}: {{ r.counted }} lessons counted, {{ r.outdated }} outdated by changes,
            {{ r.created }} new playbooks, {{ r.distilled }} rewritten.
          }
        </p>

        <section class="card">
          @if (o.playbooks.length) {
            <div class="table-wrap">
              <table>
                <thead>
                  <tr><th>Playbook</th><th>Category</th><th>Level</th>
                    <th class="r" title="Fixes that worked, and fixes that didn't hold">Record</th>
                    <th>Last used</th></tr>
                </thead>
                <tbody>
                  @for (p of o.playbooks; track p.id) {
                    <tr class="pick" [class.open]="openId() === p.id" (click)="toggle(p)">
                      <td class="title"><span class="muted">{{ p.id }}</span> <b>{{ p.title }}</b>
                        @if (p.summary) { <div class="muted small">{{ p.summary }}</div> }
                      </td>
                      <td>{{ p.category }}@if (p.product) { · {{ p.product }} }</td>
                      <td>
                        @if (p.status === 'ACTIVE') {
                          <span [class]="'tag level ' + p.level">{{ levelLabel(p) }}</span>
                          @if (p.readyForReflex) { <span class="tag warn">Ready for Reflex</span> }
                          @if (p.reviewReason) { <span class="tag bad">Needs review</span> }
                        } @else {
                          <span class="tag" [class.bad]="p.status === 'SUSPENDED'" [class.plain]="p.status === 'RETIRED'">{{ p.status === 'SUSPENDED' ? 'Suspended' : 'Retired' }}</span>
                        }
                      </td>
                      <td class="r num">{{ p.successes }} / {{ p.failures }}
                        @if (p.successes + p.failures) { <span class="muted">({{ p.successes / (p.successes + p.failures) | percent }})</span> }
                      </td>
                      <td class="num">{{ p.lastUsed ? (p.lastUsed | date: 'mediumDate') : '–' }}</td>
                    </tr>
                    @if (openId() === p.id) {
                      <tr>
                        <td colspan="5">
                          <div class="detail">
                            @if (detail(); as d) {
                              <p class="small">{{ d.playbook.levelReason }}
                                @if (d.playbook.statusReason) { {{ d.playbook.statusReason }} }
                                @if (d.playbook.approvedBy) { Approved for Reflex by {{ d.playbook.approvedBy }}. }
                              </p>
                              @if (d.playbook.reviewReason) {
                                <div class="notice warn small">Needs review since {{ d.playbook.reviewSince | date: 'medium' }}: {{ d.playbook.reviewReason }}
                                  Check the playbook's steps against the ticket, then approve it to restore Reflex, or retire it.</div>
                              }
                              <div class="actions">
                                @if (d.playbook.readyForReflex || d.playbook.reviewReason) {
                                  <button type="button" class="btn primary" [disabled]="busy()" (click)="approve(d.playbook)">{{ d.playbook.reviewReason ? 'Reviewed: restore Reflex' : 'Approve for Reflex' }}</button>
                                }
                                @if (d.playbook.approvedBy) {
                                  <button type="button" class="btn" [disabled]="busy()" (click)="revoke(d.playbook)">Withdraw approval</button>
                                }
                                @if (d.playbook.status === 'RETIRED') {
                                  <button type="button" class="btn" [disabled]="busy()" (click)="reinstate(d.playbook)">Reinstate</button>
                                } @else {
                                  <button type="button" class="btn danger" [disabled]="busy()" (click)="retire(d.playbook)">Retire</button>
                                }
                              </div>

                              <h3>Steps <span class="muted small">({{ d.playbook.distilledBy === 'model' ? 'written by the model from the fixes' : 'the latest fix, as written' }})</span></h3>
                              <ol>
                                @for (s of d.playbook.steps; track $index) {
                                  <li>@if (s.type === 'USER') { <span class="tag plain">Requester</span> } @else if (s.type === 'STAFF') { <span class="tag plain">Staff</span> } {{ s.text }}</li>
                                }
                              </ol>

                              @if (d.playbook.actions.length) {
                                <p class="small">Automated actions: @for (a of d.playbook.actions; track a) { <span class="tag plain">{{ a }}</span> }
                                  <span class="muted">(learned from the AI's own verified fixes; the policy gate still decides each one)</span></p>
                              }

                              <h3>How it is recognised</h3>
                              <p class="small">Problem embedding close to its cases (they sit at {{ d.playbook.radius | number: '1.2-2' }} similarity or closer).
                                Common words:</p>
                              <div class="cues">@for (c of d.playbook.cues; track c) { <span class="tag plain">{{ c }}</span> } @empty { <span class="muted small">none yet</span> }</div>
                              @if (d.playbook.neighbour; as n) {
                                <p class="small">Nearest other playbook: <b>{{ n.title }}</b> ({{ n.similarity | number: '1.2-2' }} similar).
                                  A ticket that mentions
                                  @for (t of n.terms; track t; let last = $last) { "{{ t }}"{{ last ? '' : ', ' }} }
                                  probably belongs there, so the AI slows down.</p>
                              }
                              @if (d.playbook.sources.length) {
                                <p class="small">Built on: @for (s of d.playbook.sources; track s; let last = $last) {
                                  <a [routerLink]="s.startsWith('KB') ? ['/kb', s] : ['/tickets', s]" (click)="$event.stopPropagation()">{{ s }}</a>{{ last ? '' : ', ' }} }</p>
                              }

                              <h3>Lessons ({{ d.lessons.length }})</h3>
                              <table class="lessons">
                                <thead><tr><th>Ticket</th><th>Verdict</th><th>Problem</th><th>Fixed by</th></tr></thead>
                                <tbody>
                                  @for (l of d.lessons; track l.id) {
                                    <tr>
                                      <td><a [routerLink]="['/tickets', l.ticket]">{{ l.ticket }}</a><div class="muted">{{ l.resolvedAt | date: 'mediumDate' }}</div></td>
                                      <td><span class="tag" [class.ok]="l.verdict === 'CONFIRMED' || l.verdict === 'HELD'" [class.bad]="l.verdict === 'REOPENED'"
                                                [class.plain]="l.verdict === 'PENDING'">{{ verdictLabel(l) }}</span>
                                        @if (l.outdatedBy) { <div><span class="tag warn" [title]="l.outdatedBy">Before a change</span></div> }
                                      </td>
                                      <td>{{ l.problem }}</td>
                                      <td>{{ fixedBy(l) }}
                                        @if (l.usedPlaybook) { <div class="muted">{{ l.fellBack ? 'Playbook tried, then researched' : 'Used ' + l.usedPlaybook }}</div> }
                                      </td>
                                    </tr>
                                  }
                                </tbody>
                              </table>
                            } @else {
                              <p class="muted">Loading…</p>
                            }
                          </div>
                        </td>
                      </tr>
                    }
                  }
                </tbody>
              </table>
            </div>
          } @else if (loaded()) {
            <div class="empty small">
              <h2>No playbooks yet</h2>
              <p>They appear once {{ o.settings.minLessons }} or more fixes for the same problem have held. To start from experience the desk
                already has, learn from past tickets.</p>
            </div>
          }
          @if (auth.admin()) {
            <div class="row" style="margin-top: 12px">
              <button type="button" class="btn danger" [disabled]="busy()" (click)="reset()">Forget all experience</button>
            </div>
          }
        </section>
      }
    </div>
  `,
})
export class PlaybooksPage implements OnDestroy {
  private readonly api = inject(Api);
  readonly auth = inject(AuthStore);

  readonly o = signal<PlaybookOverview | null>(null);
  readonly detail = signal<PlaybookDetail | null>(null);
  readonly openId = signal<string | null>(null);
  readonly error = signal<string | null>(null);
  readonly note = signal<string | null>(null);
  readonly loaded = signal(false);
  readonly busy = signal(false);
  private timer: ReturnType<typeof setTimeout> | null = null;

  constructor() {
    void this.load();
  }

  ngOnDestroy() {
    if (this.timer) clearTimeout(this.timer);
  }

  async load() {
    try {
      const o = await this.api.playbooks();
      const was = this.o()?.consolidating;
      this.o.set(o);
      this.error.set(null);
      if (was && !o.consolidating && o.lastRun) {
        this.note.set(`Consolidated: ${o.lastRun.playbooks} playbooks from ${o.lastRun.counted} lessons; `
          + `${o.lastRun.created} new, ${o.lastRun.distilled} rewritten, ${o.lastRun.suspended} suspended.`);
        await this.refreshDetail();
      }
      if (o.consolidating) {
        this.timer = setTimeout(() => void this.load(), 1500);
      }
    } catch (err) {
      this.error.set(errorMessage(err));
    } finally {
      this.loaded.set(true);
    }
  }

  async toggle(p: Playbook) {
    if (this.openId() === p.id) {
      this.openId.set(null);
      return;
    }
    this.openId.set(p.id);
    this.detail.set(null);
    await this.refreshDetail();
  }

  private async refreshDetail() {
    const id = this.openId();
    if (!id) return;
    try {
      this.detail.set(await this.api.playbook(id));
    } catch (err) {
      this.error.set(errorMessage(err));
    }
  }

  levelLabel(p: Playbook) {
    return p.level === 'REFLEX' ? 'Reflex' : p.level === 'ASSISTED' ? 'Assisted' : 'Learning';
  }

  verdictLabel(l: Lesson) {
    return { PENDING: 'Waiting', CONFIRMED: 'Confirmed', HELD: 'Held', REOPENED: 'Failed' }[l.verdict];
  }

  fixedBy(l: Lesson) {
    if (l.by === 'AI') return 'AI specialist';
    if (l.afterHandoff) return 'Staff, after the AI handed off';
    return l.fromHistory ? 'Staff (past ticket)' : 'Staff';
  }

  async consolidate() {
    await this.run(async () => {
      const r = await this.api.consolidatePlaybooks();
      return r.started ? 'Consolidating…' : 'A consolidation is already running.';
    });
  }

  async history() {
    await this.run(async () => {
      const r = await this.api.learnFromHistory();
      return `Added ${r.added} lessons from past tickets. Consolidating…`;
    });
  }

  async approve(p: Playbook) {
    await this.run(() => this.api.approvePlaybook(p.id), `Approved ${p.id} for Reflex.`);
  }

  async revoke(p: Playbook) {
    await this.run(() => this.api.revokePlaybook(p.id), `Withdrew approval for ${p.id}.`);
  }

  async retire(p: Playbook) {
    if (!confirm(`Retire "${p.title}"? The AI stops recognising it until it is reinstated.`)) return;
    await this.run(() => this.api.retirePlaybook(p.id), `Retired ${p.id}.`);
  }

  async reinstate(p: Playbook) {
    await this.run(() => this.api.reinstatePlaybook(p.id), `Reinstated ${p.id}.`);
  }

  async reset() {
    if (!confirm('Forget every lesson, playbook and recognition? The AI starts learning from scratch.')) return;
    this.openId.set(null);
    await this.run(() => this.api.resetExperience(), 'Forgot all experience.');
  }

  private async run(fn: () => Promise<unknown>, done?: string) {
    this.busy.set(true);
    this.note.set(null);
    try {
      const r = await fn();
      await this.load();
      await this.refreshDetail();
      this.note.set(done ?? (typeof r === 'string' ? r : null));
      this.error.set(null);
    } catch (err) {
      this.error.set(errorMessage(err));
    } finally {
      this.busy.set(false);
    }
  }
}
