import { Component, OnDestroy, inject, signal } from '@angular/core';
import { DatePipe, DecimalPipe, PercentPipe } from '@angular/common';
import { RouterLink } from '@angular/router';
import { Api, AuthStore, Lesson, Playbook, PlaybookDetail, PlaybookEdit, PlaybookOverview, errorMessage } from './api';

/** The automated actions a playbook can run, by category. The policy gate still decides each one. */
const ACTIONS: Record<string, { id: string; label: string }[]> = {
  IT: [
    { id: 'unlock_account', label: 'Unlock network account' },
    { id: 'send_password_reset_link', label: 'Send password reset link' },
  ],
};

/**
 * What the AI specialist has learned. Resolved tickets become lessons with a verdict, lessons about the same problem
 * become playbooks, and each playbook earns trust (Learning, Assisted, Reflex) from its record. Staff can edit a
 * playbook's steps, who does each one, and its actions; consolidation then keeps their version.
 */
@Component({
  selector: 'app-playbooks-page',
  imports: [DatePipe, DecimalPipe, PercentPipe, RouterLink],
  styles: [`
    .tiles { display: grid; grid-template-columns: repeat(auto-fit, minmax(180px, 1fr)); gap: 12px; margin: 16px 0 12px; }
    .tile { background: var(--surface); border: 1px solid var(--line); border-radius: var(--radius); padding: 14px 16px; box-shadow: var(--shadow); }
    .pid { margin-right: 8px; font-variant-numeric: tabular-nums; }
    .mode-line { display: flex; flex-wrap: wrap; align-items: center; gap: 6px 18px; color: var(--ink); }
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
    .level.REFLEX { background: var(--accent); color: var(--accent-ink); }
    .level.LEARNING { background: var(--surface-2); color: var(--muted); }
    .lessons td { white-space: normal; vertical-align: top; font-size: 13px; }
    .editor { display: grid; gap: 8px; margin-top: 8px; max-width: 760px; }
    .editor label { display: grid; gap: 4px; font-size: 13px; }
    .editor input[type=text], .editor textarea, .editor select { font: inherit; padding: 6px 8px; border: 1px solid var(--line);
      border-radius: 6px; background: var(--surface); color: inherit; }
    .editor .step { display: grid; grid-template-columns: 28px 130px 1fr auto; gap: 6px; align-items: start; }
    .editor .step .n { padding-top: 7px; color: var(--muted); text-align: right; }
    .editor .step textarea { min-height: 36px; resize: vertical; }
    .editor .tools { display: flex; gap: 2px; }
    .editor .tools button { padding: 4px 7px; }
    .editor .checks { display: flex; gap: 16px; flex-wrap: wrap; font-size: 13px; }
  `],
  template: `
    <div class="page">
      <div class="card-head">
        <div>
          <h1>Playbooks</h1>
          <p class="muted lead">
            What the AI specialist has learned from resolved tickets. Each fix becomes a lesson once it is confirmed or
            holds for {{ o()?.settings?.holdDays ?? 7 }} days. Fixes for the same problem become a playbook, which earns
            trust from its record: Assisted playbooks guide the search, Reflex playbooks are applied directly. You can
            edit a playbook's steps, and who does each one, if the learned version is wrong.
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
            <div class="s">{{ o.stats.confirmed + o.stats.held }} worked · {{ o.stats.reopened }} failed · {{ o.stats.pending }} waiting
              @if (o.stats.learnedFromColleagues) { · {{ o.stats.learnedFromColleagues }} from colleagues }</div>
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
            <div class="s">{{ o.acted.successRate === null ? 'None judged yet' : (o.acted.successRate | percent) + ' of ' + o.acted.judged + ' held' }}
              · {{ o.acted.fellBack }} fell back</div>
          </div>
          <div class="tile">
            <div class="k">Recognition right</div>
            <div class="v">{{ o.shadow.agreement === null ? '–' : (o.shadow.agreement | percent) }}</div>
            <div class="s">{{ o.shadow.agreed }} of {{ o.shadow.judged }} judged · {{ o.shadow.wouldUse }} of {{ o.shadow.recognitions }} tickets recognised</div>
          </div>
          <div class="tile">
            <div class="k">Spot checks</div>
            <div class="v">{{ o.spot.checked }}</div>
            <div class="s">{{ o.spot.agreed }} agreed · {{ o.spot.disagreed }} disagreed · {{ o.spot.inconclusive }} inconclusive</div>
          </div>
        </div>
        <div class="mode-line small">
          <span class="tag" [class.ok]="o.settings.act" [class.plain]="!o.settings.act">{{ o.settings.act ? 'Playbooks in use' : 'Shadow mode' }}</span>
          <span>Assisted: {{ o.settings.assistedMinSuccesses }} fixes at {{ o.settings.assistedMinRate | percent }}</span>
          <span>Reflex: {{ o.settings.reflexMinSuccesses }} at {{ o.settings.reflexMinRate | percent }}{{ o.settings.reflexRequiresApproval ? ', with approval' : '' }}</span>
          <span>Spot checks: {{ o.settings.spotCheckRate | percent }} of Reflex runs</span>
          @if (o.lastRun; as r) {
            <span class="muted" [title]="r.counted + ' lessons counted, ' + r.outdated + ' outdated by changes, ' + r.created + ' new playbooks, ' + r.distilled + ' rewritten'">
              Consolidated {{ r.at | date: 'MMM d, h:mm a' }}</span>
          }
          <a routerLink="/settings" class="muted">Change in Settings</a>
        </div>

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
                      <td class="title"><span class="muted pid">{{ p.id }}</span><b>{{ p.title }}</b>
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

                              <h3>Steps <span class="muted small">({{ stepsSource(d.playbook) }})</span></h3>
                              @if (draft(); as dr) {
                                <div class="editor">
                                  <label>Title <input type="text" maxlength="120" [value]="dr.title" (input)="setDraft('title', $any($event.target).value)"></label>
                                  <label>Summary <span class="muted">(the usual cause and fix, shown to the requester)</span>
                                    <input type="text" maxlength="400" [value]="dr.summary" (input)="setDraft('summary', $any($event.target).value)"></label>
                                  @for (s of dr.steps; track $index; let i = $index) {
                                    <div class="step">
                                      <span class="n">{{ i + 1 }}.</span>
                                      <select [value]="s.type" (change)="setStep(i, 'type', $any($event.target).value)" [attr.aria-label]="'Who does step ' + (i + 1)">
                                        <option value="USER">Requester</option>
                                        <option value="STAFF">Staff</option>
                                      </select>
                                      <textarea maxlength="400" [value]="s.text" (input)="setStep(i, 'text', $any($event.target).value)" [attr.aria-label]="'Step ' + (i + 1)"></textarea>
                                      <span class="tools">
                                        <button type="button" class="btn" [disabled]="i === 0" (click)="moveStep(i, -1)" title="Move up" aria-label="Move up">↑</button>
                                        <button type="button" class="btn" [disabled]="i === dr.steps.length - 1" (click)="moveStep(i, 1)" title="Move down" aria-label="Move down">↓</button>
                                        <button type="button" class="btn" (click)="removeStep(i)" title="Remove" aria-label="Remove step">×</button>
                                      </span>
                                    </div>
                                  }
                                  <div><button type="button" class="btn" [disabled]="dr.steps.length >= 10" (click)="addStep()">Add a step</button></div>
                                  @if (actionsFor(d.playbook).length) {
                                    <div class="checks">Automated actions:
                                      @for (a of actionsFor(d.playbook); track a.id) {
                                        <label style="display: inline-flex; gap: 4px"><input type="checkbox" [checked]="dr.actions.includes(a.id)" (change)="toggleAction(a.id)">{{ a.label }}</label>
                                      }
                                    </div>
                                  }
                                  <p class="muted small" style="margin: 0">Requester steps go to the requester; staff steps go to a work note for the support team.
                                    Leave out names and email addresses: playbooks are shown to everyone they match. After you save, consolidation keeps your version.</p>
                                  <div class="actions">
                                    <button type="button" class="btn primary" [disabled]="busy()" (click)="saveDraft(d.playbook)">Save</button>
                                    <button type="button" class="btn" [disabled]="busy()" (click)="draft.set(null)">Cancel</button>
                                  </div>
                                </div>
                              } @else {
                                <ol>
                                  @for (s of d.playbook.steps; track $index) {
                                    <li>@if (s.type === 'USER') { <span class="tag plain">Requester</span> } @else { <span class="tag plain">Staff</span> } {{ s.text }}</li>
                                  }
                                </ol>
                                <div class="actions" style="margin-top: 8px">
                                  <button type="button" class="btn" [disabled]="busy()" (click)="startEdit(d.playbook)">Edit steps</button>
                                  @if (d.playbook.editedBy) {
                                    <button type="button" class="btn" [disabled]="busy()" (click)="resetEdit(d.playbook)">Reset to learned steps</button>
                                  }
                                </div>
                              }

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
    this.draft.set(null);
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

  readonly draft = signal<PlaybookEdit | null>(null);

  stepsSource(p: Playbook) {
    if (p.editedBy) return `edited by ${p.editedBy}${p.editedAt ? ' on ' + new Date(p.editedAt).toLocaleDateString() : ''}; consolidation keeps this version`;
    return p.distilledBy === 'model' ? 'written by the model from the fixes' : 'the latest fix, as written';
  }

  actionsFor(p: Playbook) {
    return ACTIONS[p.category] ?? [];
  }

  startEdit(p: Playbook) {
    this.draft.set({
      title: p.title,
      summary: p.summary ?? '',
      // A step whose doer isn't known came from resolution notes, so it starts as a staff step.
      steps: p.steps.map(s => ({ type: s.type === 'USER' ? 'USER' : 'STAFF', text: s.text })),
      actions: [...(p.actions ?? [])],
    });
  }

  setDraft(field: 'title' | 'summary', value: string) {
    this.draft.update(d => d && { ...d, [field]: value });
  }

  setStep(i: number, field: 'type' | 'text', value: string) {
    this.draft.update(d => d && { ...d, steps: d.steps.map((s, j) => j === i ? { ...s, [field]: value } : s) });
  }

  moveStep(i: number, by: number) {
    this.draft.update(d => {
      if (!d) return d;
      const steps = [...d.steps];
      [steps[i], steps[i + by]] = [steps[i + by], steps[i]];
      return { ...d, steps };
    });
  }

  removeStep(i: number) {
    this.draft.update(d => d && { ...d, steps: d.steps.filter((_, j) => j !== i) });
  }

  addStep() {
    this.draft.update(d => d && { ...d, steps: [...d.steps, { type: 'USER', text: '' }] });
  }

  toggleAction(id: string) {
    this.draft.update(d => d && { ...d, actions: d.actions.includes(id) ? d.actions.filter(a => a !== id) : [...d.actions, id] });
  }

  async saveDraft(p: Playbook) {
    const d = this.draft();
    if (!d) return;
    const edit = { ...d, steps: d.steps.map(s => ({ ...s, text: s.text.trim() })).filter(s => s.text) };
    await this.run(async () => {
      await this.api.editPlaybook(p.id, edit);
      this.draft.set(null);
    }, `Saved your version of ${p.id}.`);
  }

  async resetEdit(p: Playbook) {
    if (!confirm(`Drop your edits to "${p.title}"? The steps are written from the fixes again at the next consolidation.`)) return;
    await this.run(() => this.api.resetPlaybookEdit(p.id), `Reset ${p.id}; consolidating to rewrite its steps.`);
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
