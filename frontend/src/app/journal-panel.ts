import { Component, computed, effect, inject, input, output, signal, untracked } from '@angular/core';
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
    .entry.WORK_NOTE .text, .entry.WORK_NOTE .meta { color: var(--warn-ink); }
    .meta { display: flex; gap: 8px; align-items: center; font-size: 12px; color: var(--muted); flex-wrap: wrap; }
    .text { white-space: pre-wrap; margin-top: 6px; font-size: 14px; }
    .kindtag { font-size: 11px; font-weight: 650; text-transform: uppercase; letter-spacing: 0.03em; }
    .compose textarea { width: 100%; }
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
      <ol class="entries">
        @for (e of shown(); track e.id) {
          <li class="entry" [class]="'entry ' + e.kind">
            <div class="meta">
              @if (e.authorRole === 'AI') { <span class="avatar ai sm" aria-hidden="true">AI</span> }
              <b>{{ e.authorName }}</b>
              <span class="kindtag">{{ e.kind === 'WORK_NOTE' ? 'Work note · staff only' : 'Comment' }}</span>
              @if (e.tag) { <span>· {{ tagLabel(e.tag) }}</span> }
              <span>· {{ e.at | date: 'MMM d, HH:mm' }}</span>
            </div>
            <div class="text">{{ e.text }}</div>
          </li>
        } @empty {
          <p class="muted">No comments yet.</p>
        }
      </ol>

      @if (!closed() || staff()) {
        <form class="compose ticket-form" (submit)="post($event)">
          @if (staff()) {
            <div class="seg" role="group" aria-label="Entry type">
              <button type="button" [class.on]="kind() === 'COMMENT'" (click)="kind.set('COMMENT')">Comment to requester</button>
              <button type="button" [class.on]="kind() === 'WORK_NOTE'" (click)="kind.set('WORK_NOTE')">Work note (staff only)</button>
            </div>
          }
          <textarea #tx class="plain" rows="3" maxlength="20000"
                    [placeholder]="kind() === 'WORK_NOTE' ? 'Notes for the support team' : staff() ? 'Visible to the requester' : 'Reply or add details'"
                    [value]="text()" (input)="text.set(tx.value)"></textarea>
          <div class="row">
            <button type="submit" class="btn primary" [disabled]="!text().trim() || posting()">{{ kind() === 'WORK_NOTE' ? 'Add work note' : 'Post comment' }}</button>
          </div>
        </form>
      }
    </section>
  `,
})
export class JournalPanel {
  private readonly api = inject(Api);
  readonly number = input.required<string>();
  readonly staff = input(false);
  readonly closed = input(false);
  /** Bumped by the page when something else (the AI) may have added entries. */
  readonly refresh = input(0);
  readonly posted = output<void>();

  readonly entries = signal<JournalEntry[]>([]);
  readonly filter = signal<'all' | 'COMMENT' | 'WORK_NOTE'>('all');
  readonly kind = signal<'COMMENT' | 'WORK_NOTE'>('COMMENT');
  readonly text = signal('');
  readonly posting = signal(false);
  readonly error = signal<string | null>(null);
  readonly shown = computed(() => this.entries().filter((e) => this.filter() === 'all' || e.kind === this.filter()));

  constructor() {
    effect(() => {
      const n = this.number();
      this.refresh();
      untracked(() => void this.load(n));
    });
  }

  tagLabel(tag: string) {
    return { question: 'question', resolution: 'resolution', steps: 'suggested steps', handoff: 'hand-off',
      approval: 'approval', status: 'update', followup: 'follow-up', reopen: 'reopened', assign: 'assignment' }[tag] ?? tag;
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
      await this.api.addJournal(this.number(), this.text().trim(), this.staff() ? this.kind() : 'COMMENT');
      this.text.set('');
      await this.load(this.number());
      this.posted.emit();
    } catch (err) {
      this.error.set(errorMessage(err));
    } finally {
      this.posting.set(false);
    }
  }
}
