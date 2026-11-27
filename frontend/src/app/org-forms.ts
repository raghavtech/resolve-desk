import { Component, ElementRef, effect, inject, input, output, signal, untracked, viewChild } from '@angular/core';
import { Api, CATEGORY_LABELS, Category, GroupInput, OrgGroupView, OrgPersonView, Person, PersonInput, Role, errorMessage } from './api';
import { PersonCombobox } from './person-combobox';

const DIALOG_STYLES = `
  dialog { overflow: visible; border: 1px solid var(--line); border-radius: 12px; padding: 0; width: min(560px, calc(100vw - 32px));
    background: var(--surface); color: var(--ink); box-shadow: 0 20px 60px rgb(0 0 0 / 25%); }
  dialog::backdrop { background: rgb(15 20 25 / 45%); }
  form { display: grid; gap: 12px; padding: 20px 22px 4px; }
  h2 { font-size: 18px; margin: 0; }
  label.f, div.f { display: grid; gap: 4px; font-size: 13px; font-weight: 550; }
  label.f input, label.f select, label.f textarea, div.f input { font-weight: 400; font-size: 14px; }
  .two { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
  .help { grid-column: 1; margin: 0; font-size: 12px; color: var(--muted); font-weight: 400; }
  .check .help { display: block; }
  .checks { display: grid; grid-template-columns: 1fr 1fr; gap: 4px 12px; font-size: 13px; max-height: 150px; overflow-y: auto; }
  .checks label, .check { display: flex; gap: 8px; align-items: center; font-weight: 400; }
  .foot { display: flex; justify-content: flex-end; gap: 8px; padding: 14px 22px 18px; }
`;

function openWith(dlg: () => ElementRef<HTMLDialogElement>, open: () => boolean) {
  effect(() => {
    const d = dlg().nativeElement;
    if (open() && !d.open) d.showModal();
    if (!open() && d.open) d.close();
  });
}

/** Adding or editing a user. The groups are chosen when adding; afterwards they're managed on the user's record. */
@Component({
  selector: 'app-person-form',
  imports: [PersonCombobox],
  styles: [DIALOG_STYLES],
  template: `
    <dialog #dlg (cancel)="$event.preventDefault(); cancel.emit()" aria-labelledby="pf-title">
      <form (submit)="save($event)">
        <h2 id="pf-title">{{ person() ? 'Edit ' + person()!.name : 'New user' }}</h2>
        <label class="f">Name <input type="text" maxlength="80" required [value]="f().name" (input)="set('name', $any($event.target).value)" />
          @if (!person()) { <span class="help">The username and email come from the name, like first.last{{ '@' }}{{ domain() }}.</span> }</label>
        <div class="two">
          <label class="f">Job title <input type="text" maxlength="80" required [value]="f().title" (input)="set('title', $any($event.target).value)" /></label>
          <label class="f">Location <input type="text" maxlength="60" required [value]="f().location" (input)="set('location', $any($event.target).value)" /></label>
        </div>
        <div class="two">
          <label class="f">Department
            <select (change)="set('department', $any($event.target).value)">
              @for (d of departments(); track d.id) { <option [value]="d.id" [selected]="f().department === d.id">{{ d.name }}</option> }
            </select></label>
          <div class="f"><label for="pf-manager">Manager</label>
            <app-person-combobox inputId="pf-manager" [value]="f().manager" [exclude]="person()?.id ?? null" placeholder="No manager · type to search"
              (changed)="set('manager', $event)" /></div>
        </div>
        <label class="f">Role assigned directly
          <select (change)="set('role', $any($event.target).value)">
            <option value="EMPLOYEE" [selected]="f().role === 'EMPLOYEE'">Employee</option>
            <option value="AGENT" [selected]="f().role === 'AGENT'">Agent</option>
            <option value="ADMIN" [selected]="f().role === 'ADMIN'">Admin</option>
          </select>
          <span class="help">Support staff usually get Agent from their groups instead. Admin includes Agent.</span></label>
        @if (!person()) {
          <div class="f" style="font-size: 13px; font-weight: 550">Groups
            <div class="checks">
              @for (g of groups(); track g.name) {
                <label><input type="checkbox" [checked]="f().groups?.includes(g.name)" (change)="toggleGroup(g.name)" />{{ g.name }}</label>
              }
            </div>
          </div>
        }
        @if (error(); as e) { <div class="notice bad" role="alert" style="margin: 0">{{ e }}</div> }
      </form>
      <div class="foot">
        <button type="button" class="btn" [disabled]="busy()" (click)="cancel.emit()">Cancel</button>
        <button type="button" class="btn primary" [disabled]="busy()" (click)="save($event)">{{ busy() ? 'Saving…' : person() ? 'Save' : 'Add user' }}</button>
      </div>
    </dialog>
  `,
})
export class PersonForm {
  private readonly api = inject(Api);
  readonly open = input(false);
  /** The person to edit, with their directly assigned role; null to add someone. */
  readonly person = input<Person | null>(null);
  readonly directRole = input<Role | null>(null);
  readonly departments = input<{ id: string; name: string }[]>([]);
  readonly groups = input<OrgGroupView[]>([]);
  readonly domain = input('acme.example');
  readonly saved = output<OrgPersonView>();
  readonly cancel = output<void>();
  readonly f = signal<PersonInput>(blank());
  readonly busy = signal(false);
  readonly error = signal<string | null>(null);
  private readonly dlg = viewChild.required<ElementRef<HTMLDialogElement>>('dlg');

  constructor() {
    openWith(() => this.dlg(), () => this.open());
    effect(() => {
      if (!this.open()) return;
      const p = this.person();
      untracked(() => {
        this.error.set(null);
        this.f.set(p ? { name: p.name, title: p.title, department: p.department, location: p.location,
          role: this.directRole() ?? 'EMPLOYEE', manager: p.manager, groups: null }
          : { ...blank(), department: this.departments()[0]?.id ?? '' });
      });
    });
  }

  set(k: keyof PersonInput, v: unknown) { this.f.update((x) => ({ ...x, [k]: v })); }
  toggleGroup(g: string) {
    this.f.update((x) => ({ ...x, groups: x.groups?.includes(g) ? x.groups.filter((y) => y !== g) : [...(x.groups ?? []), g] }));
  }

  async save(e: Event) {
    e.preventDefault();
    this.busy.set(true);
    this.error.set(null);
    try {
      const p = this.person();
      this.saved.emit(p ? await this.api.updatePerson(p.id, this.f()) : await this.api.createPerson(this.f()));
    } catch (err) {
      this.error.set(errorMessage(err));
    } finally {
      this.busy.set(false);
    }
  }
}

function blank(): PersonInput {
  return { name: '', title: '', department: '', location: '', role: 'EMPLOYEE', manager: null, groups: [] };
}

/** Adding or editing a group. The name is fixed once created, since tickets refer to groups by name. */
@Component({
  selector: 'app-group-form',
  imports: [PersonCombobox],
  styles: [DIALOG_STYLES],
  template: `
    <dialog #dlg (cancel)="$event.preventDefault(); cancel.emit()" aria-labelledby="gf-title">
      <form (submit)="save($event)">
        <h2 id="gf-title">{{ group() ? 'Edit ' + group()!.name : 'New group' }}</h2>
        @if (!group()) {
          <label class="f">Name <input type="text" maxlength="60" required [value]="f().name" (input)="set('name', $any($event.target).value)" />
            <span class="help">Can't be changed later: tickets refer to groups by name.</span></label>
        }
        <div class="two">
          <label class="f">Type
            <select (change)="set('category', $any($event.target).value)">
              @for (c of categories; track c) { <option [value]="c" [selected]="f().category === c">{{ labels[c] }}</option> }
            </select></label>
          <div class="f"><label for="gf-manager">Manager</label>
            <app-person-combobox inputId="gf-manager" [value]="f().manager" placeholder="No manager · type to search"
              (changed)="set('manager', $event)" /></div>
        </div>
        <label class="f">Description <textarea rows="2" maxlength="300" class="plain" [value]="f().description" (input)="set('description', $any($event.target).value)"></textarea></label>
        <label class="check"><input type="checkbox" [checked]="f().roles.includes('agent')" (change)="set('roles', f().roles.includes('agent') ? [] : ['agent'])" />
          <span><b>Grants the Agent role</b> <span class="help">Members can work this group's tickets and see work notes.</span></span></label>
        <label class="check"><input type="checkbox" [checked]="f().includeAi" (change)="set('includeAi', !f().includeAi)" />
          <span><b>AI specialist works it first</b> <span class="help">New tickets go to the AI before the group's people.</span></span></label>
        @if (!group()) { <p class="help" style="margin: 0">Routing sends tickets by category and sub-category to the built-in groups; a new group gets tickets assigned to it by people.</p> }
        @if (error(); as e) { <div class="notice bad" role="alert" style="margin: 0">{{ e }}</div> }
      </form>
      <div class="foot">
        <button type="button" class="btn" [disabled]="busy()" (click)="cancel.emit()">Cancel</button>
        <button type="button" class="btn primary" [disabled]="busy()" (click)="save($event)">{{ busy() ? 'Saving…' : group() ? 'Save' : 'Add group' }}</button>
      </div>
    </dialog>
  `,
})
export class GroupForm {
  private readonly api = inject(Api);
  readonly open = input(false);
  readonly group = input<OrgGroupView | null>(null);
  readonly saved = output<OrgGroupView>();
  readonly cancel = output<void>();
  readonly labels = CATEGORY_LABELS;
  readonly categories: Category[] = ['IT', 'HR', 'CSM'];
  readonly f = signal<GroupInput>({ name: '', category: 'IT', description: '', manager: null, roles: ['agent'], includeAi: true });
  readonly busy = signal(false);
  readonly error = signal<string | null>(null);
  private readonly dlg = viewChild.required<ElementRef<HTMLDialogElement>>('dlg');

  constructor() {
    openWith(() => this.dlg(), () => this.open());
    effect(() => {
      if (!this.open()) return;
      const g = this.group();
      untracked(() => {
        this.error.set(null);
        this.f.set(g ? { name: g.name, category: g.category, description: g.description, manager: g.manager, roles: [...g.roles], includeAi: g.includesAi }
          : { name: '', category: 'IT', description: '', manager: null, roles: ['agent'], includeAi: true });
      });
    });
  }

  set(k: keyof GroupInput, v: unknown) { this.f.update((x) => ({ ...x, [k]: v })); }

  async save(e: Event) {
    e.preventDefault();
    this.busy.set(true);
    this.error.set(null);
    try {
      const g = this.group();
      this.saved.emit(g ? await this.api.updateGroup(g.name, this.f()) : await this.api.createGroup(this.f()));
    } catch (err) {
      this.error.set(errorMessage(err));
    } finally {
      this.busy.set(false);
    }
  }
}
