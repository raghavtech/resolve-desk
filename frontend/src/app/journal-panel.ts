import { Component, ElementRef, computed, effect, inject, input, output, signal, untracked, viewChild } from '@angular/core';
import { DatePipe } from '@angular/common';
import { Api, JournalEntry, errorMessage } from './api';

/**
 * The ticket's conversation. Comments are visible to the requester. Work notes are for support staff only: the AI's
 * problem interpretation on a hand-off, approvals, internal notes. The server leaves work notes out for requesters.
 */
@Component({
  selector: 'app-journal-panel',
  imports: [DatePipe],
  styles: [`
    .entries { list-style: none; margin: 0; padding: 0; }
    .entry { border: 1px solid var(--line); border-radius: var(--radius); padding: 10px 12px; margin-bottom: 10px; background: var(--surface); }
    .entry.WORK_NOTE { background: var(--warn-bg); border-color: transparent; }
    /* The AI specialist's replies look different, so a requester always knows a reply was generated. */
    .entry.ai.COMMENT { background: var(--ai-bg); border-color: var(--ai-line); border-left: 3px solid var(--ai-ink); }
    .ai-tag { font-size: 11px; font-weight: 650; color: var(--ai-ink); border: 1px solid var(--ai-line); border-radius: 4px; padding: 0 5px; line-height: 16px; }
    .entry.WORK_NOTE .text, .entry.WORK_NOTE .meta { color: var(--warn-ink); }
    .meta { display: flex; gap: 8px; align-items: center; font-size: 12px; color: var(--muted); flex-wrap: wrap; }
    .text { white-space: pre-wrap; margin-top: 6px; font-size: 14px; }
    .kindtag { font-size: 11px; font-weight: 650; text-transform: uppercase; letter-spacing: 0.03em; }
    .compose { margin-bottom: 16px; padding-bottom: 16px; border-bottom: 1px solid var(--line); }
    .compose textarea { width: 100%; }
    .files { list-style: none; margin: 8px 0 0; padding: 0; display: flex; flex-wrap: wrap; gap: 6px; }
    .file-chip { display: inline-flex; align-items: center; gap: 6px; font-size: 13px; padding: 3px 10px; border: 1px solid var(--line);
      border-radius: 99px; background: var(--surface-2); color: var(--ink); text-decoration: none; }
    a.file-chip:hover { border-color: var(--accent); }
    .filters { display: flex; gap: 6px; }
  `],
  template: `
    <section class="card">
      <div class="card-head">
        <h2>Activity <span class="muted num">{{ shown().length }}</span></h2>
        @if (staff()) {
          <div class="seg" role="group" aria-label="Show">
            <button type="button" [class.on]="filter() === 'all'" (click)="filter.set('all')">All</button>
            <button type="button" [class.on]="filter() === 'COMMENT'" (click)="filter.set('COMMENT')">Comments</button>
            <button type="button" [class.on]="filter() === 'WORK_NOTE'" (click)="filter.set('WORK_NOTE')">Work notes</button>
          </div>
        }
      </div>
      @if (error(); as e) {
        <div class="notice bad" role="alert">{{ e }}</div>
      }

      @if (!closed() || staff()) {
        <form class="compose" (submit)="post($event)">
          @if (staff()) {
            <div class="seg" role="group" aria-label="Entry type" style="margin-bottom: 8px">
              <button type="button" [class.on]="kind() === 'COMMENT'" (click)="kind.set('COMMENT')">Comment to requester</button>
              <button type="button" [class.on]="kind() === 'WORK_NOTE'" (click)="kind.set('WORK_NOTE')">Work note (staff only)</button>
            </div>
          }
          <textarea #tx class="plain" rows="3" maxlength="20000"
                    [placeholder]="kind() === 'WORK_NOTE' ? 'Notes for the support team' : staff() ? 'Visible to the requester' : 'Add details, ask for an update, or reply to the support team'"
                    [value]="text()" (input)="text.set(tx.value)" aria-label="Comment"></textarea>
          @if (files().length) {
            <ul class="files">
              @for (f of files(); track $index) {
                <li><span class="file-chip">📎 {{ f.name }} <span class="muted">{{ size(f.size) }}</span>
                  <button type="button" class="link" (click)="removeFile($index)" [attr.aria-label]="'Remove ' + f.name">×</button></span></li>
              }
            </ul>
          }
          <input #picker type="file" multiple hidden (change)="addFiles(picker)" />
          <div class="row" style="margin-top: 8px">
            <button type="submit" class="btn primary" [disabled]="(!text().trim() && !files().length) || posting()">
              {{ posting() ? 'Posting…' : kind() === 'WORK_NOTE' ? 'Add work note' : 'Post comment' }}
            </button>
            <button type="button" class="btn" (click)="picker.click()">Attach files</button>
            <span class="muted small">Logs, screenshots or documents, up to 10 MB each.</span>
          </div>
        </form>
      } @else {
        <p class="muted small">This ticket is closed. Reopen it to add more.</p>
      }

      <ol class="entries">
        @for (e of shown(); track e.id) {
          <li [class]="'entry ' + e.kind + (e.authorRole === 'AI' ? ' ai' : '')">
            <div class="meta">
              @if (e.authorRole === 'AI') { <span class="avatar ai sm" aria-hidden="true">AI</span> }
              <b>{{ e.authorName }}</b>
              @if (e.authorRole === 'AI') { <span class="ai-tag">AI-generated</span> }
              @if (e.kind === 'WORK_NOTE') { <span class="kindtag">Work note · staff only</span> }
              @if (e.tag) { <span>· {{ tagLabel(e.tag) }}</span> }
              <span>· {{ e.at | date: 'MMM d, HH:mm' }}</span>
            </div>
            @if (e.text) { <div class="text">{{ e.text }}</div> }
            @if (e.attachments?.length) {
              <ul class="files">
                @for (a of e.attachments; track a.id) {
                  <li><a class="file-chip" [href]="url(a.id)" download>📎 {{ a.name }} <span class="muted">{{ size(a.size) }}</span></a></li>
                }
              </ul>
            }
          </li>
        } @empty {
          <p class="muted">No activity yet.</p>
        }
      </ol>
    </section>
  `,
})
export class JournalPanel {
  private readonly api = inject(Api);
  private readonly host = inject(ElementRef<HTMLElement>);
  readonly number = input.required<string>();
  readonly staff = input(false);
  readonly closed = input(false);
  readonly requester = input(false);
  readonly files = signal<File[]>([]);
  private readonly picker = viewChild<ElementRef<HTMLInputElement>>('picker');
  /** Bumped by the page when something else (the AI) may have added entries. */
  readonly refresh = input(0);
  readonly posted = output<void>();

  readonly entries = signal<JournalEntry[]>([]);
  readonly filter = signal<'all' | 'COMMENT' | 'WORK_NOTE'>('all');
  readonly kind = signal<'COMMENT' | 'WORK_NOTE'>('COMMENT');
  readonly text = signal('');
  readonly posting = signal(false);
  readonly error = signal<string | null>(null);
  /** Newest first, so the latest reply is right under the comment box. */
  readonly shown = computed(() => this.entries().filter((e) => this.filter() === 'all' || e.kind === this.filter()).slice().reverse());

  constructor() {
    effect(() => {
      const n = this.number();
      this.refresh();
      untracked(() => void this.load(n));
    });
  }

  tagLabel(tag: string) {
    return { question: 'question', resolution: 'resolution', steps: 'suggested steps', handoff: 'hand-off',
      approval: 'approval', status: 'status update', followup: 'follow-up', reopen: 'reopened', assign: 'assignment',
      closed: 'closed the ticket', attachment: 'files' }[tag] ?? tag;
  }

  /** Opens the file picker; the page's "Attach files" button uses this too. */
  pickFiles() {
    this.picker()?.nativeElement.click();
  }

  addFiles(input: HTMLInputElement) {
    const picked = Array.from(input.files ?? []);
    input.value = '';
    const tooBig = picked.filter((f) => f.size > 10 * 1024 * 1024);
    this.error.set(tooBig.length ? `${tooBig.map((f) => f.name).join(', ')} is larger than 10 MB.` : null);
    this.files.update((list) => [...list, ...picked.filter((f) => f.size <= 10 * 1024 * 1024)].slice(0, 5));
    // The page's own "Attach files" button may be far above the comment box.
    this.host.nativeElement.scrollIntoView({ behavior: 'smooth', block: 'start' });
  }

  removeFile(i: number) {
    this.files.update((list) => list.filter((_, j) => j !== i));
  }

  url(id: string) {
    return this.api.attachmentUrl(this.number(), id);
  }

  size(bytes: number) {
    return bytes < 1024 ? `${bytes} B` : bytes < 1024 * 1024 ? `${Math.round(bytes / 1024)} KB` : `${(bytes / 1024 / 1024).toFixed(1)} MB`;
  }

  async load(n: string) {
    try {
      this.entries.set(await this.api.journal(n));
    } catch (err) {
      this.error.set(errorMessage(err));
    }
  }

  async post(e: Event) {
    e.preventDefault();
    this.posting.set(true);
    this.error.set(null);
    try {
      const kind = this.staff() ? this.kind() : 'COMMENT';
      if (this.files().length) {
        await this.api.attach(this.number(), this.files(), this.text().trim(), kind);
      } else {
        await this.api.addJournal(this.number(), this.text().trim(), kind);
      }
      this.text.set('');
      this.files.set([]);
      await this.load(this.number());
      this.posted.emit();
    } catch (err) {
      this.error.set(errorMessage(err));
    } finally {
      this.posting.set(false);
    }
  }
}
