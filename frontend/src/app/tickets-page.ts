import { Component, OnDestroy, inject, signal } from '@angular/core';
import { DatePipe } from '@angular/common';
import { ActivatedRoute, Router, RouterLink } from '@angular/router';
import {
  Api, AuthStore, CATEGORY_LABELS, Category, IncidentHit, PRIORITY_LABELS, Priority, STATE_LABELS, Ticket, TicketState,
  TicketStats, Triage, age, errorMessage,
} from './api';

@Component({
  selector: 'app-tickets-page',
  imports: [DatePipe, RouterLink],
  template: `
    <div class="page">
      <div class="page-head">
        <div>
          <h1>{{ auth.staff() ? 'Tickets' : 'My tickets' }}</h1>
          <p class="muted lead">
            File a ticket with IT, HR or customer service. The AI specialist picks it up first: it checks knowledge
            articles and recently resolved incidents, fixes what it safely can, and passes the rest to a person.
          </p>
        </div>
        @if (auth.staff()) {
          <button type="button" class="btn" [class.primary]="!formOpen()" [attr.aria-expanded]="formOpen()" (click)="formOpen.set(!formOpen())">
            {{ formOpen() ? 'Close form' : 'New ticket' }}
          </button>
        }
      </div>

      @if (error(); as e) {
        <div class="notice bad" role="alert">{{ e }}</div>
      }

      @if (formOpen()) {
      <section class="card">
        <h2>New ticket</h2>
        <form class="ticket-form" (submit)="create($event)">
          <div class="seg" role="group" aria-label="Category">
            <button type="button" [class.on]="category() === 'AUTO'" [attr.aria-pressed]="category() === 'AUTO'" (click)="setCategory('AUTO')" title="The resolver predicts the category">Let AI decide</button>
            @for (c of categories; track c) {
              <button type="button" [class.on]="category() === c" [attr.aria-pressed]="category() === c" (click)="setCategory(c)">{{ labels[c] }}</button>
            }
          </div>
          <label class="stack">Short description
            <input #sd type="text" maxlength="1000" placeholder="For example: VPN won't connect from home"
                   [value]="shortDescription()" (input)="shortDescription.set(sd.value); preview()" required />
          </label>
          <label class="stack">Description
            <textarea #d rows="4" class="plain" maxlength="20000" placeholder="What happened, any error messages, what you already tried"
                      [value]="description()" (input)="description.set(d.value); preview()"></textarea>
          </label>
          <div class="row meta-row">
            <label class="stack"><span>Product or service <span class="muted">(optional)</span></span>
              <input #pr type="text" maxlength="200" list="products" placeholder="VPN, Payroll, Billing…"
                     [value]="product()" (input)="product.set(pr.value); preview()" />
            </label>
            <label class="stack"><span>Location <span class="muted">(optional)</span></span>
              <input #lo type="text" maxlength="200" list="locations" placeholder="London, Remote…"
                     [value]="location()" (input)="location.set(lo.value); preview()" />
            </label>
          </div>
          <datalist id="products">
            @for (p of stats()?.products ?? []; track p) {
              <option [value]="p"></option>
            }
          </datalist>
          <datalist id="locations">
            @for (l of stats()?.locations ?? []; track l) {
              <option [value]="l"></option>
            }
          </datalist>

          @if (triaging()) {
            <p class="muted small">Predicting category and priority…</p>
          } @else if (prediction(); as tr) {
            <div class="triage" aria-live="polite">
              <span class="muted">Predicted:</span>
              <span class="tag">{{ labels[tr.category] }}</span>
              <span class="tag plain">{{ tr.subCategory }}</span>
              <span class="tag" [class.warn]="tr.priority === 'P1' || tr.priority === 'P2'">{{ tr.priority }} {{ priorityLabels[tr.priority] }}</span>
              <span class="muted small" [title]="tr.reason">{{ tr.impact.toLowerCase() }} impact, {{ tr.urgency.toLowerCase() }} urgency · {{ tr.confidence }} confidence{{ tr.source === 'rules' ? ' (keyword rules)' : '' }}</span>
              @if (category() !== 'AUTO' && category() !== tr.category) {
                <button type="button" class="link" (click)="category.set(tr.category)">Use {{ labels[tr.category] }}</button>
              }
            </div>
          }

          @if (related().length) {
            <div class="related" aria-live="polite">
              <p class="muted small-title">Possibly the same problem, already solved:</p>
              <ul>
                @for (h of related(); track h.number) {
                  <li>
                    <b>{{ h.shortDescription }}</b>
                    <span class="muted"> · {{ h.number }} · resolved {{ age(h.ageDays) }}</span>
                    <div class="related-fix">{{ h.resolution }}</div>
                  </li>
                }
              </ul>
            </div>
          }

          <div class="row">
            <button type="submit" class="btn primary" [disabled]="!shortDescription().trim() || creating()">
              {{ creating() ? 'Submitting…' : 'Submit ticket' }}
            </button>
            <span class="muted small">Filed as {{ auth.person()?.name }}. The AI specialist starts on it straight away.</span>
          </div>
        </form>
      </section>
      }

      <section class="card">
        <div class="card-head">
          <h2>Tickets <span class="muted num">{{ total() }}</span></h2>
          <div class="row">
            @if (auth.staff()) {
              <select #fa aria-label="Assignee filter" (change)="filterAssignee.set(fa.value); load()">
                <option value="" [selected]="filterAssignee() === ''">Anyone</option>
                <option value="me" [selected]="filterAssignee() === 'me'">Assigned to me</option>
                <option value="ai" [selected]="filterAssignee() === 'ai'">AI specialist</option>
              </select>
            }
            <select #fc aria-label="Category filter" (change)="filterCategory.set(fc.value); load()">
              <option value="">All categories</option>
              @for (c of categories; track c) {
                <option [value]="c">{{ labels[c] }}</option>
              }
            </select>
            <select #fs aria-label="State filter" (change)="filterState.set(fs.value); load()">
              <option value="">All states</option>
              @for (s of states; track s) {
                <option [value]="s" [selected]="filterState() === s">{{ stateLabels[s] }}</option>
              }
            </select>
          </div>
        </div>
        @if (tickets().length) {
          <div class="table-wrap">
            <table>
              <thead><tr><th>Number</th><th>Category</th><th>Short description</th><th>Priority</th><th>State</th><th>Assigned to</th><th>Opened</th></tr></thead>
              <tbody>
                @for (t of tickets(); track t.number) {
                  <tr>
                    <td><a [routerLink]="['/tickets', t.number]" class="num">{{ t.number }}</a></td>
                    <td>{{ labels[t.category] }}@if (t.subCategory) {<div class="muted small">{{ t.subCategory }}</div>}</td>
                    <td class="file-cell">@if (t.access?.restricted) {<span class="tag warn" [title]="'Restricted to ' + t.access.groups.join(', ')" style="margin-right: 6px">Restricted</span>}{{ t.shortDescription }}@if (auth.staff() && t.requester) {<div class="muted small">{{ t.requester }}</div>}</td>
                    <td>{{ t.priority ? t.priority + ' ' + priorityLabels[t.priority] : '–' }}</td>
                    <td><span class="tag" [class.warn]="!isDone(t)">{{ stateLabels[t.state] }}</span></td>
                    <td>{{ assignee(t) }}@if (t.assignmentGroup) {<div class="muted small">{{ t.assignmentGroup }}</div>}</td>
                    <td class="num">{{ t.openedAt | date: 'mediumDate' }}</td>
                  </tr>
                }
              </tbody>
            </table>
          </div>
          @if (total() > tickets().length) {
            <div class="pager"><button type="button" class="link" (click)="more()">Show more</button></div>
          }
        } @else {
          <p class="muted">No tickets yet. Submit one above{{ auth.admin() ? ', or load the sample tickets below' : '' }}.</p>
        }
      </section>

      @if (auth.admin()) {
      <section class="card">
        <h2>Past incidents</h2>
        @if (stats(); as s) {
          <dl class="stats">
            <div><dt>Tickets</dt><dd class="num">{{ s.total }}</dd></div>
            <div><dt>Resolved and searchable</dt><dd class="num">{{ s.searchable }}</dd></div>
            <div><dt>IT / HR / CSM</dt><dd class="num">{{ s.byCategory['IT'] ?? 0 }} / {{ s.byCategory['HR'] ?? 0 }} / {{ s.byCategory['CSM'] ?? 0 }}</dd></div>
            <div><dt>Resolved between</dt><dd class="num">{{ s.oldestResolved ? (s.oldestResolved | date: 'MMM y') + ' – ' + (s.newestResolved | date: 'MMM y') : '–' }}</dd></div>
          </dl>
        }
        <p class="muted small">
          Import a JSON or CSV export from your ticketing tool. Columns are matched loosely, so ServiceNow-style
          names like <code>short_description</code>, <code>close_notes</code> and <code>resolved_at</code> work.
          Only resolved tickets with resolution notes are used as past incidents.
        </p>
        <div class="row">
          <input #file type="file" accept=".json,.csv,application/json,text/csv" aria-label="Ticket export file" (change)="pick(file)" />
          <label class="row"><input #rep type="checkbox" class="toggle" (change)="replace.set(rep.checked)" /> Replace existing tickets</label>
          <button type="button" class="btn" [disabled]="!picked() || importing()" (click)="importFile()">Import</button>
        </div>
        <div class="row" style="margin-top: 10px">
          <button type="button" class="btn" [disabled]="importing()" (click)="sample()">Load sample tickets</button>
          <button type="button" class="btn danger" [disabled]="importing() || !stats()?.total" (click)="wipe()">Delete all tickets</button>
          @if (importing()) {
            <span class="muted">Embedding tickets…</span>
          }
        </div>
        @if (report(); as r) {
          <div class="notice" [class.warn]="r.errors.length" [class.ok]="!r.errors.length">
            Imported {{ r.imported }} of {{ r.rows }} rows. {{ r.searchable }} are resolved incidents that can be searched.
            @for (e of r.errors; track e) {
              <div>{{ e }}</div>
            }
          </div>
        }
      </section>
      }
    </div>
  `,
})
export class TicketsPage implements OnDestroy {
  private readonly api = inject(Api);
  private readonly router = inject(Router);
  private readonly route = inject(ActivatedRoute);
  readonly auth = inject(AuthStore);
  /** Staff mostly work the queue, so the form starts closed for them. */
  readonly formOpen = signal(!this.auth.staff());
  readonly priorityLabels = PRIORITY_LABELS;

  readonly categories: Category[] = ['IT', 'HR', 'CSM'];
  readonly states: TicketState[] = ['NEW', 'IN_PROGRESS', 'RESOLVED', 'CLOSED'];
  readonly labels = CATEGORY_LABELS;
  readonly stateLabels = STATE_LABELS;
  readonly age = age;

  readonly category = signal<Category | 'AUTO'>('AUTO');
  readonly prediction = signal<Triage | null>(null);
  readonly triaging = signal(false);
  readonly filterAssignee = signal('');
  private readonly names = new Map<string, string>([['AI0001', 'AI Specialist']]);
  readonly shortDescription = signal('');
  readonly description = signal('');
  readonly requester = signal('');
  readonly product = signal('');
  readonly location = signal('');
  readonly creating = signal(false);
  readonly related = signal<IncidentHit[]>([]);

  readonly tickets = signal<Ticket[]>([]);
  readonly total = signal(0);
  readonly filterCategory = signal('');
  readonly filterState = signal('');
  readonly stats = signal<TicketStats | null>(null);

  readonly picked = signal<File | null>(null);
  readonly replace = signal(false);
  readonly importing = signal(false);
  readonly report = signal<{ rows: number; imported: number; searchable: number; errors: string[] } | null>(null);
  readonly error = signal<string | null>(null);

  private previewTimer: ReturnType<typeof setTimeout> | undefined;
  private triageTimer: ReturnType<typeof setTimeout> | undefined;
  private previewSeq = 0;
  private triageSeq = 0;

  constructor() {
    const q = this.route.snapshot.queryParamMap;
    this.filterState.set(q.get('state') ?? '');
    this.filterAssignee.set(q.get('assignedTo') ?? '');
    void this.loadNames();
    void this.load();
  }

  ngOnDestroy() {
    clearTimeout(this.previewTimer);
    clearTimeout(this.triageTimer);
  }

  private async loadNames() {
    if (!(await this.auth.ensure()) || !this.auth.staff()) return;
    try {
      for (const r of (await this.api.org()).people) this.names.set(r.person.id, r.person.name);
      this.tickets.update((t) => [...t]);
    } catch {
      // Ids show instead of names.
    }
  }

  assignee(t: Ticket) {
    if (!t.assignedTo) return t.assignmentGroup ? 'Unassigned' : '–';
    return this.names.get(t.assignedTo) ?? (this.auth.staff() ? t.assignedTo : 'Support team');
  }

  /** The resolver's prediction, once typing pauses. It uses the model, so it waits longer than the incident preview. */
  private triageSoon() {
    clearTimeout(this.triageTimer);
    const text = this.shortDescription().trim();
    if (text.length < 12) {
      this.prediction.set(null);
      return;
    }
    this.triageTimer = setTimeout(async () => {
      const seq = ++this.triageSeq;
      this.triaging.set(true);
      try {
        const c = this.category();
        const r = await this.api.triage(text, this.description().trim() || undefined, c === 'AUTO' ? undefined : c);
        if (seq === this.triageSeq) this.prediction.set(r);
      } catch {
        if (seq === this.triageSeq) this.prediction.set(null);
      } finally {
        if (seq === this.triageSeq) this.triaging.set(false);
      }
    }, 1200);
  }

  isDone(t: Ticket) {
    return t.state === 'RESOLVED' || t.state === 'CLOSED';
  }

  setCategory(c: Category | 'AUTO') {
    this.category.set(c);
    this.preview();
  }

  /** A quick lookup while typing: no LLM rewrite, so it answers in well under a second. */
  preview() {
    this.triageSoon();
    clearTimeout(this.previewTimer);
    const text = this.shortDescription().trim();
    if (text.length < 8) {
      this.related.set([]);
      return;
    }
    this.previewTimer = setTimeout(async () => {
      const seq = ++this.previewSeq;
      try {
        const c = this.category() === 'AUTO' ? this.prediction()?.category : this.category();
        const r = await this.api.similarIncidents({
          shortDescription: text, description: this.description().trim() || undefined, category: c,
          product: this.product().trim() || undefined, location: this.location().trim() || undefined,
          rewrite: false, expand: false, topK: 3,
        });
        // Only confident matches: a weak suggestion while typing is noise.
        if (seq === this.previewSeq) this.related.set(r.hits.filter((h) => h.rerankScore === null || h.rerankScore >= 0.2));
      } catch {
        if (seq === this.previewSeq) this.related.set([]);
      }
    }, 600);
  }

  async create(e: Event) {
    e.preventDefault();
    if (!this.shortDescription().trim()) return;
    this.creating.set(true);
    this.error.set(null);
    try {
      const tr = this.prediction();
      const c = this.category();
      // The prediction is reused when it is for the category being filed, so the server needn't triage again.
      const usePrediction = tr && (c === 'AUTO' || c === tr.category);
      const t = await this.api.createTicket({
        category: c === 'AUTO' ? (tr?.category ?? 'AUTO') : c,
        shortDescription: this.shortDescription().trim(),
        description: this.description().trim() || undefined,
        product: this.product().trim() || undefined,
        location: this.location().trim() || undefined,
        subCategory: usePrediction ? tr.subCategory : undefined,
        priority: usePrediction ? tr.priority : undefined,
      });
      await this.router.navigate(['/tickets', t.number], { state: { fresh: true } });
    } catch (err) {
      this.error.set(errorMessage(err));
    } finally {
      this.creating.set(false);
    }
  }

  async load() {
    try {
      const [page, stats] = await Promise.all([
        this.api.myTickets(this.filterState(), this.filterAssignee(), this.filterCategory(), 0, 25),
        this.api.ticketStats(),
      ]);
      this.tickets.set(page.tickets);
      this.total.set(page.total);
      this.stats.set(stats);
    } catch (err) {
      this.error.set(errorMessage(err));
    }
  }

  async more() {
    const page = await this.api.myTickets(this.filterState(), this.filterAssignee(), this.filterCategory(), this.tickets().length, 25);
    this.tickets.update((t) => [...t, ...page.tickets]);
  }

  pick(input: HTMLInputElement) {
    this.picked.set(input.files?.[0] ?? null);
  }

  async importFile() {
    const f = this.picked();
    if (!f) return;
    await this.runImport(() => this.api.importTickets(f, this.replace()));
  }

  async sample() {
    if (this.stats()?.total && !confirm('Loading the sample replaces all existing tickets. Continue?')) return;
    await this.runImport(() => this.api.importSampleTickets());
  }

  async wipe() {
    if (!confirm('Delete every ticket? This cannot be undone.')) return;
    await this.runImport(async () => {
      await this.api.deleteTickets();
      return null;
    });
  }

  private async runImport(fn: () => Promise<any>) {
    this.importing.set(true);
    this.error.set(null);
    this.report.set(null);
    try {
      this.report.set(await fn());
      await this.load();
    } catch (err) {
      this.error.set(errorMessage(err));
    } finally {
      this.importing.set(false);
    }
  }
}
