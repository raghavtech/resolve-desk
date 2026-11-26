import { Component, computed, inject, signal } from '@angular/core';
import { DatePipe } from '@angular/common';
import { Api, CATEGORY_LABELS, OrgView, Person, errorMessage } from './api';

/** The simulated company: departments, support groups (each with the AI specialist in it) and network accounts. */
@Component({
  selector: 'app-directory-page',
  imports: [DatePipe],
  styles: [`
    .groups { display: grid; grid-template-columns: repeat(auto-fill, minmax(260px, 1fr)); gap: 12px; }
    .group { border: 1px solid var(--line); border-radius: var(--radius); padding: 12px 14px; background: var(--surface); }
    .group h3 { margin: 0 0 2px; font-size: 15px; }
    .member { display: flex; align-items: center; gap: 8px; padding: 4px 0; font-size: 13px; }
    .avatar.ai { background: var(--accent); color: var(--accent-ink); }
    .flow { font-size: 12px; color: var(--muted); margin-top: 8px; }
  `],
  template: `
    <div class="page wide">
      <div class="card-head">
        <div>
          <h1>{{ org()?.company ?? 'Company' }} directory</h1>
          <p class="muted lead">
            Support groups and the people in them. The AI specialist is a member of every group: tickets are routed to a
            group, worked by the AI specialist first, and handed to the group's people when it can't resolve them.
            Network accounts are simulated.
          </p>
        </div>
        <button type="button" class="btn" [disabled]="busy()" (click)="resetAll()">Reset demo accounts</button>
      </div>
      @if (error(); as e) {
        <div class="notice bad" role="alert">{{ e }}</div>
      }

      @if (org(); as o) {
        <section class="card">
          <h2>Support groups</h2>
          <div class="groups">
            @for (g of o.groups; track g.name) {
              <div class="group">
                <h3>{{ g.name }}</h3>
                <p class="muted small">{{ labels[g.category] }} · {{ g.description }}</p>
                @if (g.includesAi) {
                  <div class="member"><span class="avatar ai">AI</span><span><b>AI Specialist</b> <span class="muted">· first assignee</span></span></div>
                }
                @for (id of g.members; track id) {
                  @if (person(id); as p) {
                    <div class="member">
                      <span class="avatar">{{ initials(p) }}</span>
                      <span>{{ p.name }} <span class="muted">· {{ p.title }} · {{ open(id) }} open</span></span>
                    </div>
                  }
                }
                <div class="flow">New ticket → AI Specialist → hand-off to {{ g.members.length }} {{ g.members.length === 1 ? 'person' : 'people' }}</div>
              </div>
            }
          </div>
        </section>

        <section class="card">
          <h2>People and network accounts</h2>
          <p class="muted small">Lock an account to set up the demo: it's as if the person typed the wrong password {{ 5 }} times.
            Then sign in as them and file "I'm locked out".</p>
          <div class="table-wrap">
            <table>
              <thead><tr><th>Name</th><th>Department</th><th>Role</th><th>Username</th><th>Network account</th><th></th></tr></thead>
              <tbody>
                @for (row of o.people; track row.person.id) {
                  <tr>
                    <td><b>{{ row.person.name }}</b><div class="muted small">{{ row.person.title }} · {{ row.person.location }}</div></td>
                    <td>{{ dept(row.person.department) }}</td>
                    <td>{{ roleLabel(row.person) }}</td>
                    <td><code>{{ row.person.username }}</code></td>
                    <td>
                      @if (row.account; as a) {
                        @if (a.locked) {
                          <span class="tag warn">Locked</span> <span class="muted small">{{ a.lockedAt | date: 'MMM d, HH:mm' }}</span>
                        } @else {
                          <span class="tag ok">Active</span>
                          @if (a.unlockedBy) { <span class="muted small"> unlocked by {{ who(a.unlockedBy) }}</span> }
                        }
                        @if (a.passwordLastSet) { <div class="muted small">Password set {{ a.passwordLastSet | date: 'MMM d, HH:mm' }}</div> }
                      } @else {
                        <span class="muted small">No account</span>
                      }
                    </td>
                    <td>
                      @if (row.account; as a) {
                        @if (a.locked) {
                          <button type="button" class="link" [disabled]="busy()" (click)="unlock(row.person.id)">Unlock</button>
                        } @else {
                          <button type="button" class="link" [disabled]="busy()" (click)="lock(row.person.id)">Simulate lockout</button>
                        }
                      }
                    </td>
                  </tr>
                }
              </tbody>
            </table>
          </div>
        </section>
      } @else if (!error()) {
        <p class="muted">Loading…</p>
      }
    </div>
  `,
})
export class DirectoryPage {
  private readonly api = inject(Api);
  readonly labels = CATEGORY_LABELS;
  readonly org = signal<OrgView | null>(null);
  readonly error = signal<string | null>(null);
  readonly busy = signal(false);
  private readonly byId = computed(() => new Map((this.org()?.people ?? []).map((r) => [r.person.id, r])));

  constructor() {
    void this.load();
  }

  person(id: string): Person | undefined {
    return this.byId().get(id)?.person;
  }

  open(id: string) {
    return this.byId().get(id)?.openAssigned ?? 0;
  }

  who(idOrName: string) {
    return this.person(idOrName)?.name ?? (idOrName === 'AI0001' ? 'AI Specialist' : idOrName);
  }

  initials(p: Person) {
    return p.name.split(' ').map((w) => w[0]).slice(0, 2).join('');
  }

  dept(id: string) {
    return this.org()?.departments.find((d) => d.id === id)?.name ?? id;
  }

  roleLabel(p: Person) {
    return { EMPLOYEE: 'Employee', AGENT: 'Support staff', ADMIN: 'IT admin', AI: 'AI specialist' }[p.role];
  }

  async load() {
    try {
      this.org.set(await this.api.org());
    } catch (err) {
      this.error.set(errorMessage(err));
    }
  }

  lock(id: string) {
    return this.run(() => this.api.lockAccount(id));
  }

  unlock(id: string) {
    return this.run(() => this.api.unlockAccount(id));
  }

  resetAll() {
    if (!confirm('Unlock every account and clear the simulated inbox and reset links?')) return;
    return this.run(() => this.api.resetDirectory());
  }

  private async run(fn: () => Promise<unknown>) {
    this.busy.set(true);
    this.error.set(null);
    try {
      await fn();
      await this.load();
    } catch (err) {
      this.error.set(errorMessage(err));
    } finally {
      this.busy.set(false);
    }
  }
}
