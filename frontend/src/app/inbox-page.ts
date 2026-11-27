import { Component, computed, inject, signal } from '@angular/core';
import { DatePipe } from '@angular/common';
import { RouterLink } from '@angular/router';
import { Api, AuthStore, InboxMessage, MailStore, errorMessage } from './api';

/**
 * The signed-in person's simulated work inbox, laid out like a mail client: subjects on the left, the open message on
 * the right. Opening a message marks it read.
 */
@Component({
  selector: 'app-inbox-page',
  imports: [DatePipe, RouterLink],
  styles: [`
    .mail { display: grid; grid-template-columns: minmax(260px, 360px) minmax(0, 1fr); gap: 0; height: calc(100vh - 170px);
      min-height: 420px; background: var(--surface); border: 1px solid var(--line); border-radius: var(--radius);
      box-shadow: var(--shadow); overflow: hidden; }
    .list { list-style: none; margin: 0; padding: 0; border-right: 1px solid var(--line); overflow-y: auto; }
    .item { display: grid; grid-template-columns: 10px minmax(0, 1fr) auto; gap: 2px 8px; width: 100%; text-align: left;
      font: inherit; color: inherit; background: none; border: 0; border-bottom: 1px solid var(--line); padding: 11px 14px;
      cursor: pointer; }
    .item:hover { background: var(--surface-2); }
    .item.on { background: var(--accent-soft); }
    .item .dot { width: 8px; height: 8px; border-radius: 50%; margin-top: 6px; }
    .item.unread .dot { background: var(--accent); }
    .item .subject { font-size: 14px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
    .item.unread .subject { font-weight: 650; }
    .item .date { font-size: 12px; color: var(--muted); white-space: nowrap; }
    .item .from { grid-column: 2 / 4; font-size: 12px; color: var(--muted); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
    .read { overflow-y: auto; padding: 22px 26px; }
    .read h2 { font-size: 19px; margin: 0 0 8px; }
    .read .meta { font-size: 13px; color: var(--muted); display: flex; flex-wrap: wrap; gap: 4px 14px; padding-bottom: 14px;
      border-bottom: 1px solid var(--line); margin-bottom: 16px; }
    .read pre { white-space: pre-wrap; font: inherit; margin: 0; line-height: 1.6; }
    .none { display: grid; place-items: center; height: 100%; color: var(--muted); }
    @media (max-width: 760px) {
      .mail { grid-template-columns: minmax(0, 1fr); height: auto; }
      .list { border-right: 0; max-height: 320px; }
      .read { border-top: 1px solid var(--line); }
    }
  `],
  template: `
    <div class="page wide">
      <div class="page-head">
        <div>
          <h1>Inbox <span class="muted num" style="font-weight: 500">{{ unread() ? unread() + ' unread' : '' }}</span></h1>
          <p class="muted lead">Email from the service desk: ticket updates and password reset links. Simulated for the demo.</p>
        </div>
        <div class="row">
          @if (auth.staff()) {
            <label class="row small"><input #al type="checkbox" class="toggle" [checked]="all()" (change)="all.set(al.checked); load()" /> Everyone's mail</label>
          }
          <button type="button" class="btn" (click)="load()">Refresh</button>
        </div>
      </div>
      @if (error(); as e) {
        <div class="notice bad" role="alert">{{ e }}</div>
      }
      <div class="mail">
        <ul class="list" aria-label="Messages">
          @for (m of messages(); track m.id) {
            <li>
              <button type="button" class="item" [class.on]="selected()?.id === m.id" [class.unread]="!m.readAt && mine(m)"
                      [attr.aria-current]="selected()?.id === m.id" (click)="open(m)">
                <span class="dot" aria-hidden="true"></span>
                <span class="subject">{{ m.subject }}</span>
                <span class="date">{{ m.at | date: 'MMM d, HH:mm' }}</span>
                <span class="from">{{ sender(m.from) }}{{ all() ? ' → ' + m.to : '' }}</span>
              </button>
            </li>
          } @empty {
            <li class="muted" style="padding: 16px">No messages.</li>
          }
        </ul>
        <article class="read" aria-live="polite">
          @if (selected(); as m) {
            <h2>{{ m.subject }}</h2>
            <div class="meta">
              <span>From {{ m.from }}</span>
              <span>{{ m.at | date: 'medium' }}</span>
              @if (m.ticket) { <a [routerLink]="['/tickets', m.ticket]">Open {{ m.ticket }}</a> }
            </div>
            <pre>{{ m.body }}</pre>
            @if (m.resetToken) {
              <a class="btn primary" style="margin-top: 16px" [routerLink]="['/reset', m.resetToken]">Reset my password</a>
            }
          } @else {
            <div class="none">{{ messages().length ? 'Select a message to read it.' : '' }}</div>
          }
        </article>
      </div>
    </div>
  `,
})
export class InboxPage {
  private readonly api = inject(Api);
  private readonly mail = inject(MailStore);
  readonly auth = inject(AuthStore);
  readonly messages = signal<InboxMessage[]>([]);
  readonly selected = signal<InboxMessage | null>(null);
  readonly all = signal(false);
  readonly error = signal<string | null>(null);
  readonly unread = computed(() => this.messages().filter((m) => !m.readAt && this.mine(m)).length);

  constructor() {
    void this.load();
  }

  mine(m: InboxMessage) {
    return m.to === this.auth.person()?.id;
  }

  /** "Acme Service Desk <servicedesk@…>" reads better in the list as just the name. */
  sender(from: string) {
    return from.replace(/\s*<[^>]*>\s*$/, '');
  }

  async load() {
    try {
      const list = await this.api.inbox(this.all());
      this.messages.set(list);
      const current = this.selected();
      this.selected.set(current ? list.find((m) => m.id === current.id) ?? null : null);
      void this.mail.refresh();
    } catch (err) {
      this.error.set(errorMessage(err));
    }
  }

  async open(m: InboxMessage) {
    this.selected.set(m);
    if (m.readAt || !this.mine(m)) return;
    try {
      const read = await this.api.markRead(m.id);
      this.messages.update((list) => list.map((x) => (x.id === m.id ? read : x)));
      this.selected.set(read);
      void this.mail.refresh();
    } catch (err) {
      this.error.set(errorMessage(err));
    }
  }
}
