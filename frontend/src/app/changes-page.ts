import { Component, inject, signal } from '@angular/core';
import { DatePipe } from '@angular/common';
import { RouterLink } from '@angular/router';
import { Api, AuthStore, ChangeEvent, ChangeInput, StaleArticle, errorMessage } from './api';

interface Row {
  change: ChangeEvent;
  incidents: number;
  articles: number;
}

const EMPTY: ChangeInput = { effectiveAt: '', title: '', description: '', product: '', location: '', terms: [] };

/**
 * Change events: a tool replaced, a policy rewritten. Incidents resolved before a change that applies to them rank
 * lower and are labeled outdated in the prompt, and articles last updated before one are listed for review.
 */
@Component({
  selector: 'app-changes-page',
  imports: [DatePipe, RouterLink],
  styles: [`
    .terms { display: flex; flex-wrap: wrap; gap: 4px; }
    td.desc { white-space: normal; max-width: 420px; color: var(--muted); font-size: 13px; }
    td.title { white-space: normal; font-weight: 550; }
    .actions { display: flex; gap: 8px; }
  `],
  template: `
    <div class="page">
      <div class="card-head">
        <div>
          <h1>Changes</h1>
          <p class="muted lead">
            When a tool is replaced or a policy changes, record it here. Incidents resolved before a change that applies
            to them rank lower and are marked outdated for the AI, even if they're only weeks old. Articles last updated
            before one are listed below for review.
          </p>
        </div>
        @if (auth.admin() && !editing()) {
          <button type="button" class="btn primary" (click)="edit(null)">New change</button>
        }
      </div>

      @if (error(); as e) {
        <div class="notice bad" role="alert">{{ e }}</div>
      }
      @if (note(); as n) {
        <div class="notice ok">{{ n }}</div>
      }

      @if (editing()) {
        <section class="card">
          <h2>{{ editId() ? 'Edit change' : 'New change' }}</h2>
          <form class="ticket-form" (submit)="save($event)">
            <label class="stack">What changed
              <input #ti type="text" maxlength="200" required placeholder="Cisco AnyConnect retired, GlobalProtect replaces it"
                     [value]="form().title" (input)="patch({ title: ti.value })" />
            </label>
            <div class="row meta-row">
              <label class="stack">Took effect
                <input #da type="date" required [value]="form().effectiveAt" (input)="patch({ effectiveAt: da.value })" />
              </label>
              <label class="stack">Product or service
                <input #pr type="text" maxlength="200" list="change-products" [value]="form().product ?? ''" (input)="patch({ product: pr.value })" />
              </label>
              <label class="stack">Location <span class="muted">(blank = everywhere)</span>
                <input #lo type="text" maxlength="200" list="change-locations" [value]="form().location ?? ''" (input)="patch({ location: lo.value })" />
              </label>
            </div>
            <datalist id="change-products">@for (p of products(); track p) { <option [value]="p"></option> }</datalist>
            <datalist id="change-locations">@for (l of locations(); track l) { <option [value]="l"></option> }</datalist>
            <label class="stack">Terms <span class="muted">(optional, comma-separated: only records that mention one of these are affected, e.g. "AnyConnect, ADP")</span>
              <input #te type="text" [value]="(form().terms ?? []).join(', ')" (input)="patch({ terms: splitTerms(te.value) })" />
            </label>
            <label class="stack">Description <span class="muted">(optional)</span>
              <textarea #de class="plain" rows="3" [value]="form().description ?? ''" (input)="patch({ description: de.value })"></textarea>
            </label>
            <p class="muted small">
              It applies to incidents resolved before this date with the same product (and location, if you set one), and
              that mention a term, if you list any. Give it a product or terms, so it can't mark everything as outdated.
            </p>
            <div class="actions">
              <button type="submit" class="btn primary" [disabled]="busy()">Save</button>
              <button type="button" class="btn" (click)="editing.set(false)">Cancel</button>
            </div>
          </form>
        </section>
      }

      <section class="card">
        @if (rows().length) {
          <div class="table-wrap">
            <table>
              <thead>
                <tr><th>Took effect</th><th>Change</th><th>Product</th><th>Location</th><th>Terms</th>
                  <th class="r" title="Resolved incidents it marks as outdated">Incidents</th><th></th></tr>
              </thead>
              <tbody>
                @for (r of rows(); track r.change.id) {
                  <tr>
                    <td class="num">{{ r.change.effectiveAt | date: 'mediumDate' }}</td>
                    <td class="title">{{ r.change.title }}
                      @if (r.change.description) { <div class="desc muted small" style="font-weight: 400">{{ r.change.description }}</div> }
                    </td>
                    <td>{{ r.change.product ?? 'Any' }}</td>
                    <td>{{ r.change.location ?? 'Everywhere' }}</td>
                    <td><span class="terms">@for (t of r.change.terms; track t) { <span class="tag plain">{{ t }}</span> } @empty { <span class="muted">–</span> }</span></td>
                    <td class="r num">{{ r.incidents }}</td>
                    <td>
                      @if (auth.admin()) {
                        <span class="actions">
                          <button type="button" class="link" (click)="edit(r.change)">Edit</button>
                          <button type="button" class="link" (click)="remove(r.change)">Delete</button>
                        </span>
                      }
                    </td>
                  </tr>
                }
              </tbody>
            </table>
          </div>
        } @else if (loaded()) {
          <div class="empty small">
            <h2>No changes recorded</h2>
            <p>Without them, older fixes are only demoted by age.</p>
          </div>
        }
        @if (auth.admin()) {
          <div class="row" style="margin-top: 12px">
            <button type="button" class="btn" [disabled]="busy()" (click)="sample()">Load sample changes</button>
            <button type="button" class="btn danger" [disabled]="busy() || !rows().length" (click)="wipe()">Delete all changes</button>
          </div>
        }
      </section>

      <section class="card">
        <h2>Articles to review</h2>
        <p class="muted small">Published articles last updated before a change that applies to them. Search still uses them,
          but tells the AI to prefer a current incident where they disagree.</p>
        @if (stale().length) {
          <table>
            <thead><tr><th>Article</th><th>Updated</th><th>Changed since</th></tr></thead>
            <tbody>
              @for (a of stale(); track a.number) {
                <tr>
                  <td style="white-space: normal"><a [routerLink]="['/kb', a.number]">{{ a.number }}</a> {{ a.title }}</td>
                  <td class="num">{{ a.updatedAt | date: 'mediumDate' }}</td>
                  <td style="white-space: normal">{{ a.change.title }} <span class="muted">({{ a.change.effectiveAt | date: 'mediumDate' }})</span></td>
                </tr>
              }
            </tbody>
          </table>
        } @else {
          <p class="muted">Every published article is newer than the changes that apply to it.</p>
        }
      </section>
    </div>
  `,
})
export class ChangesPage {
  private readonly api = inject(Api);
  readonly auth = inject(AuthStore);

  readonly rows = signal<Row[]>([]);
  readonly stale = signal<StaleArticle[]>([]);
  readonly products = signal<string[]>([]);
  readonly locations = signal<string[]>([]);
  readonly error = signal<string | null>(null);
  readonly note = signal<string | null>(null);
  readonly loaded = signal(false);
  readonly busy = signal(false);
  readonly editing = signal(false);
  readonly editId = signal<string | null>(null);
  readonly form = signal<ChangeInput>({ ...EMPTY });

  constructor() {
    void this.load();
    void this.api.ticketStats().then((s) => {
      this.products.set(s.products);
      this.locations.set(s.locations);
    }).catch(() => undefined);
  }

  async load() {
    try {
      const [rows, stale] = await Promise.all([this.api.changes(), this.api.staleArticles()]);
      this.rows.set(rows);
      this.stale.set(stale);
      this.error.set(null);
    } catch (err) {
      this.error.set(errorMessage(err));
    } finally {
      this.loaded.set(true);
    }
  }

  edit(c: ChangeEvent | null) {
    this.note.set(null);
    this.editId.set(c?.id ?? null);
    this.form.set(c ? {
      effectiveAt: c.effectiveAt.slice(0, 10), title: c.title, description: c.description ?? '', product: c.product ?? '',
      location: c.location ?? '', terms: [...c.terms],
    } : { ...EMPTY, effectiveAt: new Date().toISOString().slice(0, 10) });
    this.editing.set(true);
  }

  patch(p: Partial<ChangeInput>) {
    this.form.update((f) => ({ ...f, ...p }));
  }

  splitTerms(v: string) {
    return v.split(',').map((t) => t.trim()).filter((t) => t);
  }

  async save(e: Event) {
    e.preventDefault();
    this.busy.set(true);
    try {
      const id = this.editId();
      const saved = id ? await this.api.updateChange(id, this.form()) : await this.api.createChange(this.form());
      this.editing.set(false);
      await this.load();
      const row = this.rows().find((r) => r.change.id === saved.id);
      this.note.set(`Saved. It marks ${row?.incidents ?? 0} resolved incidents as outdated.`);
    } catch (err) {
      this.error.set(errorMessage(err));
    } finally {
      this.busy.set(false);
    }
  }

  async remove(c: ChangeEvent) {
    if (!confirm(`Delete "${c.title}"? Incidents from before it will rank by age alone again.`)) return;
    await this.run(() => this.api.deleteChange(c.id), 'Deleted.');
  }

  async sample() {
    await this.run(async () => {
      const r = await this.api.sampleChanges();
      return `Loaded ${r.imported} sample changes, dated to line up with the sample tickets.`;
    });
  }

  async wipe() {
    if (!confirm('Delete every change event?')) return;
    await this.run(() => this.api.deleteAllChanges(), 'Deleted all changes.');
  }

  private async run(fn: () => Promise<unknown>, done?: string) {
    this.busy.set(true);
    this.note.set(null);
    try {
      const r = await fn();
      await this.load();
      this.note.set(done ?? (typeof r === 'string' ? r : null));
      this.error.set(null);
    } catch (err) {
      this.error.set(errorMessage(err));
    } finally {
      this.busy.set(false);
    }
  }
}
