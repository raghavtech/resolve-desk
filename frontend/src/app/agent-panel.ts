import { Component, OnDestroy, effect, inject, input, output, signal, untracked } from '@angular/core';
import { DatePipe } from '@angular/common';
import { RouterLink } from '@angular/router';
import { AgentRole, AgentRun, Api, RUN_STATUS_LABELS, RunStatus, Ticket, errorMessage } from './api';

const ROLE_LABELS: Record<AgentRole, string> = {
  RESOLVER: 'Resolver',
  EXPLORER: 'Explorer',
  CRITIC: 'Critic',
  REMEDIATION: 'Remediation',
};

/**
 * The AI specialist on one ticket. Staff see the whole run: plan, critic evidence, policy checks, and approve or
 * reject. The requester sees progress and, when asked, confirms whether the steps worked.
 */
@Component({
  selector: 'app-agent-panel',
  imports: [DatePipe, RouterLink],
  styles: [`
    .agent { border: 1px solid var(--line); border-radius: var(--radius); background: var(--surface); padding: 16px 18px; margin-bottom: 16px; }
    .agent-head { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
    .agent-head h2 { margin: 0; }
    .spinner { width: 12px; height: 12px; border-radius: 50%; border: 2px solid var(--accent-soft); border-top-color: var(--accent); animation: spin 0.9s linear infinite; }
    @keyframes spin { to { transform: rotate(360deg); } }
    @media (prefers-reduced-motion: reduce) { .spinner { animation: none; } }
    .timeline { list-style: none; margin: 12px 0 0; padding: 0; }
    .timeline li { display: grid; grid-template-columns: 104px 1fr auto; gap: 10px; padding: 6px 0; border-top: 1px solid var(--line); font-size: 13px; }
    .timeline li:first-child { border-top: 0; }
    .role { font-size: 11px; font-weight: 650; letter-spacing: 0.02em; text-transform: uppercase; color: var(--muted); padding-top: 2px; }
    .role.EXPLORER { color: var(--accent); }
    .role.CRITIC { color: var(--warn-ink); }
    .role.REMEDIATION { color: var(--ok); }
    .detail { color: var(--muted); white-space: pre-line; }
    .score { font-size: 28px; font-weight: 650; font-variant-numeric: tabular-nums; }
    .dots { display: inline-flex; gap: 3px; vertical-align: middle; margin-left: 6px; }
    .dots span { width: 10px; height: 10px; border-radius: 50%; background: var(--line); }
    .dots span.on { background: var(--accent); }
    .cols { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); gap: 18px; margin-top: 14px; }
    @media (max-width: 860px) { .cols { grid-template-columns: 1fr; } }
    .plan { margin: 6px 0 0; padding-left: 20px; }
    .plan li { margin: 4px 0; }
    .kind { font-size: 11px; border: 1px solid var(--line); border-radius: 8px; padding: 0 6px; margin-right: 6px; color: var(--muted); }
    .kind.ACTION { border-color: var(--accent); color: var(--accent); }
    .signals { list-style: none; padding: 0; margin: 6px 0 0; font-size: 13px; }
    .signals li { padding: 2px 0; }
    .ok { color: var(--ok); } .bad { color: var(--bad-ink); }
    .action { border: 1px solid var(--line); border-radius: 6px; padding: 8px 10px; margin-top: 8px; font-size: 13px; }
    .checks { list-style: none; padding: 0; margin: 4px 0 0; color: var(--muted); }
    .approve { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; margin-top: 12px; padding: 10px 12px; border-radius: 6px; background: var(--warn-bg); color: var(--warn-ink); }
    .approve input { flex: 1; min-width: 200px; }
    .confirm { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; margin-top: 12px; }
  `],
  template: `
    <section class="agent" aria-live="polite">
      <div class="agent-head">
        <span class="avatar ai" aria-hidden="true">AI</span>
        <h2>AI specialist</h2>
        @if (busy()) {
          <span class="spinner" aria-hidden="true"></span><span class="muted">Working on it…</span>
        } @else if (run(); as r) {
          <span class="tag" [class.ok]="r.status === 'RESOLVED'" [class.warn]="r.status === 'AWAITING_APPROVAL' || r.status === 'AWAITING_REQUESTER'">{{ statusLabel(r.status) }}</span>
          @if (r.handoff) {
            <span class="muted">to {{ r.handoff.assigneeName ?? r.handoff.group }}{{ r.handoff.assigneeName ? ' (' + r.handoff.group + ')' : '' }}</span>
          }
        } @else {
          <span class="muted">Hasn't worked on this ticket.</span>
        }
        <span style="flex: 1"></span>
        @if (staff() && !busy() && !done() && run()?.status !== 'AWAITING_APPROVAL') {
          <button type="button" class="btn" (click)="sendToAi()">{{ run() ? 'Run again' : 'Send to AI specialist' }}</button>
        }
      </div>

      @if (error(); as e) {
        <div class="notice bad" role="alert" style="margin-top: 10px">{{ e }}</div>
      }

      @if (run(); as r) {
        @if (staff() && r.recognition; as g) {
          <p class="small" style="margin: 10px 0 0">
            <span class="tag" [class.ok]="g.path !== 'SLOW' && !r.playbook?.fellBack" [class.warn]="r.playbook?.fellBack"
                  [class.plain]="g.path === 'SLOW'">{{ pathLabel(r) }}</span>
            @if (g.playbookId) {
              <a routerLink="/playbooks">{{ g.playbookId }}</a> {{ g.title }} <span class="muted">({{ g.similarity }} similar)</span>
            }
            <span class="muted">· {{ r.playbook ? r.playbook.note : g.reason }}{{ g.shadow ? ' Shadow mode: the full pipeline ran anyway.' : '' }}
              @if (r.modelCalls) { · {{ r.modelCalls }} model {{ r.modelCalls === 1 ? 'call' : 'calls' }} }</span>
          </p>
          @if (r.spotCheck; as sc) {
            <p class="small" style="margin: 4px 0 0">
              <span class="tag" [class.ok]="sc.agreed" [class.bad]="!sc.agreed && !sc.inconclusive" [class.plain]="sc.inconclusive">Spot check{{ sc.agreed ? ' agreed' : sc.inconclusive ? ': inconclusive' : ' disagreed' }}</span>
              <span class="muted">{{ sc.detail }} ({{ r.spotCheckCalls }} extra model calls, after the requester was answered)</span>
            </p>
          }
        }
        @if (staff() && r.critique && r.plan) {
          <div class="cols">
            <div>
              <h3 class="small-title muted">{{ r.plan.source === 'playbook' ? 'Plan from playbook ' + r.playbook?.id : 'Plan from the explorer' }}{{ r.revisions ? ' · best of ' + (r.revisions + 1) + ' attempts' : '' }}</h3>
              @if (r.plan.interpretation) {
                <p style="margin: 4px 0"><b>Interpretation:</b> {{ r.plan.interpretation }}</p>
              }
              @if (r.plan.steps.length) {
                <ol class="plan">
                  @for (s of r.plan.steps; track $index) {
                    <li>
                      <span class="kind" [class.ACTION]="s.type === 'ACTION'">{{ s.type === 'ACTION' ? 'action' : s.type === 'USER' ? 'requester' : 'staff' }}</span>
                      {{ s.text }}
                      @for (c of s.cites; track c) {
                        <a class="cite" [routerLink]="[c.startsWith('KB') ? '/kb' : '/tickets', c]">{{ c }}</a>
                      }
                    </li>
                  }
                </ol>
              } @else if (r.plan.question) {
                <p class="muted">Asked the requester: {{ r.plan.question }}</p>
              }
              @if (r.plan.source === 'fallback') {
                <p class="muted small">The model was unavailable, so this plan copies the best matching source.</p>
              }
            </div>
            <div>
              <h3 class="small-title muted">{{ r.plan.source === 'playbook' ? 'Trust (no critic on the Reflex path)' : 'Critic' }}</h3>
              @if (r.plan.source !== 'playbook') {
              <div>
                <span class="score">{{ r.critique.score }}</span><span class="muted"> / 5</span>
                <span class="dots" aria-hidden="true">@for (i of [1, 2, 3, 4, 5]; track i) {<span [class.on]="i <= r.critique.score"></span>}</span>
                <span class="muted small" style="margin-left: 8px">evidence allows {{ r.critique.evidenceCap }}{{ r.critique.llmScore !== null ? ', model said ' + r.critique.llmScore : ', model unavailable' }}</span>
              </div>
              }
              <ul class="signals">
                @for (s of r.critique.signals; track $index) {
                  <li><span [class.ok]="s.ok" [class.bad]="!s.ok">{{ s.ok ? '✓' : '✗' }}</span> <b>{{ s.name }}:</b> {{ s.detail }}{{ !s.ok && s.cap ? ' (caps at ' + s.cap + ')' : '' }}</li>
                }
                @for (i of r.critique.issues; track $index) {
                  <li><span class="bad">!</span> {{ i }}</li>
                }
                @for (i of r.critique.strengths; track $index) {
                  <li><span class="ok">+</span> {{ i }}</li>
                }
                @for (g of r.critique.gaps; track $index) {
                  <li><span class="bad">?</span> Missing: {{ g }}</li>
                }
              </ul>
              @if (r.research.length) {
                <h3 class="small-title muted" style="margin-top: 12px">Research loops</h3>
                <ol class="plan">
                  @for (x of r.research; track x.loop) {
                    <li>Searched for <i>{{ x.queries.join(' · ') }}</i>: {{ x.newSources }} new sources, scored {{ x.score }}/5</li>
                  }
                </ol>
              }
            </div>
          </div>
        }

        @if (r.actions.length) {
          <h3 class="small-title muted" style="margin-top: 14px">Actions</h3>
          @for (a of r.actions; track a.action) {
            <div class="action">
              <b>{{ a.label }}</b> · <span [class.ok]="a.status === 'VERIFIED'" [class.bad]="a.status === 'FAILED' || a.status === 'BLOCKED' || a.status === 'REJECTED'">{{ actionLabel(a.status) }}</span>
              @if (staff()) {
                @if (a.detail) { <div>{{ a.detail }} {{ a.verification }}</div> }
                @if (a.reason && a.status !== 'VERIFIED') { <div class="muted">{{ a.reason }}</div> }
                @if (a.decidedBy) { <div class="muted">Approved or rejected by {{ a.decidedBy }}</div> }
                <ul class="checks">
                  @for (c of a.checks; track c.name) {
                    <li><span [class.ok]="c.ok" [class.bad]="!c.ok">{{ c.ok ? '✓' : '✗' }}</span> {{ c.name }}: {{ c.detail }}</li>
                  }
                </ul>
              }
            </div>
          }
        }

        @if (staff() && r.status === 'AWAITING_APPROVAL') {
          <div class="approve">
            <b>Approve these actions for {{ ticket().requester ?? 'the requester' }}?</b>
            <input #rr type="text" placeholder="Reason, if you reject" (input)="reason.set(rr.value)" />
            <button type="button" class="btn primary" [disabled]="acting()" (click)="approve()">Approve and run</button>
            <button type="button" class="btn danger" [disabled]="acting()" (click)="reject()">Reject and take it</button>
          </div>
        }

        @if (requester() && r.status === 'AWAITING_REQUESTER' && !r.awaitingReply) {
          <div class="confirm">
            <b>Did the steps in the comments fix it?</b>
            <button type="button" class="btn primary" [disabled]="acting()" (click)="confirm(true)">Yes, it's fixed</button>
            <button type="button" class="btn" [disabled]="acting()" (click)="confirm(false)">No, I still need help</button>
          </div>
        }
        @if (requester() && r.status === 'AWAITING_REQUESTER' && r.awaitingReply) {
          <p class="notice warn" style="margin-top: 12px">The AI specialist asked you a question. Reply in the comments below.</p>
        }

        <details [open]="staff()" style="margin-top: 12px">
          <summary class="muted">Timeline · started {{ r.startedAt | date: 'MMM d, HH:mm:ss' }}{{ r.trigger ? ' · ' + r.trigger : '' }}</summary>
          <ol class="timeline">
            @for (s of r.steps; track $index) {
              <li>
                <span class="role" [class]="'role ' + s.role">{{ roleLabels[s.role] }}</span>
                <span><b>{{ s.title }}</b>@if (s.detail) {<div class="detail">{{ s.detail }}</div>}</span>
                <span class="muted small num">{{ s.millis ? (s.millis / 1000).toFixed(1) + ' s' : '' }}</span>
              </li>
            }
          </ol>
        </details>
      }
    </section>
  `,
})
export class AgentPanel implements OnDestroy {
  private readonly api = inject(Api);
  readonly ticket = input.required<Ticket>();
  readonly staff = input(false);
  readonly requester = input(false);
  /** Emitted when the run changes the ticket, so the page reloads it and the journal. */
  readonly changed = output<void>();

  readonly roleLabels = ROLE_LABELS;
  readonly run = signal<AgentRun | null>(null);
  readonly busy = signal(false);
  readonly acting = signal(false);
  readonly error = signal<string | null>(null);
  readonly reason = signal('');
  private timer: ReturnType<typeof setTimeout> | undefined;
  private lastSeen = '';

  constructor() {
    effect(() => {
      const t = this.ticket();
      untracked(() => void this.poll(t.number));
    });
  }

  ngOnDestroy() {
    clearTimeout(this.timer);
  }

  done() {
    const s = this.ticket().state;
    return s === 'RESOLVED' || s === 'CLOSED';
  }

  pathLabel(r: AgentRun) {
    const g = r.recognition!;
    if (r.playbook) return r.playbook.fellBack ? 'Playbook didn\'t fit' : 'Used a playbook';
    if (g.path === 'SLOW') return 'Full pipeline';
    return g.shadow ? (g.path === 'REFLEX' ? 'Would use Reflex' : 'Would use Assisted') : 'Recognised';
  }

  statusLabel(s: RunStatus) {
    return RUN_STATUS_LABELS[s];
  }

  actionLabel(s: string) {
    return {
      PENDING_APPROVAL: 'waiting for approval', VERIFIED: 'done and verified', UNVERIFIED: 'done, not verified',
      FAILED: 'failed', SKIPPED: 'not needed', BLOCKED: 'not allowed', REJECTED: 'rejected',
    }[s] ?? s;
  }

  /** Polls while the AI works, then tells the page once, so comments and the ticket refresh. */
  private async poll(number: string) {
    clearTimeout(this.timer);
    try {
      const r = await this.api.agentRun(number);
      this.busy.set(r.busy || r.run?.status === 'RUNNING');
      this.run.set(r.run);
      const seen = `${r.run?.id}:${r.run?.status}:${r.run?.steps.length}`;
      if (this.lastSeen && seen !== this.lastSeen) this.changed.emit();
      this.lastSeen = seen;
      const waiting = this.busy() || r.run?.status === 'AWAITING_APPROVAL' || r.run?.status === 'AWAITING_REQUESTER';
      this.timer = setTimeout(() => void this.poll(number), this.busy() ? 1500 : waiting ? 5000 : 15000);
    } catch (err) {
      this.error.set(errorMessage(err));
    }
  }

  async sendToAi() {
    await this.act(() => this.api.assignTicket(this.ticket().number, 'ai'));
  }

  async approve() {
    await this.act(() => this.api.approveActions(this.ticket().number));
  }

  async reject() {
    await this.act(() => this.api.rejectActions(this.ticket().number, this.reason()));
  }

  async confirm(fixed: boolean) {
    await this.act(() => this.api.confirmFix(this.ticket().number, fixed));
  }

  private async act(fn: () => Promise<unknown>) {
    this.acting.set(true);
    this.error.set(null);
    try {
      await fn();
      this.changed.emit();
      await this.poll(this.ticket().number);
    } catch (err) {
      this.error.set(errorMessage(err));
    } finally {
      this.acting.set(false);
    }
  }
}
