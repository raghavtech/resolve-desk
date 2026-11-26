import { Component, effect, inject, input, signal, untracked } from '@angular/core';
import { DatePipe } from '@angular/common';
import { RouterLink } from '@angular/router';
import { Api, errorMessage } from './api';

/** Where a reset link from the inbox leads. The link only works for the person it was sent to. */
@Component({
  selector: 'app-reset-page',
  imports: [DatePipe, RouterLink],
  template: `
    <div class="page narrow">
      <h1>Set a new network password</h1>
      @if (error(); as e) {
        <div class="notice bad" role="alert">{{ e }}</div>
      }
      @if (done()) {
        <div class="notice ok">Your password is set and your account is unlocked. You can sign in to your laptop and email again.</div>
        <a routerLink="/inbox">Back to my account</a>
      } @else if (info(); as i) {
        @if (!i.mine) {
          <div class="notice bad">This link isn't for your account.</div>
        } @else if (i.used) {
          <div class="notice warn">This link was already used. Ask for a new one if you need it.</div>
        } @else if (!i.valid) {
          <div class="notice warn">This link has expired. File a ticket to get a new one.</div>
        } @else {
          <section class="card">
            <p class="muted small">The link expires {{ i.expiresAt | date: 'medium' }}. Use at least 12 characters with letters and numbers.
              This is a simulation: the password isn't stored anywhere.</p>
            <form class="ticket-form" (submit)="submit($event)">
              <label class="stack">New password
                <input #p1 type="password" autocomplete="new-password" (input)="pw.set(p1.value)" />
              </label>
              <label class="stack">Confirm
                <input #p2 type="password" autocomplete="new-password" (input)="pw2.set(p2.value)" />
              </label>
              <button type="submit" class="btn primary" [disabled]="busy() || !pw() || pw() !== pw2()">Set password</button>
              @if (pw2() && pw() !== pw2()) { <span class="muted small">The passwords don't match.</span> }
            </form>
          </section>
        }
      } @else if (!error()) {
        <p class="muted">Checking the link…</p>
      }
    </div>
  `,
})
export class ResetPage {
  private readonly api = inject(Api);
  readonly token = input.required<string>();
  readonly info = signal<{ valid: boolean; used: boolean; expiresAt: string | null; mine: boolean } | null>(null);
  readonly pw = signal('');
  readonly pw2 = signal('');
  readonly busy = signal(false);
  readonly done = signal(false);
  readonly error = signal<string | null>(null);

  constructor() {
    effect(() => {
      const t = this.token();
      untracked(() => void this.check(t));
    });
  }

  private async check(t: string) {
    try {
      this.info.set(await this.api.resetLink(t));
    } catch (err) {
      this.error.set(errorMessage(err));
    }
  }

  async submit(e: Event) {
    e.preventDefault();
    this.busy.set(true);
    this.error.set(null);
    try {
      await this.api.completeReset(this.token(), this.pw());
      this.done.set(true);
    } catch (err) {
      this.error.set(errorMessage(err));
    } finally {
      this.busy.set(false);
    }
  }
}
