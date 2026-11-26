import { Component, ElementRef, Injectable, computed, inject, signal, viewChild } from '@angular/core';
import { RouterLink } from '@angular/router';
import { marked } from 'marked';
import { AnswerStats, Api, RetrievalMode, SearchHit, SearchResult, StatusStore, errorMessage } from './api';

type Kind = 'ask' | 'search';

/** Lives at root so results survive switching to Settings to tune something and coming back. */
@Injectable({ providedIn: 'root' })
class SearchState {
  readonly query = signal('');
  readonly kind = signal<Kind>('ask');
  readonly mode = signal<RetrievalMode | ''>('');
  readonly rerank = signal<'' | 'on' | 'off'>('');
  readonly extensions = signal<string[]>([]);
  readonly pathPrefix = signal('');
  readonly showFilters = signal(false);

  readonly busy = signal(false);
  readonly askedKind = signal<Kind | null>(null);
  readonly result = signal<SearchResult | null>(null);
  readonly answer = signal('');
  readonly stats = signal<AnswerStats | null>(null);
  readonly error = signal<string | null>(null);
  controller: AbortController | null = null;
}

marked.setOptions({ gfm: true, breaks: false });

@Component({
  selector: 'app-search-page',
  imports: [RouterLink],
  template: `
    <div class="page search">
      <form class="searchbox" (submit)="run($event)">
        <div class="seg" role="group" aria-label="Result type">
          <button type="button" [class.on]="st.kind() === 'ask'" [attr.aria-pressed]="st.kind() === 'ask'" (click)="st.kind.set('ask')">Ask</button>
          <button type="button" [class.on]="st.kind() === 'search'" [attr.aria-pressed]="st.kind() === 'search'" (click)="st.kind.set('search')">Search</button>
        </div>
        <input
          #box
          type="search"
          aria-label="Query"
          [placeholder]="st.kind() === 'ask' ? 'Ask a question about your documents' : 'Search your documents'"
          [value]="st.query()"
          (input)="st.query.set(box.value)"
          autofocus
        />
        @if (st.busy() && st.kind() === 'ask') {
          <button type="button" class="btn" (click)="stop()">Stop</button>
        } @else {
          <button type="submit" class="btn primary" [disabled]="!st.query().trim() || st.busy()">{{ st.kind() === 'ask' ? 'Ask' : 'Search' }}</button>
        }
      </form>

      <div class="controls">
        <label>Retrieval
          <select #m (change)="st.mode.set($any(m.value))">
            <option value="" [selected]="st.mode() === ''">Default</option>
            <option value="HYBRID" [selected]="st.mode() === 'HYBRID'">Hybrid</option>
            <option value="VECTOR" [selected]="st.mode() === 'VECTOR'">Vector only</option>
            <option value="KEYWORD" [selected]="st.mode() === 'KEYWORD'">Keyword only</option>
          </select>
        </label>
        <label>Rerank
          <select #r (change)="st.rerank.set($any(r.value))">
            <option value="" [selected]="st.rerank() === ''">Default</option>
            <option value="on" [selected]="st.rerank() === 'on'">On</option>
            <option value="off" [selected]="st.rerank() === 'off'">Off</option>
          </select>
        </label>
        <button type="button" class="link" (click)="st.showFilters.set(!st.showFilters())" [attr.aria-expanded]="st.showFilters()">
          Filters{{ filterCount() ? ' (' + filterCount() + ')' : '' }}
        </button>
      </div>

      @if (st.showFilters()) {
        <div class="filters">
          <div class="chips" role="group" aria-label="File types">
            @for (e of extensionOptions(); track e.ext) {
              <button type="button" class="chip" [class.on]="st.extensions().includes(e.ext)" [attr.aria-pressed]="st.extensions().includes(e.ext)" (click)="toggleExt(e.ext)">
                {{ e.ext }} <span class="muted num">{{ e.count }}</span>
              </button>
            } @empty {
              <span class="muted">File types appear here once documents are indexed.</span>
            }
          </div>
          <input #pp class="wide" type="text" placeholder="Only under this folder, like ~/Documents/reports" aria-label="Folder filter"
                 [value]="st.pathPrefix()" (input)="st.pathPrefix.set(pp.value)" />
        </div>
      }

      @if (isEmptyIndex()) {
        <div class="empty">
          <h2>Nothing is indexed yet</h2>
          <p>Add a folder of documents and scan it. After that, you can search here.</p>
          <a class="btn primary" routerLink="/library">Go to Library</a>
        </div>
      }

      @if (st.error(); as e) {
        <div class="notice bad" role="alert">{{ e }}</div>
      }
      @for (w of st.result()?.warnings ?? []; track w) {
        <div class="notice warn">{{ w }}</div>
      }

      @if (st.askedKind() === 'ask' && (st.answer() || st.busy())) {
        <section class="answer" aria-live="polite" aria-label="Answer">
          @if (st.answer()) {
            <div class="prose" [innerHTML]="answerHtml()" (click)="citeClick($event)"></div>
          } @else {
            <p class="muted">{{ st.result() ? 'Waiting for the model. The first answer can take a while as it loads.' : 'Retrieving passages…' }}</p>
          }
          @if (st.stats(); as d) {
            <p class="answer-meta muted num">
              {{ d.model }} · {{ d.passages }} passages
              @if (d.outputTokens && d.evalMillis) {
                · {{ d.outputTokens }} tokens at {{ tokensPerSecond(d) }}/s
              }
              @if (d.promptTokens) {
                · {{ d.promptTokens }} prompt tokens
              }
            </p>
            @if (d.contextFull) {
              <div class="notice warn">The prompt filled the model's context window, so Ollama may have cut some passages. Raise the context window or lower the context budget in Settings.</div>
            }
          }
        </section>
      }

      @if (st.result(); as res) {
        @if (res.trace.length) {
          <div class="trace" aria-label="Pipeline timing">
            @for (t of res.trace; track t.name) {
              <span class="stage" [title]="t.detail ?? ''"><b>{{ t.name }}</b> <span class="num">{{ t.results }} · {{ t.millis }} ms</span></span>
            }
            <span class="stage total"><b>Total</b> <span class="num">{{ res.totalMillis }} ms</span></span>
          </div>
        }

        @if (res.hits.length) {
          <h2 class="section-title">{{ st.askedKind() === 'ask' ? 'Sources' : res.hits.length + ' results' }}</h2>
        } @else if (!st.busy() && !isEmptyIndex()) {
          <div class="empty small"><p>No matches. Try different words, or a different retrieval mode.</p></div>
        }

        <ol class="hits">
          @for (h of res.hits; track h.fileId + h.chunkIndex) {
            <li class="hit" [id]="'src-' + h.rank" [class.flash]="flash() === h.rank">
              <div class="hit-head">
                <span class="rank num">{{ h.rank }}</span>
                <a class="hit-title" [href]="rawUrl(h)" target="_blank" rel="noopener">{{ h.filename }}</a>
                @if (h.page) {
                  <span class="muted">{{ h.pageEnd > h.page ? 'pp. ' + h.page + '–' + h.pageEnd : 'p. ' + h.page }}</span>
                }
                @if (h.section) {
                  <span class="muted ell">· {{ h.section }}</span>
                }
                @if (st.stats()?.usedRanks?.includes(h.rank)) {
                  <span class="tag">In answer</span>
                }
              </div>
              <div class="hit-path muted" [title]="h.path">{{ h.path }}</div>
              @if (expanded() === h.rank) {
                <p class="hit-full">{{ h.text }}</p>
              } @else {
                <p class="hit-snippet" [innerHTML]="h.snippet"></p>
              }
              <div class="hit-foot">
                <span class="score num" title="Reranker relevance, from 0 to 1">
                  @if (h.rerankScore !== null) {
                    <b>Rerank {{ h.rerankScore.toFixed(3) }}</b>
                  } @else {
                    <b>Fused {{ h.fusedScore.toFixed(4) }}</b>
                  }
                </span>
                <span class="score num" title="Position and score in the keyword results">BM25 {{ h.keywordRank !== null ? '#' + h.keywordRank + ' (' + h.keywordScore!.toFixed(2) + ')' : '–' }}</span>
                <span class="score num" title="Position and score in the vector results">Vector {{ h.vectorRank !== null ? '#' + h.vectorRank + ' (' + h.vectorScore!.toFixed(3) + ')' : '–' }}</span>
                <button type="button" class="link" (click)="expanded.set(expanded() === h.rank ? null : h.rank)">
                  {{ expanded() === h.rank ? 'Show snippet' : 'Show full chunk' }}
                </button>
              </div>
            </li>
          }
        </ol>
      }
    </div>
  `,
})
export class SearchPage {
  private readonly api = inject(Api);
  private readonly store = inject(StatusStore);
  private readonly host = inject(ElementRef<HTMLElement>);
  readonly st = inject(SearchState);
  readonly expanded = signal<number | null>(null);
  readonly flash = signal<number | null>(null);

  readonly box = viewChild<ElementRef<HTMLInputElement>>('box');

  readonly isEmptyIndex = computed(() => {
    const s = this.store.status();
    return !!s && s.index.chunks === 0 && !this.store.ingestActive() && !this.st.result();
  });

  readonly extensionOptions = computed(() =>
    Object.entries(this.store.status()?.index.extensions ?? {})
      .map(([ext, count]) => ({ ext, count }))
      .sort((a, b) => b.count - a.count),
  );

  readonly filterCount = computed(() => this.st.extensions().length + (this.st.pathPrefix().trim() ? 1 : 0));

  readonly answerHtml = computed(() => {
    const html = marked.parse(this.st.answer(), { async: false }) as string;
    // Angular sanitizes this on binding. Citations are styled links with no href, so clicks stay on the page.
    return html.replace(/\[(\d+(?:\s*,\s*\d+)*)\]/g, (_, nums: string) =>
      nums.split(',').map((n) => `<a class="cite" role="button">${n.trim()}</a>`).join(''),
    );
  });

  toggleExt(ext: string) {
    const cur = this.st.extensions();
    this.st.extensions.set(cur.includes(ext) ? cur.filter((e) => e !== ext) : [...cur, ext]);
  }

  rawUrl(h: SearchHit) {
    return `/api/files/${h.fileId}/raw${h.ext === 'pdf' && h.page ? '#page=' + h.page : ''}`;
  }

  tokensPerSecond(d: AnswerStats) {
    return ((d.outputTokens! * 1000) / d.evalMillis!).toFixed(1);
  }

  citeClick(e: Event) {
    const el = e.target as HTMLElement;
    if (!el.classList?.contains('cite')) return;
    const n = Number(el.textContent);
    const target = this.host.nativeElement.querySelector(`#src-${n}`);
    if (target) {
      target.scrollIntoView({ behavior: 'smooth', block: 'center' });
      this.flash.set(n);
      setTimeout(() => this.flash.set(null), 1500);
    }
  }

  stop() {
    this.st.controller?.abort();
  }

  private params() {
    const st = this.st;
    return {
      mode: st.mode() || undefined,
      rerank: st.rerank() === '' ? undefined : st.rerank() === 'on',
      extensions: st.extensions().length ? st.extensions() : undefined,
      pathPrefix: st.pathPrefix().trim() || undefined,
    };
  }

  async run(e: Event) {
    e.preventDefault();
    const st = this.st;
    const q = st.query().trim();
    if (!q || st.busy()) return;
    st.busy.set(true);
    st.error.set(null);
    st.answer.set('');
    st.stats.set(null);
    st.result.set(null);
    this.expanded.set(null);
    st.askedKind.set(st.kind());
    try {
      if (st.kind() === 'search') {
        st.result.set(await this.api.search(q, this.params()));
      } else {
        st.controller = new AbortController();
        await this.api.ask(q, this.params(), st.controller.signal, (event, data) => {
          if (event === 'sources') st.result.set(data);
          else if (event === 'token') st.answer.update((a) => a + data.t);
          else if (event === 'done') st.stats.set(data);
          else if (event === 'failure') st.error.set(data.error);
        });
      }
    } catch (err) {
      if ((err as Error).name !== 'AbortError') st.error.set(errorMessage(err));
    } finally {
      st.busy.set(false);
      st.controller = null;
    }
  }
}
