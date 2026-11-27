import { Component, effect, inject, input, signal, untracked } from '@angular/core';
import { DatePipe } from '@angular/common';
import { Router, RouterLink } from '@angular/router';
import { Api, AuthStore, CATEGORY_LABELS, OrgView, PersonDetail, avatarUrl, errorMessage } from './api';
import { ConfirmDialog } from './confirm-dialog';
import { PersonForm } from './org-forms';
import { PickItem, PickerDialog } from './picker-dialog';

/** A user's record: profile, manager and reports, groups, roles and where each comes from, and their network account. */
@Component({
  selector: 'app-person-page',
  imports: [DatePipe, RouterLink, PersonForm, ConfirmDialog, PickerDialog],
  styles: [`
    .layout { display: grid; grid-template-columns: minmax(0, 1fr) 300px; gap: 20px; align-items: start; }
    .layout > div > .card:first-child, aside .card { margin-top: 0; }
    .label { font-size: 13px; font-weight: 600; color: var(--muted); text-transform: uppercase; letter-spacing: 0.05em; margin: 0 0 8px; }
    .facts { display: grid; grid-template-columns: 100px minmax(0, 1fr); gap: 8px 10px; margin: 0; font-size: 14px; }
    .facts dt { color: var(--muted); font-size: 13px; }
    .facts dd { margin: 0; overflow-wrap: anywhere; }
    .head { display: flex; gap: 18px; align-items: center; }
    .photo { width: 72px; height: 72px; border-radius: 50%; object-fit: cover; border: 1px solid var(--line); }
    .photo.initials { display: inline-flex; align-items: center; justify-content: center; background: var(--surface-2); color: var(--muted); font-size: 26px; font-weight: 650; }
    td.wrap { white-space: normal; }
    .actions { display: flex; gap: 8px; flex-wrap: wrap; }
    .sec-head { display: flex; align-items: center; justify-content: space-between; margin-bottom: 8px; }
    .sec-head .label { margin: 0; }
    .photo.off { opacity: 0.5; }
    @media (max-width: 980px) { .layout { grid-template-columns: minmax(0, 1fr); } }
  `],
  template: `
    <div class="page wide">
      <p class="crumbs"><a routerLink="/directory">Directory</a> / <a routerLink="/directory" [queryParams]="{ tab: 'users' }">Users</a> / {{ id() }}</p>
      @if (error(); as e) { <div class="notice bad" role="alert">{{ e }}</div> }
      @if (d(); as d) {
        <div class="page-head">
          <div class="head">
            @if (d.view.avatar) { <img class="photo" [class.off]="!d.view.active" [src]="photo(d)" alt="" /> } @else { <span class="photo initials" aria-hidden="true">{{ initials(d.view.person.name) }}</span> }
            <div>
              <h1 style="margin: 0">{{ d.view.person.name }} @if (!d.view.active) { <span class="tag warn" style="vertical-align: middle; font-size: 13px">Deactivated</span> }</h1>
              <p class="muted" style="margin: 2px 0 0">{{ d.view.person.title }} · {{ d.departmentName }} · {{ d.view.person.location }}</p>
            </div>
          </div>
          @if (auth.admin()) {
            <div class="actions">
              <button type="button" class="btn" [disabled]="busy()" (click)="editing.set(true)">Edit</button>
              @if (d.view.active) {
                <button type="button" class="btn" [disabled]="busy() || isMe()" [title]="isMe() ? 'You can’t deactivate yourself' : 'They can’t sign in or be assigned tickets; their history stays'" (click)="setActive(false)">Deactivate</button>
              } @else {
                <button type="button" class="btn" [disabled]="busy()" (click)="setActive(true)">Reactivate</button>
              }
              <button type="button" class="btn danger" [disabled]="busy() || isMe()" [title]="isMe() ? 'You can’t delete yourself' : ''" (click)="deleting.set(true)">Delete</button>
            </div>
          }
        </div>
        @if (!d.view.active) { <div class="notice warn">This user is deactivated: they can't sign in, aren't offered for assignment, and don't appear in groups. Their tickets and history are kept.</div> }
        <div class="layout">
          <div>
            <section class="card">
              <h2 class="label">Roles</h2>
              <div class="table-wrap">
                <table>
                  <thead><tr><th>Role</th><th>What it allows</th><th>Granted by</th></tr></thead>
                  <tbody>
                    @for (r of d.roles; track r.id) {
                      <tr>
                        <td><span class="tag" [class.plain]="r.id === 'employee'">{{ r.name }}</span></td>
                        <td class="wrap small">{{ r.description }}</td>
                        <td class="wrap small">
                          @for (s of r.sources; track s) {
                            <div>
                              @if (s.startsWith('Group: ')) { <span class="muted">Inherited from group&nbsp;</span><a [routerLink]="['/directory/groups', s.slice(7)]">{{ s.slice(7) }}</a> }
                              @else { {{ s }} }
                            </div>
                          }
                        </td>
                      </tr>
                    }
                  </tbody>
                </table>
              </div>
            </section>

            <section class="card">
              <div class="sec-head">
                <h2 class="label">Groups <span class="num">{{ d.groups.length }}</span></h2>
                @if (auth.admin()) { <button type="button" class="btn" [disabled]="busy()" (click)="picking.set(true)">Add to groups</button> }
              </div>
              @if (d.groups.length) {
                <div class="table-wrap">
                  <table>
                    <thead><tr><th>Group</th><th>Type</th><th>Membership</th>@if (auth.admin()) { <th></th> }</tr></thead>
                    <tbody>
                      @for (g of d.groups; track g.group) {
                        <tr>
                          <td><a [routerLink]="['/directory/groups', g.group]"><b>{{ g.group }}</b></a></td>
                          <td>{{ labels[g.category] }}</td>
                          <td>{{ g.manager && g.member ? 'Manager and member' : g.manager ? 'Manager' : 'Member' }}</td>
                          @if (auth.admin()) {
                            <td class="r">@if (g.member) { <button type="button" class="link" [disabled]="busy()" (click)="leave(g.group)">Remove</button> }</td>
                          }
                        </tr>
                      }
                    </tbody>
                  </table>
                </div>
              } @else { <p class="muted">Not in any assignment group.</p> }
            </section>

            @if (d.reports.length) {
              <section class="card">
                <h2 class="label">Direct reports <span class="num">{{ d.reports.length }}</span></h2>
                <ul style="margin: 0; padding-left: 18px">
                  @for (r of d.reports; track r.id) { <li><a [routerLink]="['/directory/users', r.id]">{{ r.name }}</a> <span class="muted small">· {{ r.title }}</span></li> }
                </ul>
              </section>
            }
          </div>

          <aside>
            <section class="card">
              <h2 class="label">Details</h2>
              <dl class="facts">
                <dt>Employee ID</dt><dd class="num"><b>{{ d.view.person.id }}</b></dd>
                <dt>Username</dt><dd><code>{{ d.view.person.username }}</code></dd>
                <dt>Email</dt><dd>{{ d.view.person.email }}</dd>
                <dt>Department</dt><dd>{{ d.departmentName }}</dd>
                <dt>Location</dt><dd>{{ d.view.person.location }}</dd>
                <dt>Manager</dt><dd>@if (d.manager; as m) { <a [routerLink]="['/directory/users', m.id]">{{ m.name }}</a> } @else { – }</dd>
                <dt>Open tickets</dt><dd>{{ d.view.openAssigned }} assigned · {{ d.openRequested }} requested</dd>
              </dl>
            </section>
            @if (d.view.account; as a) {
              <section class="card">
                <h2 class="label">Network account</h2>
                <p style="margin: 0 0 8px"><span class="tag" [class.ok]="!a.locked" [class.warn]="a.locked">{{ a.locked ? 'Locked' : 'Active' }}</span>
                  @if (a.locked && a.lockedAt) { <span class="muted small"> since {{ a.lockedAt | date: 'MMM d, HH:mm' }}</span> }</p>
                @if (a.passwordLastSet) { <p class="muted small" style="margin: 0 0 8px">Password set {{ a.passwordLastSet | date: 'MMM d, HH:mm' }}</p> }
                @if (a.locked) {
                  <button type="button" class="btn" [disabled]="busy()" (click)="unlock()">Unlock</button>
                } @else {
                  <button type="button" class="btn" [disabled]="busy()" (click)="lock()" title="As if they typed the wrong password 5 times">Simulate lockout</button>
                }
              </section>
            }
          </aside>
        </div>
        <app-picker-dialog [open]="picking()" [title]="'Add ' + d.view.person.name + ' to groups'" placeholder="Search groups"
          confirmLabel="Add to groups" [limit]="1000" [search]="findGroups" [busy]="busy()" [error]="pickError()"
          (picked)="joinAll($event)" (cancel)="picking.set(false); pickError.set(null)" />
        <app-person-form [open]="editing()" [person]="d.view.person" [directRole]="d.view.directRole" [departments]="org()?.departments ?? []" [groups]="org()?.groups ?? []" (saved)="edited()" (cancel)="editing.set(false)" />
        <app-confirm-dialog [open]="deleting()" [title]="'Delete ' + d.view.person.name + '?'" confirmLabel="Delete user"
          message="This removes them from the directory for good. To keep their account for later, deactivate it instead."
          [points]="deletePoints(d)" [busy]="busy()" [error]="deleteError()" (confirm)="remove()" (cancel)="deleting.set(false); deleteError.set(null)" />
      } @else if (!error()) { <p class="muted">Loading…</p> }
    </div>
  `,
})
export class PersonPage {
  private readonly api = inject(Api);
  readonly id = input.required<string>();
  readonly d = signal<PersonDetail | null>(null);
  readonly error = signal<string | null>(null);
  readonly busy = signal(false);
  readonly labels = CATEGORY_LABELS;
  readonly auth = inject(AuthStore);
  private readonly router = inject(Router);
  /** The rest of the directory, for the edit form and the groups they can join. Loaded for admins only. */
  readonly org = signal<OrgView | null>(null);
  readonly editing = signal(false);
  readonly deleting = signal(false);
  readonly deleteError = signal<string | null>(null);

  readonly isMe = () => this.auth.person()?.id === this.id();
  readonly picking = signal(false);
  readonly pickError = signal<string | null>(null);
  /** Groups are few enough to filter here; ones they're already in show, ticked and greyed out. */
  readonly findGroups = async (q: string): Promise<PickItem[]> => {
    const mine = new Set(this.d()?.view.person.groups ?? []), words = q.toLowerCase().split(/\s+/).filter(Boolean);
    return (this.org()?.groups ?? [])
      .filter((g) => words.every((w) => `${g.name} ${g.description} ${CATEGORY_LABELS[g.category]}`.toLowerCase().includes(w)))
      .map((g) => ({ id: g.name, name: g.name, sub: `${CATEGORY_LABELS[g.category]} · ${g.description}`,
        disabled: mine.has(g.name), note: mine.has(g.name) ? 'Already a member' : g.roles.includes('agent') ? 'Grants Agent' : undefined }));
  };

  constructor() {
    effect(() => {
      const id = this.id();
      untracked(() => void this.load(id));
    });
  }

  private async load(id: string) {
    try {
      this.d.set(await this.api.orgPerson(id));
      if (this.auth.admin()) this.org.set(await this.api.org());
    } catch (err) {
      this.error.set(errorMessage(err));
    }
  }

  deletePoints(d: PersonDetail): string[] {
    const out: string[] = [];
    if (d.reports.length) out.push(`Their ${d.reports.length} direct report${d.reports.length === 1 ? '' : 's'} will report to ${d.manager?.name ?? 'no one'} instead.`);
    if (d.view.person.groups.length) out.push(`They leave ${d.view.person.groups.length} group${d.view.person.groups.length === 1 ? '' : 's'}: ${d.view.person.groups.join(', ')}.`);
    out.push('Their phone PIN and profile photo are deleted.');
    out.push('Tickets they raised or worked keep their name in the history.');
    return out;
  }

  async edited() {
    this.editing.set(false);
    await this.load(this.id());
  }

  async setActive(active: boolean) { await this.act(() => this.api.setPersonActive(this.id(), active)); }
  async joinAll(groups: PickItem[]) {
    this.busy.set(true);
    this.pickError.set(null);
    try {
      for (const g of groups) await this.api.addMember(g.id, this.id());
      this.picking.set(false);
    } catch (err) {
      this.pickError.set(errorMessage(err));
    } finally {
      this.busy.set(false);
    }
    await this.load(this.id());
  }
  async leave(group: string) { await this.act(() => this.api.removeMember(group, this.id())); }

  async remove() {
    this.busy.set(true);
    this.deleteError.set(null);
    try {
      await this.api.deletePerson(this.id());
      this.deleting.set(false);
      void this.router.navigate(['/directory'], { queryParams: { tab: 'users' } });
    } catch (err) {
      this.deleteError.set(errorMessage(err));
    } finally {
      this.busy.set(false);
    }
  }

  initials(n: string) { return n.split(' ').map((w) => w[0]).slice(0, 2).join(''); }
  photo(d: PersonDetail) { return avatarUrl(d.view.person.id, d.view.avatar!); }

  async lock() { await this.act(() => this.api.lockAccount(this.id())); }
  async unlock() { await this.act(() => this.api.unlockAccount(this.id())); }

  private async act(fn: () => Promise<unknown>) {
    this.busy.set(true);
    this.error.set(null);
    try {
      await fn();
      await this.load(this.id());
    } catch (err) {
      this.error.set(errorMessage(err));
    } finally {
      this.busy.set(false);
    }
  }
}
