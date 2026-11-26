import { Component, computed, effect, inject, input, signal, untracked } from '@angular/core';
import { DatePipe } from '@angular/common';
import { RouterLink } from '@angular/router';
import { marked } from 'marked';
import {
  ARTICLE_STATE_LABELS, Api, Article, ArticleInput, ArticleState, CATEGORY_LABELS, Category, articleUsable, errorMessage,
} from './api';

/** Edits one article and moves it through Draft → Review → Published → Retired. */
@Component({
  selector: 'app-article-page',
  imports: [DatePipe, RouterLink],
  template: `
    <div class="page search">
      <p class="crumbs"><a routerLink="/kb">Knowledge base</a> /</p>

      @if (error(); as e) {
        <div class="notice bad" role="alert">{{ e }}</div>
      }
      @if (note(); as n) {
        <div class="notice warn">{{ n }}</div>
      }

      @if (article(); as a) {
        <section class="card ticket-head">
          <div class="hit-head">
            <h1 class="num">{{ a.number }}</h1>
            <span class="tag" [class.warn]="a.state === 'DRAFT' || a.state === 'REVIEW'" [class.plain]="a.state === 'RETIRED'">{{ stateLabels[a.state] }}</span>
            @if (usable()) {
              <span class="tag ok" title="Published, active and within its valid-to date">Used by search</span>
            } @else {
              <span class="tag plain">Not used by search: {{ whyNot() }}</span>
            }
            <span class="muted">Updated {{ a.updatedAt | date: 'medium' }}{{ a.publishedAt ? ' · published ' + (a.publishedAt | date: 'mediumDate') : '' }}</span>
          </div>
          @if (a.author) {
            <p class="muted small">{{ a.author }}</p>
          }
          @if (a.sourceIncidents.length) {
            <p class="small">Written from
              @for (n of a.sourceIncidents; track n; let last = $last) {
                <a [routerLink]="['/tickets', n]" class="num">{{ n }}</a>{{ last ? '' : ', ' }}
              }
            </p>
          }
          <div class="row workflow">
            @switch (a.state) {
              @case ('DRAFT') {
                <button type="button" class="btn" [disabled]="busy()" (click)="move('REVIEW')">Submit for review</button>
                <button type="button" class="btn primary" [disabled]="busy()" (click)="move('PUBLISHED')">Publish</button>
              }
              @case ('REVIEW') {
                <button type="button" class="btn" [disabled]="busy()" (click)="move('DRAFT')">Back to draft</button>
                <button type="button" class="btn primary" [disabled]="busy()" (click)="move('PUBLISHED')">Approve and publish</button>
              }
              @case ('PUBLISHED') {
                <button type="button" class="btn danger" [disabled]="busy()" (click)="move('RETIRED')">Retire</button>
              }
              @case ('RETIRED') {
                <button type="button" class="btn" [disabled]="busy()" (click)="move('DRAFT')">Reopen as draft</button>
                <button type="button" class="btn" [disabled]="busy()" (click)="move('PUBLISHED')">Republish</button>
              }
            }
            @if (dirty()) {
              <span class="muted small">Save your changes before changing the state.</span>
            }
          </div>
        </section>

        <section class="card">
          <form class="ticket-form" (submit)="save($event)">
            <label class="stack">Title
              <input #ti type="text" maxlength="300" [value]="form().title" (input)="patch({ title: ti.value })" required />
            </label>
            <div class="row meta-row">
              <label class="stack">Category
                <select #ca (change)="patch({ category: ca.value })">
                  @for (c of categories; track c) {
                    <option [value]="c" [selected]="form().category === c">{{ labels[c] }}</option>
                  }
                </select>
              </label>
              <label class="stack">Product or service
                <input #pr type="text" maxlength="200" [value]="form().product ?? ''" (input)="patch({ product: pr.value })" />
              </label>
              <label class="stack">Location <span class="muted">(blank = everywhere)</span>
                <input #lo type="text" maxlength="200" [value]="form().location ?? ''" (input)="patch({ location: lo.value })" />
              </label>
            </div>
            <label class="stack">Symptoms <span class="muted">(what people see; this is what tickets are matched against)</span>
              <textarea #sy class="plain" rows="3" [value]="form().symptoms ?? ''" (input)="patch({ symptoms: sy.value })"></textarea>
            </label>
            <label class="stack">Cause <span class="muted">(optional)</span>
              <textarea #cu class="plain" rows="2" [value]="form().cause ?? ''" (input)="patch({ cause: cu.value })"></textarea>
            </label>
            <label class="stack">Resolution steps <span class="muted">(one numbered step per line; Markdown works)</span>
              <textarea #st class="plain" rows="8" [value]="form().steps" (input)="patch({ steps: st.value })" required></textarea>
            </label>
            <label class="stack">Keywords <span class="muted">(comma separated, including synonyms people search for)</span>
              <input #kw type="text" [value]="(form().keywords ?? []).join(', ')" (input)="patch({ keywords: split(kw.value) })" />
            </label>
            <div class="row meta-row">
              <label class="stack">Valid to <span class="muted">(optional; search stops using it after this date)</span>
                <input #vt type="date" [value]="form().validTo ?? ''" (input)="patch({ validTo: vt.value })" />
              </label>
              <label class="row toggle-row"><input #ac type="checkbox" class="toggle" [checked]="form().active" (change)="patch({ active: ac.checked })" /> Active</label>
            </div>
            <div class="row">
              <button type="submit" class="btn primary" [disabled]="!dirty() || busy() || !form().title.trim() || !form().steps.trim()">Save</button>
              @if (dirty()) {
                <button type="button" class="link" (click)="reset()">Discard changes</button>
              }
            </div>
          </form>
        </section>

        <section class="answer">
          <h2 class="small-title muted">Preview</h2>
          <h2>{{ form().title }}</h2>
          @if (form().symptoms) {
            <p><b>Applies when:</b> {{ form().symptoms }}</p>
          }
          @if (form().cause) {
            <p><b>Cause:</b> {{ form().cause }}</p>
          }
          <div class="prose" [innerHTML]="stepsHtml()"></div>
        </section>
      } @else if (!error()) {
        <p class="muted">Loading…</p>
      }
    </div>
  `,
})
export class ArticlePage {
  private readonly api = inject(Api);
  readonly number = input.required<string>();
  readonly categories: Category[] = ['IT', 'HR', 'CSM'];
  readonly labels = CATEGORY_LABELS;
  readonly stateLabels = ARTICLE_STATE_LABELS;

  readonly article = signal<Article | null>(null);
  readonly form = signal<ArticleInput & { active: boolean }>({ title: '', category: 'IT', steps: '', active: true });
  readonly dirty = signal(false);
  readonly busy = signal(false);
  readonly error = signal<string | null>(null);
  readonly note = signal<string | null>(null);

  readonly usable = computed(() => !!this.article() && articleUsable(this.article()!));
  readonly stepsHtml = computed(() => marked.parse(this.form().steps ?? '', { async: false }) as string);

  constructor() {
    effect(() => {
      const n = this.number();
      untracked(() => void this.load(n));
    });
    // A draft created from a ticket carries a note about how it was written.
    const note = history.state?.draftNote;
    if (note) this.note.set(note);
  }

  whyNot(): string {
    const a = this.article()!;
    if (a.state !== 'PUBLISHED') return 'not published';
    if (!a.active) return 'inactive';
    return 'past its valid-to date';
  }

  split(v: string): string[] {
    return v.split(',').map((x) => x.trim()).filter((x) => x);
  }

  patch(p: Partial<ArticleInput & { active: boolean }>) {
    this.form.update((f) => ({ ...f, ...p }));
    this.dirty.set(true);
  }

  reset() {
    const a = this.article();
    if (a) this.fill(a);
  }

  private fill(a: Article) {
    this.form.set({
      title: a.title,
      category: a.category,
      symptoms: a.symptoms ?? '',
      cause: a.cause ?? '',
      steps: a.steps,
      keywords: a.keywords,
      product: a.product ?? '',
      location: a.location ?? '',
      author: a.author ?? undefined,
      active: a.active,
      validTo: a.validTo ? a.validTo.slice(0, 10) : '',
      sourceIncidents: a.sourceIncidents,
    });
    this.dirty.set(false);
  }

  private async load(number: string) {
    this.error.set(null);
    try {
      const a = await this.api.article(number);
      this.article.set(a);
      this.fill(a);
    } catch (err) {
      this.error.set(errorMessage(err));
    }
  }

  async save(e: Event) {
    e.preventDefault();
    const a = this.article();
    if (!a) return;
    await this.run(() => this.api.updateArticle(a.number, { ...this.form(), validTo: this.form().validTo || undefined }));
  }

  async move(state: ArticleState) {
    const a = this.article();
    if (!a) return;
    if (this.dirty() && !confirm('You have unsaved changes. Change the state without them?')) return;
    await this.run(() => this.api.setArticleState(a.number, state));
  }

  private async run(fn: () => Promise<Article>) {
    this.busy.set(true);
    this.error.set(null);
    try {
      const a = await fn();
      this.article.set(a);
      this.fill(a);
    } catch (err) {
      this.error.set(errorMessage(err));
    } finally {
      this.busy.set(false);
    }
  }
}
