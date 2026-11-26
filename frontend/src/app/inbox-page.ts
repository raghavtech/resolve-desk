import { Component, inject, signal } from '@angular/core';
import { DatePipe } from '@angular/common';
import { RouterLink } from '@angular/router';
import { Api, AuthStore, InboxMessage, NetworkAccount, errorMessage } from './api';

/** The signed-in person's simulated network account and email inbox. */
@Component({
  selector: 'app-inbox-page',
  imports: [DatePipe, RouterLink],
  styles: [`
    .msg { border-top: 1px solid var(--line); padding: 12px 0; }
    .msg:first-child { border-top: 0; }
    .msg pre { white-space: pre-wrap; font: inherit; margin: 6px 0 0; }
    .acct { display: flex; align-items: center; gap: 14px; flex-wrap: wrap; }
  `],
  template: `
    <div class="page">
      <h1>My account</h1>
      <p class="muted lead">Your Acme network account (laptop and email sign-in) and your work inbox. Both are simulated for the demo.</p>
      @if (error(); as e) {
        <div class="notice bad" role="alert">{{ e }}</div>
      }

      <section class="card">
        <h2>Network account</h2>
        @if (account(); as a) {
          <div class="acct">
            <span><b>{{ auth.person()?.username }}</b> <span class="muted">· {{ auth.person()?.email }}</span></span>
            @if (a.locked) {
              <span class="tag warn">Locked after {{ a.failedAttempts }} failed sign-ins</span>
            } @else {
              <span class="tag ok">Active</span>
            }
            @if (a.passwordLastSet) {
              <span class="muted small">Password last set {{ a.passwordLastSet | date: 'medium' }}</span>
            }
          </div>
          @if (!a.locked) {
            <p class="muted small" style="margin-top: 10px">
              To try the AI specialist, lock your account, then
              <a routerLink="/tickets">file a ticket</a> saying you're locked out.
            </p>
            <button type="button" class="btn" [disabled]="busy()" (click)="lockout()">Simulate 5 failed sign-ins</button>
          }
        }
      </section>

      <section class="card">
        <div class="card-head">
          <h2>Inbox <span class="muted num">{{ messages().length }}</span></h2>
          <div class="row">
            @if (auth.staff()) {
              <label class="row"><input #al type="checkbox" class="toggle" [checked]="all()" (change)="all.set(al.checked); load()" /> Everyone's mail</label>
            }
            <button type="button" class="link" (click)="load()">Refresh</button>
          </div>
        </div>
        @for (m of messages(); track m.id) {
          <div class="msg">
            <div class="row" style="justify-content: space-between">
              <b>{{ m.subject }}</b>
              <span class="muted small">{{ m.at | date: 'MMM d, HH:mm' }}</span>
            </div>
            <div class="muted small">From {{ m.from }}{{ all() ? ' · to ' + m.to : '' }}
              @if (m.ticket) { · <a [routerLink]="['/tickets', m.ticket]">{{ m.ticket }}</a> }
            </div>
            <pre>{{ m.body }}</pre>
            @if (m.resetToken) {
              <a class="btn primary" style="margin-top: 8px" [routerLink]="['/reset', m.resetToken]">Reset my password</a>
            }
          </div>
        } @empty {
          <p class="muted">No messages.</p>
        }
      </section>
    </div>
  `,
})
export class InboxPage {
  private readonly api = inject(Api);
  readonly auth = inject(AuthStore);
  readonly account = signal<NetworkAccount | null>(null);
  readonly messages = signal<InboxMessage[]>([]);
  readonly all = signal(false);
  readonly busy = signal(false);
  readonly error = signal<string | null>(null);

  constructor() {
    void this.load();
  }

  async load() {
    try {
      const [a, m] = await Promise.all([this.api.myAccount(), this.api.inbox(this.all())]);
      this.account.set(a);
      this.messages.set(m);
    } catch (err) {
      this.error.set(errorMessage(err));
    }
  }

  async lockout() {
    this.busy.set(true);
    try {
      this.account.set(await this.api.simulateLockout());
    } catch (err) {
      this.error.set(errorMessage(err));
    } finally {
      this.busy.set(false);
    }
  }
}
