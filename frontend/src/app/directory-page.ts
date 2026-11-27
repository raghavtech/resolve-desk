import { Component, computed, inject, signal } from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { ActivatedRoute, Router, RouterLink } from '@angular/router';
import { Api, AuthStore, CATEGORY_LABELS, OrgPersonView, OrgView, ROLE_NAMES, avatarUrl, errorMessage } from './api';
import { GroupForm, PersonForm } from './org-forms';

/**
 * The directory, as service desk tools lay it out: a list of assignment groups and a list of users, each opening a
 * record with the details.
 */
@Component({
  selector: 'app-directory-page',
  imports: [RouterLink, PersonForm, GroupForm],
  styles: [`
    .tools { display: flex; gap: 10px; align-items: center; flex-wrap: wrap; margin-bottom: 12px; }
    .tools input[type=search] { min-width: 260px; }
    .who { display: inline-flex; align-items: center; gap: 10px; text-decoration: none; }
    a.who b { text-decoration: underline; }
    .pic { width: 30px; height: 30px; border-radius: 50%; object-fit: cover; flex: none; }
    td.desc { white-space: normal; max-width: 320px; }
    .roles .tag { margin-right: 4px; }
    .tools .grow { flex: 1; }
    .tools label.check { display: inline-flex; gap: 6px; align-items: center; font-size: 13px; }
    tr.off td { color: var(--muted); }
    tr.off .pic { opacity: 0.5; }
  `],
  template: `
    <div class="page wide">
      <div class="page-head">
        <div>
          <h1>Directory</h1>
          <p class="muted lead">Assignment groups and the people in {{ org()?.company ?? 'the company' }}. Tickets are routed to a group,
            worked by the AI specialist first, and handed to the group's people when it can't resolve them.</p>
        </div>
        <button type="button" class="btn" [disabled]="busy()" (click)="resetAll()" title="Unlock every network account and clear the simulated inboxes">Reset demo accounts</button>
      </div>
      @if (error(); as e) { <div class="notice bad" role="alert">{{ e }}</div> }

      <div class="seg tabs" role="tablist" aria-label="Directory">
        <button type="button" role="tab" [class.on]="tab() === 'groups'" [attr.aria-selected]="tab() === 'groups'" (click)="show('groups')">Groups {{ org()?.groups?.length ?? '' }}</button>
        <button type="button" role="tab" [class.on]="tab() === 'users'" [attr.aria-selected]="tab() === 'users'" (click)="show('users')">Users {{ humans().length || '' }}</button>
      </div>

      @if (org(); as o) {
        <section class="card">
          <div class="tools">
            <input #q type="search" [placeholder]="tab() === 'groups' ? 'Search groups' : 'Search by name, ID, title or email'" [value]="query()" (input)="query.set(q.value)" aria-label="Search" />
            @if (tab() === 'users') {
              <select #dp (change)="dept.set(dp.value)" aria-label="Department">
                <option value="">All departments</option>
                @for (d of o.departments; track d.id) { <option [value]="d.id" [selected]="dept() === d.id">{{ d.name }}</option> }
              </select>
              <select #rl (change)="role.set(rl.value)" aria-label="Role">
                <option value="">All roles</option>
                <option value="agent">Agents</option>
                <option value="admin">Admins</option>
              </select>
            } @else {
              <select #ct (change)="category.set(ct.value)" aria-label="Type">
                <option value="">All types</option>
                @for (c of categories; track c) { <option [value]="c">{{ labels[c] }}</option> }
              </select>
            }
            @if (tab() === 'users') {
              <label class="check"><input type="checkbox" [checked]="showInactive()" (change)="showInactive.set(!showInactive())" />Show deactivated{{ inactiveCount() ? ' (' + inactiveCount() + ')' : '' }}</label>
            }
            <span class="grow"></span>
            @if (auth.admin()) {
              @if (tab() === 'groups') { <button type="button" class="btn primary" (click)="adding.set('group')">New group</button> }
              @else { <button type="button" class="btn primary" (click)="adding.set('user')">New user</button> }
            }
          </div>

          @if (tab() === 'groups') {
            <div class="table-wrap">
              <table>
                <thead><tr><th>Name</th><th>Type</th><th>Manager</th><th class="r">Members</th><th>Roles granted</th><th class="r">Open tickets</th><th>Description</th></tr></thead>
                <tbody>
                  @for (g of groups(); track g.name) {
                    <tr>
                      <td><a [routerLink]="['/directory/groups', g.name]"><b>{{ g.name }}</b></a></td>
                      <td>{{ labels[g.category] }}</td>
                      <td>@if (g.manager) { <a [routerLink]="['/directory/users', g.manager]">{{ name(g.manager) }}</a> } @else { – }</td>
                      <td class="r num">{{ humanCount(g.members) }}<span class="muted small">{{ g.includesAi ? ' + AI' : '' }}</span></td>
                      <td class="roles">@for (r of g.roles; track r) { <span class="tag plain">{{ roleNames[r] ?? r }}</span> }</td>
                      <td class="r num">{{ g.open }}</td>
                      <td class="desc muted small">{{ g.description }}</td>
                    </tr>
                  } @empty { <tr><td colspan="7" class="muted">No groups match.</td></tr> }
                </tbody>
              </table>
            </div>
          } @else {
            <div class="table-wrap">
              <table>
                <thead><tr><th>Name</th><th>Employee ID</th><th>Title</th><th>Department</th><th>Location</th><th>Roles</th><th class="r">Groups</th><th>Account</th></tr></thead>
                <tbody>
                  @for (row of people(); track row.person.id) {
                    <tr [class.off]="!row.active">
                      <td>
                        <a class="who" [routerLink]="['/directory/users', row.person.id]">
                          @if (row.avatar) { <img class="pic" [src]="photo(row)" alt="" /> } @else { <span class="avatar" aria-hidden="true">{{ initials(row.person.name) }}</span> }
                          <b>{{ row.person.name }}</b>
                        </a>
                        @if (!row.active) { <span class="tag plain small" style="margin-left: 6px">Deactivated</span> }
                      </td>
                      <td class="num">{{ row.person.id }}</td>
                      <td>{{ row.person.title }}</td>
                      <td>{{ deptName(row.person.department) }}</td>
                      <td>{{ row.person.location }}</td>
                      <td class="roles">@for (r of row.roles; track r) { <span class="tag" [class.plain]="r === 'employee'">{{ roleNames[r] ?? r }}</span> }</td>
                      <td class="r num">{{ row.person.groups.length }}</td>
                      <td>@if (row.account; as a) { <span class="tag" [class.ok]="!a.locked" [class.warn]="a.locked">{{ a.locked ? 'Locked' : 'Active' }}</span> } @else { <span class="muted small">–</span> }</td>
                    </tr>
                  } @empty { <tr><td colspan="8" class="muted">No people match.</td></tr> }
                </tbody>
              </table>
            </div>
          }
        </section>
        <app-person-form [open]="adding() === 'user'" [departments]="o.departments" [groups]="o.groups" [domain]="o.domain"
          (saved)="added($event.person.id, 'users')" (cancel)="adding.set(null)" />
        <app-group-form [open]="adding() === 'group'" (saved)="added($event.name, 'groups')" (cancel)="adding.set(null)" />
      } @else if (!error()) {
        <p class="muted">Loading…</p>
      }
    </div>
  `,
})
export class DirectoryPage {
  private readonly api = inject(Api);
  private readonly router = inject(Router);
  readonly labels = CATEGORY_LABELS;
  readonly roleNames = ROLE_NAMES;
  readonly categories = ['IT', 'HR', 'CSM'] as const;
  readonly org = signal<OrgView | null>(null);
  readonly error = signal<string | null>(null);
  readonly busy = signal(false);
  readonly tab = signal<'groups' | 'users'>('groups');
  readonly query = signal('');
  readonly dept = signal('');
  readonly role = signal('');
  readonly category = signal('');
  readonly showInactive = signal(false);
  readonly adding = signal<'user' | 'group' | null>(null);
  readonly auth = inject(AuthStore);
  private readonly byId = computed(() => new Map((this.org()?.people ?? []).map((r) => [r.person.id, r.person])));

  readonly humans = computed(() => (this.org()?.people ?? []).filter((r) => r.person.role !== 'AI' && r.active));
  readonly inactiveCount = computed(() => (this.org()?.people ?? []).filter((r) => !r.active).length);
  readonly people = computed(() => {
    const q = this.query().trim().toLowerCase();
    const list = this.showInactive() ? (this.org()?.people ?? []).filter((r) => r.person.role !== 'AI') : this.humans();
    return list.filter((r) => (!this.dept() || r.person.department === this.dept())
      && (!this.role() || r.roles.includes(this.role()))
      && (!q || [r.person.name, r.person.id, r.person.title, r.person.email].some((x) => x.toLowerCase().includes(q))))
      .sort((a, b) => a.person.name.localeCompare(b.person.name));
  });
  readonly groups = computed(() => {
    const q = this.query().trim().toLowerCase();
    return (this.org()?.groups ?? []).filter((g) => (!this.category() || g.category === this.category())
      && (!q || g.name.toLowerCase().includes(q) || g.description.toLowerCase().includes(q)));
  });

  constructor() {
    // The tab follows the URL, so links to ?tab=users work even when this page is already open.
    inject(ActivatedRoute).queryParamMap.pipe(takeUntilDestroyed()).subscribe((q) => this.tab.set(q.get('tab') === 'users' ? 'users' : 'groups'));
    void this.load();
  }

  show(t: 'groups' | 'users') {
    this.tab.set(t);
    this.query.set('');
    void this.router.navigate([], { queryParams: { tab: t }, replaceUrl: true });
  }

  async load() {
    try {
      this.org.set(await this.api.org());
    } catch (err) {
      this.error.set(errorMessage(err));
    }
  }

  /** After adding someone or a group, open its record. */
  added(id: string, kind: 'users' | 'groups') {
    this.adding.set(null);
    void this.router.navigate(['/directory', kind, id]);
  }

  name(id: string) { return this.byId().get(id)?.name ?? id; }
  humanCount(ids: string[]) { return ids.filter((id) => this.byId().get(id)?.role !== 'AI').length; }
  deptName(id: string) { return this.org()?.departments.find((d) => d.id === id)?.name ?? id; }
  initials(n: string) { return n.split(' ').map((w) => w[0]).slice(0, 2).join(''); }
  photo(r: OrgPersonView) { return avatarUrl(r.person.id, r.avatar!); }

  async resetAll() {
    if (!confirm('Unlock every network account and clear the simulated inboxes and reset links?')) return;
    this.busy.set(true);
    try {
      await this.api.resetDirectory();
      await this.load();
    } catch (err) {
      this.error.set(errorMessage(err));
    } finally {
      this.busy.set(false);
    }
  }
}
