import { Component, inject, signal } from '@angular/core';
import { DatePipe } from '@angular/common';
import { Router, RouterLink } from '@angular/router';
import {
  ARTICLE_STATE_LABELS, Api, Article, ArticleState, CATEGORY_LABELS, Category, KbStats, articleUsable, errorMessage,
} from './api';

@Component({
  selector: 'app-knowledge-page',
  imports: [DatePipe, RouterLink],
  template: `
    <div class="page">
      <div class="card-head">
        <div>
          <h1>Knowledge base</h1>
          <p class="muted lead">
            Documented fixes for specific issues. Suggestions use an article only while it is <b>published</b>,
            <b>active</b> and within its valid-to date. Drafts, articles in review and retired articles are never shown
            to employees.
          </p>
        </div>
        <button type="button" class="btn primary" [disabled]="busy()" (click)="newArticle()">New article</button>
      </div>

      @if (error(); as e) {
        <div class="notice bad" role="alert">{{ e }}</div>
      }

      @if (stats(); as s) {
        <dl class="stats">
          <div><dt>Articles</dt><dd class="num">{{ s.total }}</dd></div>
          <div><dt>Used by search</dt><dd class="num">{{ s.usable }}</dd></div>
          <div><dt>Draft / in review</dt><dd class="num">{{ s.byState['DRAFT'] ?? 0 }} / {{ s.byState['REVIEW'] ?? 0 }}</dd></div>
          <div><dt>Retired</dt><dd class="num">{{ s.byState['RETIRED'] ?? 0 }}</dd></div>
        </dl>
      }

      <section class="card">
        <div class="card-head">
          <h2>Articles <span class="muted num">{{ total() }}</span></h2>
          <div class="row">
            <select #fc aria-label="Category filter" (change)="category.set(fc.value); load()">
              <option value="">All categories</option>
              @for (c of categories; track c) {
                <option [value]="c">{{ labels[c] }}</option>
              }
            </select>
            <select #fs aria-label="State filter" (change)="state.set(fs.value); load()">
              <option value="">All states</option>
              @for (s of states; track s) {
                <option [value]="s">{{ stateLabels[s] }}</option>
              }
            </select>
          </div>
        </div>
        @if (articles().length) {
          <div class="table-wrap">
            <table>
              <thead><tr><th>Number</th><th>Title</th><th>Category</th><th>State</th><th>Search</th><th>Updated</th></tr></thead>
              <tbody>
                @for (a of articles(); track a.number) {
                  <tr>
                    <td><a class="num" [routerLink]="['/kb', a.number]">{{ a.number }}</a></td>
                    <td class="file-cell">{{ a.title }}@if (a.product) {<div class="muted">{{ a.product }}</div>}</td>
                    <td>{{ labels[a.category] }}</td>
                    <td><span class="tag" [class.warn]="a.state === 'DRAFT' || a.state === 'REVIEW'" [class.plain]="a.state === 'RETIRED'">{{ stateLabels[a.state] }}</span></td>
                    <td>
                      @if (usable(a)) {
                        <span class="tag ok">Used</span>
                      } @else {
                        <span class="muted small" [title]="whyNot(a)">Not used</span>
                      }
                    </td>
                    <td class="num">{{ a.updatedAt | date: 'mediumDate' }}</td>
                  </tr>
                }
              </tbody>
            </table>
          </div>
          @if (total() > articles().length) {
            <div class="pager"><button type="button" class="link" (click)="more()">Show more</button></div>
          }
        } @else {
          <p class="muted">No articles yet. Create one, draft one from a ticket, or load the samples below.</p>
        }
      </section>

      <section class="card">
        <h2>Import</h2>
        <p class="muted small">
          JSON or CSV with <code>title</code> and <code>steps</code> (or <code>text</code>), plus optional
          <code>category</code>, <code>state</code>, <code>active</code>, <code>symptoms</code>, <code>keywords</code>,
          <code>product</code> and <code>valid_to</code>. ServiceNow names like <code>workflow_state</code> and
          <code>short_description</code> work.
        </p>
        <div class="row">
          <input #file type="file" accept=".json,.csv,application/json,text/csv" aria-label="Article export file" (change)="picked.set(file.files?.[0] ?? null)" />
          <label class="row"><input #rep type="checkbox" class="toggle" (change)="replace.set(rep.checked)" /> Replace existing articles</label>
          <button type="button" class="btn" [disabled]="!picked() || busy()" (click)="importFile()">Import</button>
        </div>
        <div class="row" style="margin-top: 10px">
          <button type="button" class="btn" [disabled]="busy()" (click)="sample()">Load sample articles</button>
          <button type="button" class="btn danger" [disabled]="busy() || !stats()?.total" (click)="wipe()">Delete all articles</button>
          @if (busy()) {
            <span class="muted">Working…</span>
          }
        </div>
        @if (report(); as r) {
          <div class="notice" [class.warn]="r.errors.length" [class.ok]="!r.errors.length">
            Imported {{ r.imported }} of {{ r.rows }} rows. {{ r.usable }} are published and active, so search uses them.
            @for (e of r.errors; track e) {
              <div>{{ e }}</div>
            }
          </div>
        }
      </section>
    </div>
  `,
})
export class KnowledgePage {
  private readonly api = inject(Api);
  private readonly router = inject(Router);
  readonly categories: Category[] = ['IT', 'HR', 'CSM'];
  readonly states: ArticleState[] = ['DRAFT', 'REVIEW', 'PUBLISHED', 'RETIRED'];
  readonly labels = CATEGORY_LABELS;
  readonly stateLabels = ARTICLE_STATE_LABELS;
  readonly usable = articleUsable;

  readonly articles = signal<Article[]>([]);
  readonly total = signal(0);
  readonly stats = signal<KbStats | null>(null);
  readonly category = signal('');
  readonly state = signal('');
  readonly picked = signal<File | null>(null);
  readonly replace = signal(false);
  readonly busy = signal(false);
  readonly report = signal<{ rows: number; imported: number; usable: number; errors: string[] } | null>(null);
  readonly error = signal<string | null>(null);

  constructor() {
    void this.load();
  }

  whyNot(a: Article): string {
    if (a.state !== 'PUBLISHED') return `${this.stateLabels[a.state]}, so not published yet`;
    if (!a.active) return 'Published but inactive';
    return 'Past its valid-to date';
  }

  async load() {
    try {
      const [page, stats] = await Promise.all([
        this.api.articles(this.category(), this.state(), 0, 50),
        this.api.kbStats(),
      ]);
      this.articles.set(page.articles);
      this.total.set(page.total);
      this.stats.set(stats);
    } catch (err) {
      this.error.set(errorMessage(err));
    }
  }

  async more() {
    const page = await this.api.articles(this.category(), this.state(), this.articles().length, 50);
    this.articles.update((a) => [...a, ...page.articles]);
  }

  async newArticle() {
    await this.run(async () => {
      const a = await this.api.createArticle({ title: 'Untitled article', category: 'IT', steps: '1. ' });
      await this.router.navigate(['/kb', a.number]);
      return null;
    });
  }

  async importFile() {
    const f = this.picked();
    if (f) await this.run(() => this.api.importArticles(f, this.replace()));
  }

  async sample() {
    if (this.stats()?.total && !confirm('Loading the samples replaces all existing articles. Continue?')) return;
    await this.run(() => this.api.importSampleArticles());
  }

  async wipe() {
    if (!confirm('Delete every knowledge article? This cannot be undone.')) return;
    await this.run(async () => {
      await this.api.deleteArticles();
      return null;
    });
  }

  private async run(fn: () => Promise<any>) {
    this.busy.set(true);
    this.error.set(null);
    this.report.set(null);
    try {
      this.report.set(await fn());
      await this.load();
    } catch (err) {
      this.error.set(errorMessage(err));
    } finally {
      this.busy.set(false);
    }
  }
}
