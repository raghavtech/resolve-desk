import { Component, computed, effect, inject, signal, untracked } from '@angular/core';
import { DatePipe } from '@angular/common';
import { RouterLink } from '@angular/router';
import { Api, FileRecord, StatusStore, bytes, duration, errorMessage } from './api';

@Component({
  selector: 'app-library-page',
  imports: [DatePipe, RouterLink],
  template: `
    <div class="page">
      <h1>Library</h1>

      @if (error(); as e) {
        <div class="notice bad" role="alert">{{ e }}</div>
      }
      @if (status()?.reindexRequired) {
        <div class="notice warn">
          Index settings have changed since this index was built. Search keeps using the existing index.
          Reindex to apply the changes, or revert them in <a routerLink="/settings">Settings</a>.
        </div>
      }

      <section class="card">
        <h2>Source folders</h2>
        <ul class="sources">
          @for (s of sources(); track s) {
            <li><code>{{ s }}</code><button type="button" class="link danger" [disabled]="active()" (click)="removeSource(s)">Remove</button></li>
          } @empty {
            <li class="muted">No folders yet. Add one to start indexing.</li>
          }
        </ul>
        <form class="row" (submit)="addSource($event, input.value); input.value = ''">
          <input #input class="wide" type="text" placeholder="/Users/you/Documents/papers" aria-label="Folder path" />
          <button type="submit" class="btn">Add folder</button>
        </form>
      </section>

      <section class="card">
        <div class="card-head">
          <h2>Indexing</h2>
          <div class="row">
            @if (active()) {
              <button type="button" class="btn" (click)="cancel()" [disabled]="ingest()?.state === 'CANCELLING'">
                {{ ingest()?.state === 'CANCELLING' ? 'Stopping…' : 'Stop' }}
              </button>
            } @else {
              <button type="button" class="btn primary" (click)="scan(false)" [disabled]="!sources().length || status()?.reindexRequired">Scan for changes</button>
              <button type="button" class="btn" (click)="scan(true)" [disabled]="!status()?.index?.failed || status()?.reindexRequired">Retry failed</button>
              <button type="button" class="btn danger" (click)="reindex()" [disabled]="!sources().length">Reindex everything</button>
            }
          </div>
        </div>

        @if (ingest(); as i) {
          @if (i.state !== 'IDLE') {
            <div class="progress-block">
              <div class="progress-line">
                <b>{{ stateLabel() }}</b>
                @if (active() && i.state !== 'SCANNING') {
                  <span class="num muted">{{ percent() }}% · {{ eta() }} left</span>
                }
              </div>
              @if (active()) {
                <div class="bar" role="progressbar" [attr.aria-valuenow]="percent()" aria-valuemin="0" aria-valuemax="100">
                  <div [style.width.%]="i.state === 'SCANNING' ? 0 : percent()"></div>
                </div>
              }
              @if (i.message) {
                <div class="notice bad" role="alert">{{ i.message }}</div>
              }
              <dl class="stats num">
                <div><dt>Files found</dt><dd>{{ i.filesFound.toLocaleString() }}</dd></div>
                <div><dt>To process</dt><dd>{{ i.filesToProcess.toLocaleString() }}</dd></div>
                <div><dt>Done</dt><dd>{{ i.filesDone.toLocaleString() }}</dd></div>
                <div><dt>Failed</dt><dd>{{ i.filesFailed.toLocaleString() }}</dd></div>
                <div><dt>Removed</dt><dd>{{ i.filesDeleted.toLocaleString() }}</dd></div>
                <div><dt>Data</dt><dd>{{ fmt(i.bytesDone) }} of {{ fmt(i.bytesTotal) }}</dd></div>
                <div><dt>Chunks</dt><dd>{{ i.chunks.toLocaleString() }}</dd></div>
                <div><dt>Speed</dt><dd>{{ i.chunksPerSecond.toFixed(1) }} chunks/s</dd></div>
              </dl>
              @if (active()) {
                <p class="muted save-note">New files become searchable each time progress is saved. If the app stops, the next scan picks up from there.</p>
              }
              @if (i.currentFiles.length) {
                <div class="current muted">
                  @for (f of i.currentFiles; track f) {
                    <div class="ell" [title]="f">{{ f }}</div>
                  }
                </div>
              }
              @if (i.recentErrors.length) {
                <details class="errors">
                  <summary>{{ i.recentErrors.length }} {{ i.recentErrors.length === 1 ? 'message' : 'messages' }} from this run</summary>
                  <ul>
                    @for (e of i.recentErrors; track $index) {
                      <li>{{ e }}</li>
                    }
                  </ul>
                </details>
              }
            </div>
          }
        }
        @if (status(); as s) {
          <p class="muted num index-summary">
            Searchable now: {{ s.index.indexed.toLocaleString() }} files, {{ s.index.chunks.toLocaleString() }} chunks, {{ fmt(s.index.diskBytes) }} on disk
            @if (s.activeSpec) {
              · {{ s.activeSpec['embeddingModel'] }} ({{ s.dimensions }}d)
            }
            · stored in {{ s.dataDir }}
          </p>
        }
      </section>

      <section class="card">
        <div class="card-head">
          <h2>Files <span class="muted num">{{ total().toLocaleString() }}</span></h2>
          <div class="row">
            <input #q type="search" placeholder="Filter by path" aria-label="Filter files by path" (input)="setQuery(q.value)" />
            <select #st aria-label="Filter by status" (change)="setStatusFilter(st.value)">
              <option value="">All statuses</option>
              <option value="INDEXED">Indexed ({{ status()?.index?.indexed ?? 0 }})</option>
              <option value="EMPTY">No text ({{ status()?.index?.empty ?? 0 }})</option>
              <option value="FAILED">Failed ({{ status()?.index?.failed ?? 0 }})</option>
            </select>
          </div>
        </div>
        @if (status()?.index?.empty) {
          <p class="muted">Files marked “No text” parsed fine but contain no extractable text. They're usually scanned PDFs, which would need OCR first.</p>
        }
        <div class="table-wrap">
          <table>
            <thead>
              <tr><th>File</th><th>Status</th><th class="r">Size</th><th class="r">Pages</th><th class="r">Chunks</th><th>Indexed</th></tr>
            </thead>
            <tbody>
              @for (f of files(); track f.id) {
                <tr>
                  <td class="file-cell">
                    <a [href]="'/api/files/' + f.id + '/raw'" target="_blank" rel="noopener" [title]="f.path">{{ name(f.path) }}</a>
                    <div class="muted ell" [title]="f.path">{{ dir(f.path) }}</div>
                    @if (f.error) {
                      <div class="err">{{ f.error }}</div>
                    }
                  </td>
                  <td>
                    <span class="tag" [class.bad]="f.status === 'FAILED'" [class.warn]="f.status === 'EMPTY'">{{ statusLabel(f.status) }}</span>
                    @if (f.truncated) {
                      <span class="tag warn">Truncated</span>
                    }
                  </td>
                  <td class="r num">{{ fmt(f.size) }}</td>
                  <td class="r num">{{ f.pages || '–' }}</td>
                  <td class="r num">{{ f.chunks.toLocaleString() }}</td>
                  <td class="num">{{ f.indexedAt | date: 'MMM d, HH:mm' }}</td>
                </tr>
              } @empty {
                <tr><td colspan="6" class="muted center">No files to show.</td></tr>
              }
            </tbody>
          </table>
        </div>
        @if (total() > pageSize) {
          <div class="pager">
            <button type="button" class="btn" [disabled]="offset() === 0" (click)="page(-1)">Previous</button>
            <span class="muted num">{{ offset() + 1 }}–{{ min(offset() + pageSize, total()) }} of {{ total().toLocaleString() }}</span>
            <button type="button" class="btn" [disabled]="offset() + pageSize >= total()" (click)="page(1)">Next</button>
          </div>
        }
      </section>
    </div>
  `,
})
export class LibraryPage {
  private readonly api = inject(Api);
  private readonly store = inject(StatusStore);
  readonly status = this.store.status;
  readonly active = this.store.ingestActive;
  readonly ingest = computed(() => this.status()?.ingest ?? null);
  readonly sources = computed(() => this.store.settings()?.sources ?? []);
  readonly error = signal<string | null>(null);

  readonly pageSize = 50;
  readonly files = signal<FileRecord[]>([]);
  readonly total = signal(0);
  readonly offset = signal(0);
  private query = '';
  private statusFilter = '';
  private debounce?: ReturnType<typeof setTimeout>;

  readonly percent = computed(() => {
    const i = this.ingest();
    return i && i.bytesTotal ? Math.floor((100 * i.bytesDone) / i.bytesTotal) : 0;
  });
  readonly eta = computed(() => duration(this.ingest()?.etaSeconds ?? -1));
  readonly stateLabel = computed(() => {
    const labels: Record<string, string> = {
      SCANNING: 'Scanning folders…',
      RUNNING: 'Indexing',
      CANCELLING: 'Stopping…',
      DONE: 'Last run finished',
      CANCELLED: 'Last run stopped. Scanning again picks up where it left off.',
      FAILED: 'Last run failed. Scanning again picks up where it left off.',
    };
    return labels[this.ingest()?.state ?? ''] ?? '';
  });

  constructor() {
    void this.loadFiles();
    // Refresh the table as an ingest makes progress and when it ends.
    effect(() => {
      const i = this.ingest();
      void i?.filesDone;
      void i?.state;
      void this.status()?.index.files;
      untracked(() => void this.loadFiles());
    });
  }

  fmt = bytes;
  min = Math.min;

  name(p: string) {
    return p.slice(p.lastIndexOf('/') + 1);
  }
  dir(p: string) {
    return p.slice(0, p.lastIndexOf('/'));
  }
  statusLabel(s: string) {
    return s === 'INDEXED' ? 'Indexed' : s === 'EMPTY' ? 'No text' : 'Failed';
  }

  private async loadFiles() {
    try {
      const page = await this.api.files(this.query, this.statusFilter, this.offset(), this.pageSize);
      this.files.set(page.files);
      this.total.set(page.total);
    } catch {
      // The app-level banner covers a server that's down.
    }
  }

  setQuery(v: string) {
    clearTimeout(this.debounce);
    this.debounce = setTimeout(() => {
      this.query = v;
      this.offset.set(0);
      void this.loadFiles();
    }, 200);
  }
  setStatusFilter(v: string) {
    this.statusFilter = v;
    this.offset.set(0);
    void this.loadFiles();
  }
  page(dir: number) {
    this.offset.update((o) => Math.max(0, o + dir * this.pageSize));
    void this.loadFiles();
  }

  private async saveSources(sources: string[]) {
    const cur = await this.api.settings();
    this.store.settings.set(await this.api.saveSettings({ ...cur, sources }));
  }

  async addSource(e: Event, raw: string) {
    e.preventDefault();
    this.error.set(null);
    if (!raw.trim()) return;
    try {
      const check = await this.api.checkSource(raw);
      if (!check.ok) {
        this.error.set(`Can't read the folder ${check.path}. Check the path and its permissions.`);
        return;
      }
      await this.saveSources([...this.sources(), check.path]);
    } catch (err) {
      this.error.set(errorMessage(err));
    }
  }

  async removeSource(s: string) {
    if (!confirm(`Remove ${s}?\n\nIts files stay on disk. They leave the index at the next scan, and adding the folder back means embedding them again.`)) return;
    try {
      await this.saveSources(this.sources().filter((x) => x !== s));
    } catch (err) {
      this.error.set(errorMessage(err));
    }
  }

  private async act(fn: () => Promise<unknown>) {
    this.error.set(null);
    try {
      await fn();
      await this.store.refresh();
    } catch (err) {
      this.error.set(errorMessage(err));
    }
  }

  scan(retry: boolean) {
    return this.act(() => this.api.startIngest(retry));
  }
  cancel() {
    return this.act(() => this.api.cancelIngest());
  }
  reindex() {
    const chunks = this.status()?.index.chunks ?? 0;
    const warning = chunks ? `This deletes the current index (${chunks.toLocaleString()} chunks) and embeds every document again, which can take hours. Search returns partial results until it finishes.\n\nContinue?` : 'Build the index from scratch?';
    if (confirm(warning)) return this.act(() => this.api.reindex());
    return Promise.resolve();
  }
}
