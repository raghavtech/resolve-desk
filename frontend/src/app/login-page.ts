import { Component, inject, signal } from '@angular/core';
import { Router } from '@angular/router';
import { Api, AuthStore, Role, StatusStore, errorMessage } from './api';

@Component({
  selector: 'app-login-page',
  template: `
    <div class="login-wrap">
      <section class="card login-card">
        <div class="brand big"><img src="favicon.svg" alt="" width="28" height="28" />Acme Service Desk</div>
        <p class="muted">Sign in to file and track IT, HR and customer service tickets.</p>
        <p class="muted small">Powered by ResolveDesk</p>
        @if (error(); as e) {
          <div class="notice bad" role="alert">{{ e }}</div>
        }
        <form class="ticket-form" (submit)="submit($event)">
          <label class="stack">Username
            <input #u type="text" autocomplete="username" placeholder="first.last" [value]="username()" (input)="username.set(u.value)" required />
          </label>
          <label class="stack">Password
            <input #pw type="password" autocomplete="current-password" [value]="password()" (input)="password.set(pw.value)" required />
          </label>
          <button type="submit" class="btn primary" [disabled]="busy() || !username().trim() || !password()">{{ busy() ? 'Signing in…' : 'Sign in' }}</button>
        </form>
      </section>

      <section class="card login-card demo">
        <h2>Demo accounts</h2>
        <p class="muted small">Everyone shares the demo password <code>acme123</code>, unless the server sets another with
          <code>resolvedesk.demo-password</code>. Choose a person to fill in their username.</p>
        @for (g of groups(); track g.role) {
          <p class="small-title muted">{{ g.label }}</p>
          <div class="demo-list">
            @for (a of g.people; track a.username) {
              <button type="button" class="chip" [class.on]="username() === a.username" (click)="username.set(a.username)" [title]="a.title">
                {{ a.name }} <span class="muted">· {{ a.title }}</span>
              </button>
            }
          </div>
        }
      </section>
    </div>
  `,
})
export class LoginPage {
  private readonly api = inject(Api);
  private readonly auth = inject(AuthStore);
  private readonly store = inject(StatusStore);
  private readonly router = inject(Router);

  readonly username = signal('');
  readonly password = signal('');
  readonly busy = signal(false);
  readonly error = signal<string | null>(null);
  readonly groups = signal<{ role: Role; label: string; people: { username: string; name: string; title: string }[] }[]>([]);

  constructor() {
    void this.loadDemo();
  }

  private async loadDemo() {
    try {
      const all = await this.api.demoAccounts();
      const labels: [Role, string][] = [['EMPLOYEE', 'Employees'], ['AGENT', 'Support staff'], ['ADMIN', 'IT admin']];
      this.groups.set(labels.map(([role, label]) => ({ role, label, people: all.filter((a) => a.role === role) })));
    } catch {
      // The form still works without the list.
    }
  }

  async submit(e: Event) {
    e.preventDefault();
    this.busy.set(true);
    this.error.set(null);
    try {
      const me = await this.api.login(this.username().trim(), this.password());
      this.auth.set(me);
      if (me.admin) void this.store.loadSettings();
      await this.router.navigate([me.staff ? '/dashboard' : '/tickets']);
    } catch (err) {
      this.error.set(errorMessage(err));
    } finally {
      this.busy.set(false);
    }
  }
}
