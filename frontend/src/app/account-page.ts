import { Component, inject, signal } from '@angular/core';
import { DatePipe } from '@angular/common';
import { RouterLink } from '@angular/router';
import { Api, AuthStore, NetworkAccount, errorMessage } from './api';

/** The signed-in person's simulated network account. */
@Component({
  selector: 'app-account-page',
  imports: [DatePipe, RouterLink],
  styles: [`
    .acct { display: flex; align-items: center; gap: 14px; flex-wrap: wrap; }
  `],
  template: `
    <div class="page">
      <h1>My account</h1>
      <p class="muted lead">Your Acme network account, used to sign in to your laptop and email. It's simulated for the demo.</p>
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
              <a routerLink="/tickets">file a ticket</a> saying you're locked out. Password reset links arrive in your
              <a routerLink="/inbox">inbox</a>.
            </p>
            <button type="button" class="btn" [disabled]="busy()" (click)="lockout()">Simulate 5 failed sign-ins</button>
          }
        }
      </section>
    </div>
  `,
})
export class AccountPage {
  private readonly api = inject(Api);
  readonly auth = inject(AuthStore);
  readonly account = signal<NetworkAccount | null>(null);
  readonly busy = signal(false);
  readonly error = signal<string | null>(null);

  constructor() {
    this.api.myAccount().then((a) => this.account.set(a)).catch((err) => this.error.set(errorMessage(err)));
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
