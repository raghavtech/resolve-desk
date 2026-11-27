import { Component, effect, inject, input, signal, untracked } from '@angular/core';
import { Router, RouterLink } from '@angular/router';
import { Api, AuthStore, CATEGORY_LABELS, GroupDetail, OrgPersonView, OrgView, ROLE_NAMES, avatarUrl, errorMessage } from './api';
import { ConfirmDialog } from './confirm-dialog';
import { GroupForm } from './org-forms';
import { PickItem, PickerDialog } from './picker-dialog';

/** An assignment group's record: what it handles, its manager, the roles it grants, its members and open work. */
@Component({
  selector: 'app-group-page',
  imports: [RouterLink, GroupForm, ConfirmDialog, PickerDialog],
  styles: [`
    .layout { display: grid; grid-template-columns: minmax(0, 1fr) 300px; gap: 20px; align-items: start; }
    .layout > div > .card:first-child, aside .card { margin-top: 0; }
    .label { font-size: 13px; font-weight: 600; color: var(--muted); text-transform: uppercase; letter-spacing: 0.05em; margin: 0 0 8px; }
    .facts { display: grid; grid-template-columns: 100px minmax(0, 1fr); gap: 8px 10px; margin: 0; font-size: 14px; }
    .facts dt { color: var(--muted); font-size: 13px; }
    .facts dd { margin: 0; }
    .who { display: inline-flex; align-items: center; gap: 10px; text-decoration: none; }
    a.who b { text-decoration: underline; }
    .pic { width: 30px; height: 30px; border-radius: 50%; object-fit: cover; }
    .actions { display: flex; gap: 8px; }
    .members-head { display: flex; align-items: center; justify-content: space-between; margin-bottom: 8px; }
    .members-head .label { margin: 0; }
    @media (max-width: 980px) { .layout { grid-template-columns: minmax(0, 1fr); } }
  `],
  template: `
    <div class="page wide">
      <p class="crumbs"><a routerLink="/directory">Directory</a> / <a routerLink="/directory">Groups</a> / {{ name() }}</p>
      @if (error() && !d()) { <div class="notice bad" role="alert">{{ error() }}</div> }
      @if (d(); as d) {
        <div class="page-head"><div>
          <div class="row small"><span class="tag plain">Assignment group</span><span class="tag">{{ labels[d.group.category] }}</span></div>
          <h1 style="margin-top: 6px">{{ d.group.name }}</h1>
          <p class="muted lead">{{ d.group.description }}</p>
        </div>
          @if (auth.admin()) {
            <div class="actions">
              <button type="button" class="btn" [disabled]="busy()" (click)="editing.set(true)">Edit</button>
              <button type="button" class="btn danger" [disabled]="busy()" (click)="deleting.set(true)">Delete</button>
            </div>
          }
        </div>
        @if (error(); as e) { <div class="notice bad" role="alert">{{ e }}</div> }
        <div class="layout">
          <div>
            <section class="card">
              <div class="members-head">
                <h2 class="label">Members <span class="num">{{ d.members.length }}</span></h2>
                @if (auth.admin()) { <button type="button" class="btn" [disabled]="busy()" (click)="picking.set(true)">Add members</button> }
              </div>
              <div class="table-wrap">
                <table>
                  <thead><tr><th>Name</th><th>Employee ID</th><th>Title</th><th>Membership</th><th class="r">Open tickets</th>@if (auth.admin()) { <th></th> }</tr></thead>
                  <tbody>
                    @for (m of members(); track m.person.id) {
                      <tr>
                        <td>
                          @if (m.person.role === 'AI') {
                            <span class="who"><span class="avatar ai" aria-hidden="true">AI</span><b>AI Specialist</b></span>
                          } @else {
                            <a class="who" [routerLink]="['/directory/users', m.person.id]">
                              @if (m.avatar) { <img class="pic" [src]="photo(m)" alt="" /> } @else { <span class="avatar" aria-hidden="true">{{ initials(m.person.name) }}</span> }
                              <b>{{ m.person.name }}</b></a>
                          }
                        </td>
                        <td class="num">{{ m.person.role === 'AI' ? '–' : m.person.id }}</td>
                        <td>{{ m.person.title }}</td>
                        <td>
                          @if (m.person.role === 'AI') { <span class="tag ok">First assignee</span> }
                          @else if (m.person.id === d.group.manager) { <span class="tag">Manager</span> <span class="muted small">and member</span> }
                          @else { Member }
                        </td>
                        <td class="r num">{{ m.openAssigned }}</td>
                        @if (auth.admin()) {
                          <td class="r">@if (m.person.role !== 'AI') { <button type="button" class="link" [disabled]="busy()" (click)="removing.set(m)">Remove</button> }</td>
                        }
                      </tr>
                    }
                  </tbody>
                </table>
              </div>
              <p class="muted small" style="margin: 10px 0 0">{{ d.group.includesAi ? 'New tickets for this group go to the AI specialist first, then to a member when it can’t resolve them.' : 'Tickets for this group go straight to its members.' }}</p>
            </section>

            <section class="card">
              <h2 class="label">Roles granted to members</h2>
              @for (r of d.roles; track r.id) {
                <p style="margin: 0 0 6px"><span class="tag">{{ r.name }}</span> <span class="small">{{ r.description }}</span></p>
              } @empty { <p class="muted">None.</p> }
              <p class="muted small" style="margin: 8px 0 0">Everyone in the group has these roles because they're a member. Roles given to a person directly show on their own record.</p>
            </section>
          </div>
          <aside>
            <section class="card">
              <h2 class="label">Details</h2>
              <dl class="facts">
                <dt>Name</dt><dd>{{ d.group.name }}</dd>
                <dt>Type</dt><dd>{{ labels[d.group.category] }}</dd>
                <dt>Manager</dt><dd>@if (d.manager; as m) { <a [routerLink]="['/directory/users', m.id]">{{ m.name }}</a><div class="muted small">{{ m.title }}</div> } @else { – }</dd>
                <dt>Members</dt><dd>{{ humanCount() }} {{ humanCount() === 1 ? 'person' : 'people' }}{{ d.group.includesAi ? ' + AI specialist' : '' }}</dd>
                <dt>Roles</dt><dd>@for (r of d.group.roles; track r) { <span class="tag plain">{{ roleNames[r] ?? r }}</span> }</dd>
                <dt>Open tickets</dt><dd>{{ d.group.open }} <span class="muted small">({{ d.openByState['NEW'] ?? 0 }} new, {{ d.openByState['IN_PROGRESS'] ?? 0 }} in progress)</span></dd>
              </dl>
            </section>
          </aside>
        </div>
        <app-picker-dialog [open]="picking()" [title]="'Add members to ' + d.group.name" placeholder="Search by name, employee ID, title or email"
          [confirmLabel]="'Add to ' + d.group.name" [search]="findPeople" [busy]="busy()" [error]="dialogError()"
          (picked)="addAll($event)" (cancel)="picking.set(false); dialogError.set(null)" />
        <app-group-form [open]="editing()" [group]="d.group" (saved)="edited()" (cancel)="editing.set(false)" />
        <app-confirm-dialog [open]="deleting()" [title]="'Delete ' + d.group.name + '?'" confirmLabel="Delete group"
          message="This removes the group for good." [points]="deletePoints(d)" [busy]="busy()" [error]="dialogError()"
          (confirm)="remove()" (cancel)="deleting.set(false); dialogError.set(null)" />
        <app-confirm-dialog [open]="!!removing()" [title]="'Remove ' + (removing()?.person?.name ?? '') + ' from ' + d.group.name + '?'" confirmLabel="Remove"
          [points]="removePoints()" [busy]="busy()" [error]="dialogError()" (confirm)="removeMember()" (cancel)="removing.set(null); dialogError.set(null)" />
      } @else if (!error()) { <p class="muted">Loading…</p> }
    </div>
  `,
})
export class GroupPage {
  private readonly api = inject(Api);
  readonly name = input.required<string>();
  readonly d = signal<GroupDetail | null>(null);
  readonly error = signal<string | null>(null);
  readonly labels = CATEGORY_LABELS;
  readonly roleNames = ROLE_NAMES;
  readonly auth = inject(AuthStore);
  private readonly router = inject(Router);
  readonly org = signal<OrgView | null>(null);
  readonly busy = signal(false);
  readonly editing = signal(false);
  readonly deleting = signal(false);
  readonly removing = signal<OrgPersonView | null>(null);
  readonly dialogError = signal<string | null>(null);

  readonly picking = signal(false);
  /** The picker searches the whole directory on the server; people already in the group show, ticked and greyed out. */
  readonly findPeople = async (q: string): Promise<PickItem[]> => {
    const depts = new Map((this.org()?.departments ?? []).map((x) => [x.id, x.name]));
    return (await this.api.searchPeople(q, this.name())).map((p) => ({
      id: p.id, name: p.name, sub: `${p.id} · ${p.title} · ${depts.get(p.department) ?? p.department}`,
      photo: p.avatar ? avatarUrl(p.id, p.avatar) : null, disabled: p.member, note: p.member ? 'Already a member' : undefined,
    }));
  };

  constructor() {
    effect(() => {
      const n = this.name();
      untracked(() => void this.load(n));
    });
  }

  private async load(n: string) {
    try {
      this.d.set(await this.api.orgGroup(n));
      if (this.auth.admin()) this.org.set(await this.api.org());
    } catch (err) {
      this.error.set(errorMessage(err));
    }
  }

  deletePoints(d: GroupDetail): string[] {
    const people = this.humanCount();
    return [
      people ? `Its ${people} member${people === 1 ? '' : 's'} leave the group${d.group.roles.includes('agent') ? ' and lose the Agent role it gave them, unless they have it another way' : ''}.` : 'It has no members.',
      'Closed tickets that were assigned to it keep the group’s name in their history.',
      'Groups that routing sends tickets to, or that have open tickets, can’t be deleted.',
    ];
  }

  removePoints(): string[] {
    const m = this.removing(), d = this.d();
    if (!m || !d) return [];
    const out: string[] = [];
    if (d.group.roles.includes('agent') && m.directRole === 'EMPLOYEE' && !m.person.groups.some((g) => g !== d.group.name && this.grantsAgent(g))) {
      out.push('They lose the Agent role, since this is the only group giving it to them.');
    }
    if (m.openAssigned) out.push(`Their ${m.openAssigned} open ticket${m.openAssigned === 1 ? ' stays' : 's stay'} assigned to them.`);
    if (m.person.id === d.group.manager) out.push('They stay the group’s manager. Change that with Edit.');
    return out;
  }

  private grantsAgent(group: string) { return !!this.org()?.groups.find((g) => g.name === group)?.roles.includes('agent'); }

  async edited() {
    this.editing.set(false);
    await this.load(this.name());
  }

  async addAll(people: PickItem[]) {
    await this.dialog(async () => {
      for (const p of people) await this.api.addMember(this.d()!.group.name, p.id);
      this.picking.set(false);
    });
    await this.load(this.name());
  }

  async removeMember() {
    const m = this.removing();
    if (!m) return;
    await this.dialog(async () => {
      await this.api.removeMember(this.d()!.group.name, m.person.id);
      this.removing.set(null);
      await this.load(this.name());
    });
  }

  async remove() {
    await this.dialog(async () => {
      await this.api.deleteGroup(this.d()!.group.name);
      this.deleting.set(false);
      void this.router.navigate(['/directory']);
    });
  }

  private async dialog(fn: () => Promise<void>) {
    this.busy.set(true);
    this.dialogError.set(null);
    try {
      await fn();
    } catch (err) {
      this.dialogError.set(errorMessage(err));
    } finally {
      this.busy.set(false);
    }
  }

  /** The AI specialist first, then the manager, then everyone else by name. */
  members() {
    const d = this.d()!;
    const rank = (m: OrgPersonView) => (m.person.role === 'AI' ? 0 : m.person.id === d.group.manager ? 1 : 2);
    return [...d.members].sort((a, b) => rank(a) - rank(b) || a.person.name.localeCompare(b.person.name));
  }

  humanCount() { return this.d()!.members.filter((m) => m.person.role !== 'AI').length; }
  initials(n: string) { return n.split(' ').map((w) => w[0]).slice(0, 2).join(''); }
  photo(m: OrgPersonView) { return avatarUrl(m.person.id, m.avatar!); }
}
