import { Component, ElementRef, OnDestroy, computed, inject, input, signal, effect, untracked, viewChild } from '@angular/core';
import { DatePipe } from '@angular/common';
import { Router, RouterLink } from '@angular/router';
import { marked } from 'marked';
import {
  Api, AuthStore, Call, CATEGORY_LABELS, IncidentResult, PRIORITY_LABELS, STATE_LABELS, StatusStore, SuggestStats, Ticket, age,
  errorMessage,
} from './api';
import { AgentPanel } from './agent-panel';
import { JournalPanel } from './journal-panel';
import { TracePanel } from './trace-panel';

// Also catches "[past incident INC0010001]", since small models sometimes add words inside the brackets.
const CITE = /\[(?:[A-Za-z][a-z]*(?:\s+[a-z]+)*\s+)?((?:[A-Z]{2,4}\d{4,})(?:\s*,\s*[A-Z]{2,4}\d{4,})*)\]/g;

@Component({
  selector: 'app-ticket-page',
  imports: [DatePipe, RouterLink, AgentPanel, JournalPanel, TracePanel],
  styles: [`
    .t-head { display: flex; justify-content: space-between; align-items: flex-start; gap: 16px; flex-wrap: wrap; margin: 4px 0 16px; }
    .t-title { min-width: 0; flex: 1 1 420px; }
    .t-title h1 { font-size: 22px; margin: 6px 0 0; overflow-wrap: anywhere; }
    .t-tags { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; font-size: 13px; }
    .t-actions { display: flex; gap: 8px; flex-wrap: wrap; }
    .t-layout { display: grid; grid-template-columns: minmax(0, 1fr) 300px; gap: 20px; align-items: start; }
    .t-layout.full { grid-template-columns: minmax(0, 1fr); }
    .t-main > :first-child { margin-top: 0; }
    .t-aside { position: sticky; top: 20px; }
    .t-aside .card { margin-top: 0; }
    .section-label { font-size: 13px; font-weight: 600; color: var(--muted); text-transform: uppercase; letter-spacing: 0.05em; margin: 0 0 8px; }
    .resolution-card { border-left: 3px solid var(--ok); }
    .resolution-card .card-head { margin-bottom: 4px; }
    .facts { display: grid; grid-template-columns: 96px minmax(0, 1fr); gap: 8px 10px; margin: 0; font-size: 14px; }
    .facts dt { color: var(--muted); font-size: 13px; }
    .facts dd { margin: 0; overflow-wrap: anywhere; }
    .access-box { display: flex; flex-direction: column; gap: 4px; margin-top: 12px; padding-top: 12px; border-top: 1px solid var(--line); }
    .close-box { border-left: 3px solid var(--accent); margin-top: 0; margin-bottom: 16px; }
    .close-box h2 { margin-bottom: 4px; }
    @media (max-width: 980px) {
      .t-layout { grid-template-columns: minmax(0, 1fr); }
      .t-aside { position: static; order: -1; }
    }
  `],
  template: `
    <div class="page wide">
      <p class="crumbs"><a routerLink="/tickets">{{ auth.staff() ? 'Tickets' : 'My tickets' }}</a> / {{ number() }}</p>

      @if (error(); as e) {
        <div class="notice bad" role="alert">{{ e }}</div>
      }

      @if (ticket(); as t) {
        <header class="t-head">
          <div class="t-title">
            <div class="t-tags">
              <span class="num muted">{{ t.number }}</span>
              <span class="tag" [class.warn]="!done()" [class.ok]="t.state === 'RESOLVED'" [class.plain]="t.state === 'CLOSED'">{{ stateLabels[t.state] }}</span>
              @if (t.priority) {
                <span class="tag" [class.warn]="t.priority === 'P1' || t.priority === 'P2'" [class.plain]="t.priority === 'P3' || t.priority === 'P4'">{{ t.priority }} {{ priorityLabels[t.priority] }}</span>
              }
              @if (t.access?.restricted) {
                <span class="tag warn" [title]="'Only the requester, the assignee and these groups can see this ticket or find it in search. ' + t.access.reasons.join('; ')">Restricted</span>
              }
            </div>
            <h1>{{ t.shortDescription }}</h1>
          </div>
          <div class="t-actions">
            @if (done()) {
              <button type="button" class="btn primary" (click)="reopen()">Reopen ticket</button>
            }
            @if (t.state !== 'CLOSED' || auth.staff()) {
              <button type="button" class="btn" (click)="journal()?.pickFiles()">Attach files</button>
            }
            @if (isRequester() && t.state !== 'CLOSED') {
              <button type="button" class="btn" (click)="closing.set(!closing())" [attr.aria-expanded]="closing()">Close ticket</button>
            }
            @if (auth.staff() && !done() && t.assignedTo !== auth.person()?.id) {
              <button type="button" class="btn" (click)="takeIt()">Assign to me</button>
            }
          </div>
        </header>

        @if (closing()) {
          <section class="card close-box">
            <h2>Close this ticket?</h2>
            <p class="muted small">Close it if you no longer need help. Tell the support team why, so they know it's sorted. You can reopen it later.</p>
            <textarea #why class="plain" rows="2" maxlength="2000" placeholder="For example: it started working again after a restart"
                      [value]="closeReason()" (input)="closeReason.set(why.value)"></textarea>
            <div class="row" style="margin-top: 8px">
              <button type="button" class="btn primary" [disabled]="saving()" (click)="closeTicket()">Close ticket</button>
              <button type="button" class="btn" (click)="closing.set(false)">Cancel</button>
            </div>
          </section>
        }

        <div class="t-layout" [class.full]="auth.staff() && tab() === 'trace'">
          <div class="t-main">
            <section class="card">
              <h2 class="section-label">Description</h2>
              <p class="ticket-desc">{{ t.description || 'No description.' }}</p>
            </section>

            @if (done() && t.resolution) {
              <section class="card resolution-card">
                <div class="card-head">
                  <h2 class="section-label">Resolution</h2>
                  <span class="muted small">{{ t.resolvedAt | date: 'medium' }}{{ t.assignmentGroup ? ' · ' + t.assignmentGroup : '' }}</span>
                </div>
                <p class="ticket-desc">{{ t.resolution }}</p>
                <p class="muted small" style="margin: 10px 0 0">Not fixed? Use <b>Reopen ticket</b> at the top, and a person will pick it up.
                  @if (auth.staff()) {
                    · <button type="button" class="link" [disabled]="drafting()" (click)="draft()">{{ drafting() ? 'Drafting article…' : 'Draft a knowledge article from this fix' }}</button>
                  }
                </p>
              </section>
            } @else if (t.state === 'CLOSED') {
              <div class="notice info">Closed {{ t.resolvedAt | date: 'medium' }} without a fix. The reason is in the activity below. Reopen it if you need help again.</div>
            }

            @if (auth.staff()) {
              <div class="seg tabs" role="tablist" aria-label="Ticket views">
                <button type="button" role="tab" [class.on]="tab() === 'work'" [attr.aria-selected]="tab() === 'work'" (click)="tab.set('work')">AI specialist &amp; activity</button>
                <button type="button" role="tab" [class.on]="tab() === 'trace'" [attr.aria-selected]="tab() === 'trace'" (click)="tab.set('trace')">Execution trace</button>
              </div>
            }
            @if (auth.staff() && tab() === 'trace') {
              <app-trace-panel [number]="t.number" [refresh]="journalTick()" />
            } @else {
              <app-agent-panel [ticket]="t" [staff]="auth.staff()" [requester]="isRequester()" (changed)="reloadTicket()" />
              <app-journal-panel [number]="t.number" [staff]="auth.staff()" [closed]="t.state === 'CLOSED'" [requester]="isRequester()"
                                 [refresh]="journalTick()" (posted)="reloadTicket()" />
            }

        @if (auth.staff() && tab() === 'work') {
        <section class="answer" aria-live="polite" aria-label="Suggested resolution">
          <div class="card-head">
            <h2>Explore sources yourself</h2>
            <div class="controls tight">
              <label title="Have the LLM write extra search queries for the ticket"><input #rw type="checkbox" class="toggle" [checked]="rewrite()" (change)="rewrite.set(rw.checked)" /> Query rewriting</label>
              <label title="Add synonyms and related terms to keyword search"><input #ex type="checkbox" class="toggle" [checked]="expand()" (change)="expand.set(ex.checked)" /> Expansion</label>
              <label title="Score candidates with the cross-encoder"><input #rr type="checkbox" class="toggle" [checked]="rerank()" (change)="rerank.set(rr.checked)" /> Rerank</label>
              <label title="Favor recently resolved incidents"><input #rc type="checkbox" class="toggle" [checked]="recency()" (change)="recency.set(rc.checked)" /> Recency</label>
              @if (busy()) {
                <button type="button" class="btn" (click)="stop()">Stop</button>
              } @else {
                <button type="button" class="btn primary" (click)="suggest()">{{ answer() ? 'Run again' : 'Find resolution' }}</button>
              }
            </div>
          </div>

          @if (answer()) {
            <div class="prose" [innerHTML]="answerHtml()" (click)="citeClick($event)"></div>
          } @else if (busy()) {
            <p class="muted">{{ result() ? 'Writing steps from the best matches…' : 'Rewriting the query and searching past incidents…' }}</p>
          } @else {
            <p class="muted">Run the RAG search yourself: knowledge articles and past resolved incidents, ranked by
              relevance and recency, with suggested steps. The AI specialist uses the same search.</p>
          }
          @if (stats()?.unknownCitations?.length) {
            <div class="notice warn">
              The answer cites {{ stats()!.unknownCitations!.join(', ') }}, which isn't one of the retrieved incidents.
              The model may have made it up, so check those steps before using them.
            </div>
          }
          @if (stats(); as s) {
            <p class="answer-meta muted num">
              {{ s.model }} · based on {{ s.articles ? s.articles + (s.articles === 1 ? ' article and ' : ' articles and ') : '' }}{{ s.incidents }} incidents
              @if (s.contextCharsBefore && s.contextChars !== undefined && s.contextChars < s.contextCharsBefore) {
                · context compressed {{ s.contextCharsBefore.toLocaleString() }} → {{ s.contextChars.toLocaleString() }} chars
              }
              @if (s.outputTokens && s.evalMillis) {
                · {{ s.outputTokens }} tokens at {{ ((s.outputTokens * 1000) / s.evalMillis).toFixed(1) }}/s
              }
            </p>
            @if (s.context) {
              <details class="context-box">
                <summary>Show context sent to the model</summary>
                <pre>{{ s.context }}</pre>
              </details>
            }
          }
        </section>

        @if (result(); as res) {
          @if (!res.knowledge.covered && !busy()) {
            <div class="kb-gap" role="status">
              <div>
                <b>No published knowledge article covers this issue.</b>
                <span class="muted">{{ gapDetail(res) }} Documenting the fix lets the next person solve it without a ticket.</span>
              </div>
              <button type="button" class="btn" [disabled]="drafting()" (click)="draft()">
                {{ drafting() ? 'Drafting…' : 'Draft knowledge article' }}
              </button>
            </div>
          }
        }

        @for (w of result()?.warnings ?? []; track w) {
          <div class="notice warn">{{ w }}</div>
        }

        @if (result(); as res) {
          @if (res.queries.length > 1) {
            <div class="queries">
              <span class="muted">Searched for:</span>
              @for (q of res.queries; track $index) {
                <span class="chip static" [class.on]="$index === 0" [title]="$index === 0 ? 'The ticket as written' : 'Rewritten by the LLM'">{{ $index === 0 ? 'Ticket text' : q }}</span>
              }
            </div>
          }
          @if (res.expansions.length) {
            <div class="queries">
              <span class="muted">Expanded with:</span>
              @for (e of res.expansions; track e) {
                <span class="chip static">{{ e }}</span>
              }
            </div>
          }
          <div class="trace" aria-label="Pipeline timing">
            @for (st of res.trace; track st.name) {
              <span class="stage" [title]="st.detail ?? ''"><b>{{ st.name }}</b> <span class="num">{{ st.results }} · {{ st.millis }} ms</span></span>
            }
            <span class="stage total"><b>Total</b> <span class="num">{{ res.totalMillis }} ms</span></span>
          </div>
          @if (res.scoring.recency) {
            <p class="muted small scoring-note">
              Score = relevance
              @if (res.scoring.metadataMode === 'BOOST' && hasMetadata()) {
                × (1 − {{ res.scoring.metadataWeight }} + {{ res.scoring.metadataWeight }} × metadata match)
              }
              × (1 − {{ res.scoring.weight }} + {{ res.scoring.weight }} × recency), where recency halves every
              {{ res.scoring.halfLifeDays }} days.
            </p>
          }

          @if (res.articles.length) {
            <h2 class="section-title">Knowledge articles</h2>
            <ol class="hits">
              @for (a of res.articles; track a.number) {
                <li class="hit kb-hit" [id]="'inc-' + a.number" [class.flash]="flash() === a.number">
                  <div class="hit-head">
                    <span class="rank num">{{ a.rank }}</span>
                    <a class="hit-title" [routerLink]="['/kb', a.number]">{{ a.title }}</a>
                    <span class="muted num">{{ a.number }}</span>
                    @if (stats()?.usedArticles?.includes(a.number)) {
                      <span class="tag">In answer</span>
                    }
                    @if (res.knowledge.covered && res.knowledge.bestArticle === a.number) {
                      <span class="tag ok">Covers this issue</span>
                    }
                    @if (a.change; as ch) {
                      <span class="tag warn" [title]="'Last updated before this change on ' + (ch.effectiveAt | date: 'mediumDate') + '. Still used, but the AI is told to prefer a current incident where they disagree.'">Review: changed since</span>
                    }
                  </div>
                  <div class="hit-path muted">
                    Knowledge article · published · updated {{ a.updatedAt | date: 'mediumDate' }} ({{ age(a.ageDays) }}){{ a.product ? ' · ' + a.product : '' }}
                  </div>
                  @if (expanded() === a.number) {
                    @if (a.symptoms) {
                      <p class="hit-snippet"><b>Applies when:</b> {{ a.symptoms }}</p>
                    }
                    <p class="hit-full">{{ a.steps }}</p>
                  } @else {
                    <p class="hit-snippet">{{ a.symptoms ?? a.steps }}</p>
                  }
                  <div class="hit-foot">
                    <span class="score num"><b>Score {{ a.score.toFixed(3) }}</b></span>
                    <span class="score num" [title]="a.rerankScore !== null ? 'Cross-encoder relevance, 0 to 1' : 'Fused score scaled to 0 to 1 (reranker off)'">Relevance {{ a.relevance.toFixed(3) }}</span>
                    @if (a.metadataMatch !== null) {
                      <span class="score num">Metadata {{ a.metadataMatch.toFixed(2) }}</span>
                    }
                    <span class="score num" title="Articles are maintained, so their age counts for less than an incident's">Recency {{ a.recency.toFixed(2) }}</span>
                    <span class="score num">BM25 {{ a.keywordRank !== null ? '#' + a.keywordRank : '–' }}</span>
                    <span class="score num">Vector {{ a.vectorRank !== null ? '#' + a.vectorRank : '–' }}</span>
                    @if (a.expansionMatch) {
                      <span class="score">via expansion</span>
                    }
                    <button type="button" class="link" (click)="expanded.set(expanded() === a.number ? null : a.number)">
                      {{ expanded() === a.number ? 'Hide steps' : 'Show steps' }}
                    </button>
                  </div>
                </li>
              }
            </ol>
          }

          <h2 class="section-title">{{ res.hits.length ? res.hits.length + ' similar resolved incidents' : '' }}</h2>
          @if (!res.hits.length && !busy()) {
            <div class="empty small"><p>No similar resolved incidents. An agent needs to look at this one.</p></div>
          }
          <ol class="hits">
            @for (h of res.hits; track h.number) {
              <li class="hit" [id]="'inc-' + h.number" [class.flash]="flash() === h.number">
                <div class="hit-head">
                  <span class="rank num">{{ h.rank }}</span>
                  <span class="hit-title">{{ h.shortDescription }}</span>
                  <a class="muted num" [routerLink]="['/tickets', h.number]">{{ h.number }}</a>
                  @if (stats()?.used?.includes(h.number)) {
                    <span class="tag">In answer</span>
                  } @else if (mergedInto(h.number); as m) {
                    <span class="tag plain" title="Same fix as an incident already in the answer, so it was merged">Same fix as {{ m }}</span>
                  } @else if (stats()?.heldBack?.includes(h.number)) {
                    <span class="tag plain" title="A published article covers this issue, so the answer follows the article. Change this under Settings > Knowledge base > Article priority.">Held back: article covers this</span>
                  } @else if (stats()?.supersededBy?.[h.number]; as by) {
                    <span class="tag warn" title="Outdated, and a current incident covers the same problem, so it was left out of the answer">Superseded by {{ by }}</span>
                  }
                  @if (h.change; as ch) {
                    <span class="tag warn" [title]="'Resolved before this change on ' + (ch.effectiveAt | date: 'mediumDate') + ', so its score keeps ' + (1 - res.scoring.changeWeight).toFixed(2) + ' and the AI is told not to present it as the fix'">Before change: {{ ch.title }}</span>
                  }
                  @if (res.scoring.recency && h.relevanceRank > h.rank) {
                    <span class="tag ok" title="Recency moved this up">↑ from #{{ h.relevanceRank }}</span>
                  } @else if (res.scoring.recency && h.relevanceRank < h.rank) {
                    <span class="tag warn" title="Older, so recency moved this down">↓ from #{{ h.relevanceRank }}</span>
                  }
                </div>
                <div class="hit-path muted">
                  Resolved {{ h.resolvedAt | date: 'mediumDate' }} ({{ age(h.ageDays) }}){{ h.assignmentGroup ? ' · ' + h.assignmentGroup : '' }}{{ h.product ? ' · ' + h.product : '' }}{{ h.location ? ' · ' + h.location : '' }}
                </div>
                <p class="hit-snippet"><b>Resolution:</b> {{ h.resolution }}</p>
                @if (expanded() === h.number && h.description) {
                  <p class="hit-full"><b>Problem:</b> {{ h.description }}</p>
                }
                <div class="hit-foot">
                  <span class="score num" title="Final score after recency"><b>Score {{ h.score.toFixed(3) }}</b></span>
                  <span class="score num" [title]="h.rerankScore !== null ? 'Cross-encoder relevance, 0 to 1' : 'Fused score scaled to 0 to 1 (reranker off)'">
                    Relevance {{ h.relevance.toFixed(3) }}
                  </span>
                  @if (h.metadataMatch !== null) {
                    <span class="score num" title="Product, location and group: 1 = all match, 0.5 = unknown, 0 = different">Metadata {{ h.metadataMatch.toFixed(2) }}</span>
                  }
                  <span class="score num meter-wrap" title="Recency factor, 1 = resolved today">
                    Recency {{ h.recency.toFixed(2) }} <span class="meter"><span [style.width.%]="h.recency * 100"></span></span>
                  </span>
                  <span class="score num" title="Best position in keyword results across all queries">BM25 {{ h.keywordRank !== null ? '#' + h.keywordRank : '–' }}</span>
                  <span class="score num" title="Best position in vector results across all queries">Vector {{ h.vectorRank !== null ? '#' + h.vectorRank : '–' }}</span>
                  @if (res.queries.length > 1) {
                    <span class="score num" title="How many of the queries found it">{{ h.matchedQueries }}/{{ res.queries.length }} queries</span>
                  }
                  @if (h.expansionMatch) {
                    <span class="score" title="Matched one of the expansion terms">via expansion</span>
                  }
                  @if (h.description) {
                    <button type="button" class="link" (click)="expanded.set(expanded() === h.number ? null : h.number)">
                      {{ expanded() === h.number ? 'Hide problem' : 'Show problem' }}
                    </button>
                  }
                </div>
              </li>
            }
          </ol>
        }

        @if (!done()) {
          <section class="card">
            <h2>Resolve this ticket</h2>
            <p class="muted small">Once resolved, this ticket becomes a past incident that helps with future tickets.</p>
            <textarea #rn class="plain" rows="5" placeholder="What fixed it, as steps someone else could follow" [value]="notes()" (input)="notes.set(rn.value)"></textarea>
            <div class="row" style="margin-top: 8px">
              <input #grp type="text" placeholder="Assignment group (optional)" [value]="group()" (input)="group.set(grp.value)" />
              <button type="button" class="btn" [disabled]="!answer() || busy()" (click)="notes.set(plainAnswer())">Use suggested steps</button>
              <button type="button" class="btn primary" [disabled]="!notes().trim() || saving()" (click)="resolve()">Resolve ticket</button>
            </div>
          </section>
        }
        }
          </div>

          @if (!(auth.staff() && tab() === 'trace')) {
          <aside class="t-aside">
            <section class="card">
              <h2 class="section-label">Details</h2>
              <dl class="facts">
                <dt>State</dt><dd>{{ stateLabels[t.state] }}</dd>
                <dt>Priority</dt><dd>{{ t.priority ? t.priority + ' ' + priorityLabels[t.priority] : '–' }}</dd>
                <dt>Category</dt><dd>{{ labels[t.category] }}{{ t.subCategory ? ' › ' + t.subCategory : '' }}</dd>
                @if (t.product) { <dt>Product</dt><dd>{{ t.product }}</dd> }
                @if (t.location) { <dt>Location</dt><dd>{{ t.location }}</dd> }
                <dt>Group</dt><dd>{{ t.assignmentGroup || '–' }}</dd>
                <dt>Assigned to</dt><dd>{{ assigneeName() }}</dd>
                <dt>Requester</dt><dd>{{ t.requester || '–' }}</dd>
                @if (interactions().length) {
                  <dt>Interaction</dt>
                  <dd>@for (i of interactions(); track i.id) { <div><a [routerLink]="['/interactions', i.number]">{{ i.number }}</a> <span class="muted small">call</span></div> }</dd>
                }
                <dt>Opened</dt><dd>{{ t.openedAt | date: 'MMM d, y, h:mm a' }}</dd>
                @if (t.resolvedAt && done()) {
                  <dt>{{ t.state === 'CLOSED' ? 'Closed' : 'Resolved' }}</dt><dd>{{ t.resolvedAt | date: 'MMM d, y, h:mm a' }}</dd>
                }
                <dt>Visibility</dt>
                <dd>{{ t.access?.restricted ? 'Restricted to ' + t.access.groups.join(', ') : 'All support staff' }}
                  @if (auth.staff()) { <button type="button" class="link small" (click)="editAccess()">{{ accessOpen() ? 'Close' : 'Change' }}</button> }
                </dd>
              </dl>
              @if (accessOpen() && auth.staff()) {
                <div class="access-box">
                  <label class="small"><input type="radio" name="acc" [checked]="!accessRestricted()" (change)="accessRestricted.set(false)" /> All support staff</label>
                  <label class="small"><input type="radio" name="acc" [checked]="accessRestricted()" (change)="accessRestricted.set(true)" /> Only the requester, the assignee and these groups:</label>
                  @if (accessRestricted()) {
                    <div class="chips" style="margin: 6px 0">
                      @for (g of allGroups(); track g) {
                        <button type="button" class="chip" [class.on]="accessGroups().includes(g)" (click)="toggleGroup(g)">{{ g }}</button>
                      }
                    </div>
                  }
                  <p class="muted small" style="margin: 6px 0">Restricted tickets are left out of everyone else's lists and searches, the AI specialist's included.</p>
                  <button type="button" class="btn" [disabled]="saving() || (accessRestricted() && !accessGroups().length)" (click)="saveAccess()">Save access</button>
                </div>
              }
            </section>
          </aside>
          }
        </div>
      } @else if (!error()) {
        <p class="muted">Loading…</p>
      }
    </div>
  `,
})
export class TicketPage implements OnDestroy {
  private readonly api = inject(Api);
  private readonly store = inject(StatusStore);
  private readonly host = inject(ElementRef<HTMLElement>);
  private readonly router = inject(Router);
  readonly auth = inject(AuthStore);
  readonly priorityLabels = PRIORITY_LABELS;
  readonly journalTick = signal(0);
  /** Staff only: the working view, or the AI specialist's execution trace. */
  readonly tab = signal<'work' | 'trace'>('work');
  private readonly names = new Map<string, string>([['AI0001', 'the AI specialist']]);

  /** Bound from the route parameter. */
  readonly number = input.required<string>();

  readonly labels = CATEGORY_LABELS;
  readonly stateLabels = STATE_LABELS;
  readonly age = age;

  readonly ticket = signal<Ticket | null>(null);
  readonly error = signal<string | null>(null);
  readonly result = signal<IncidentResult | null>(null);
  readonly answer = signal('');
  readonly stats = signal<SuggestStats | null>(null);
  readonly busy = signal(false);
  readonly expanded = signal<string | null>(null);
  readonly flash = signal<string | null>(null);
  readonly notes = signal('');
  readonly group = signal('');
  readonly saving = signal(false);
  readonly accessOpen = signal(false);
  /** The requester's "close this ticket" panel. */
  readonly closing = signal(false);
  /** Calls that opened this incident, for staff. */
  readonly interactions = signal<Call[]>([]);
  readonly closeReason = signal('');
  readonly journal = viewChild(JournalPanel);
  readonly accessRestricted = signal(false);
  readonly accessGroups = signal<string[]>([]);
  readonly allGroups = signal<string[]>([]);

  readonly rewrite = signal(true);
  readonly expand = signal(true);
  readonly rerank = signal(true);
  readonly recency = signal(true);

  private controller: AbortController | null = null;

  readonly done = computed(() => {
    const s = this.ticket()?.state;
    return s === 'RESOLVED' || s === 'CLOSED';
  });

  readonly answerHtml = computed(() => {
    const html = marked.parse(this.answer(), { async: false }) as string;
    const known = new Set([...(this.result()?.hits ?? []), ...(this.result()?.articles ?? [])].map((h) => h.number));
    // Angular sanitizes this on binding. Citations become in-page links to the incident cards, and a number that
    // wasn't retrieved is marked, since the model made it up.
    return html.replace(CITE, (_, nums: string) =>
      nums
        .split(',')
        .map((n) => n.trim())
        .map((n) =>
          known.has(n) ? `<a class="cite" role="button">${n}</a>` : `<span class="cite bad" title="Not a retrieved incident">${n}?</span>`,
        )
        .join(''),
    );
  });

  constructor() {
    effect(() => {
      const cfg = this.store.settings()?.['incidents'];
      if (cfg) {
        untracked(() => {
          this.rewrite.set(cfg.rewriteEnabled);
          this.expand.set(cfg.expansionEnabled);
          this.rerank.set(cfg.rerankEnabled);
          this.recency.set(cfg.recencyEnabled);
        });
      }
    });
    effect(() => {
      const n = this.number();
      untracked(() => void this.load(n));
    });
  }

  ngOnDestroy() {
    this.controller?.abort();
  }

  private async load(number: string) {
    this.controller?.abort();
    this.ticket.set(null);
    this.result.set(null);
    this.answer.set('');
    this.stats.set(null);
    this.error.set(null);
    this.notes.set('');
    try {
      const t = await this.api.ticket(number);
      this.ticket.set(t);
      this.interactions.set([]);
      if (this.auth.staff()) {
        this.api.interactions(t.number).then((i) => this.interactions.set(i)).catch(() => undefined);
      }
      this.group.set(t.assignmentGroup ?? '');
      // No automatic RAG run: the AI specialist already searched, and a second model call would slow it down.
      if (this.auth.staff() && this.names.size === 1) {
        void this.api.org().then((o) => {
          o.people.forEach((r) => this.names.set(r.person.id, r.person.name));
          this.ticket.update((x) => (x ? { ...x } : x));
        }).catch(() => undefined);
      }
    } catch (err) {
      this.error.set(errorMessage(err));
    }
  }

  readonly isRequester = computed(() => !!this.ticket() && this.ticket()!.requesterId === this.auth.person()?.id);

  assigneeName() {
    const t = this.ticket();
    if (!t?.assignedTo) return 'nobody yet';
    if (t.assignedTo === this.auth.person()?.id) return 'you';
    return this.names.get(t.assignedTo) ?? (this.auth.staff() ? t.assignedTo : 'a member of the support team');
  }

  /** After the AI or the journal changed something: fresh ticket fields and journal entries. */
  async reloadTicket() {
    const t = this.ticket();
    if (!t) return;
    try {
      this.ticket.set(await this.api.ticket(t.number));
      this.journalTick.update((n) => n + 1);
    } catch (err) {
      this.error.set(errorMessage(err));
    }
  }

  async takeIt() {
    const t = this.ticket();
    if (!t) return;
    try {
      this.ticket.set(await this.api.assignTicket(t.number, 'me'));
      this.journalTick.update((n) => n + 1);
    } catch (err) {
      this.error.set(errorMessage(err));
    }
  }

  readonly hasMetadata = computed(() => !!(this.ticket()?.product || this.ticket()?.location));

  mergedInto(number: string): string | null {
    for (const [kept, merged] of Object.entries(this.stats()?.sameFix ?? {})) {
      if (merged.includes(number)) return kept;
    }
    return null;
  }

  plainAnswer() {
    return this.answer().trim();
  }

  stop() {
    this.controller?.abort();
  }

  async suggest() {
    const t = this.ticket();
    if (!t || this.busy()) return;
    this.busy.set(true);
    this.error.set(null);
    this.answer.set('');
    this.stats.set(null);
    this.result.set(null);
    this.controller = new AbortController();
    try {
      await this.api.suggest(
        {
          shortDescription: t.shortDescription,
          description: t.description ?? undefined,
          category: t.category,
          rewrite: this.rewrite(),
          expand: this.expand(),
          rerank: this.rerank(),
          recency: this.recency(),
          excludeNumber: t.number,
          product: t.product ?? undefined,
          location: t.location ?? undefined,
        },
        this.controller.signal,
        (event, data) => {
          if (event === 'sources') this.result.set(data);
          else if (event === 'token') this.answer.update((a) => a + data.t);
          else if (event === 'done') this.stats.set(data);
          else if (event === 'failure') this.error.set(data.error);
        },
      );
    } catch (err) {
      if ((err as Error).name !== 'AbortError') this.error.set(errorMessage(err));
    } finally {
      this.busy.set(false);
      this.controller = null;
    }
  }

  readonly drafting = signal(false);

  gapDetail(res: IncidentResult): string {
    if (!res.knowledge.searched) return 'There are no published articles to search yet.';
    if (res.knowledge.bestArticle && res.knowledge.bestRelevance !== null) {
      return `The closest, ${res.knowledge.bestArticle}, scored ${res.knowledge.bestRelevance.toFixed(2)}, below ${res.knowledge.threshold}.`;
    }
    return '';
  }

  /** Drafts an article from this ticket and similar incidents, then opens it for review. */
  async draft() {
    const t = this.ticket();
    if (!t) return;
    this.drafting.set(true);
    this.error.set(null);
    try {
      const r = await this.api.draftArticle({ ticketNumber: t.number });
      const note = r.warning ?? `Drafted from ${r.sources.join(', ')}. Check every step, then submit it for review or publish it.`;
      await this.router.navigate(['/kb', r.article.number], { state: { draftNote: note } });
    } catch (err) {
      this.error.set(errorMessage(err));
    } finally {
      this.drafting.set(false);
    }
  }

  async resolve() {
    const t = this.ticket();
    if (!t) return;
    this.saving.set(true);
    try {
      this.ticket.set(await this.api.resolveTicket(t.number, this.notes().trim(), this.group().trim() || undefined));
      this.journalTick.update((n) => n + 1);
    } catch (err) {
      this.error.set(errorMessage(err));
    } finally {
      this.saving.set(false);
    }
  }

  async closeTicket() {
    const t = this.ticket();
    if (!t) return;
    this.saving.set(true);
    try {
      this.ticket.set(await this.api.closeTicket(t.number, this.closeReason().trim()));
      this.closing.set(false);
      this.closeReason.set('');
      this.journalTick.update((n) => n + 1);
      this.error.set(null);
    } catch (err) {
      this.error.set(errorMessage(err));
    } finally {
      this.saving.set(false);
    }
  }

  async reopen() {
    const t = this.ticket();
    if (!t) return;
    try {
      this.ticket.set(await this.api.reopenTicket(t.number));
      this.journalTick.update((n) => n + 1);
    } catch (err) {
      this.error.set(errorMessage(err));
    }
  }

  citeClick(e: Event) {
    const el = e.target as HTMLElement;
    if (!el.classList?.contains('cite')) return;
    const n = el.textContent ?? '';
    const target = this.host.nativeElement.querySelector(`#inc-${CSS.escape(n)}`);
    if (target) {
      target.scrollIntoView({ behavior: 'smooth', block: 'center' });
      this.flash.set(n);
      setTimeout(() => this.flash.set(null), 1500);
    }
  }

  async editAccess() {
    if (this.accessOpen()) {
      this.accessOpen.set(false);
      return;
    }
    const t = this.ticket();
    if (!t) return;
    this.accessRestricted.set(!!t.access?.restricted);
    this.accessGroups.set([...(t.access?.groups ?? [])]);
    if (!this.allGroups().length) {
      try {
        this.allGroups.set((await this.api.org()).groups.map((g) => g.name));
      } catch (err) {
        this.error.set(errorMessage(err));
      }
    }
    this.accessOpen.set(true);
  }

  toggleGroup(g: string) {
    this.accessGroups.update((gs) => (gs.includes(g) ? gs.filter((x) => x !== g) : [...gs, g]));
  }

  async saveAccess() {
    const t = this.ticket();
    if (!t) return;
    this.saving.set(true);
    try {
      this.ticket.set(await this.api.setTicketAccess(t.number, this.accessRestricted(), this.accessRestricted() ? this.accessGroups() : []));
      this.accessOpen.set(false);
      this.journalTick.update((n) => n + 1);
    } catch (err) {
      this.error.set(errorMessage(err));
    } finally {
      this.saving.set(false);
    }
  }
}
