import { Component, effect, inject, input, output, signal, untracked } from '@angular/core';
import { Api, PersonMatch, avatarUrl } from './api';

let nextId = 0;

/**
 * Choosing one person by typing, for fields like "Manager" where a list of the whole company would be too long.
 * Follows the ARIA combobox pattern: arrow keys move through the matches, Enter picks, Escape closes the list.
 */
@Component({
  selector: 'app-person-combobox',
  styles: [`
    :host { display: block; position: relative; }
    .box { display: flex; align-items: center; gap: 8px; }
    .box input { flex: 1; width: 100%; font-weight: 400; }
    .clear { border: 0; background: none; color: var(--muted); cursor: pointer; font-size: 13px; padding: 4px 6px; white-space: nowrap; }
    .clear:hover { color: var(--ink); text-decoration: underline; }
    ul { position: absolute; z-index: 10; left: 0; right: 0; top: calc(100% + 4px); margin: 0; padding: 4px 0; list-style: none;
      max-height: 260px; overflow-y: auto; background: var(--surface); border: 1px solid var(--line); border-radius: 8px;
      box-shadow: 0 10px 30px rgb(0 0 0 / 18%); }
    li { display: flex; gap: 10px; align-items: center; padding: 7px 12px; cursor: pointer; font-weight: 400; }
    li.active { background: var(--surface-2); }
    li.empty { cursor: default; color: var(--muted); font-size: 13px; }
    .pic, .ini { width: 26px; height: 26px; border-radius: 50%; flex: none; object-fit: cover; }
    .ini { display: inline-flex; align-items: center; justify-content: center; background: var(--surface-2); font-size: 11px; font-weight: 650; color: var(--muted); }
    li.active .ini { background: var(--surface); }
    .txt { display: grid; min-width: 0; font-size: 14px; }
    .txt span { font-size: 12px; color: var(--muted); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  `],
  template: `
    <div class="box">
      <input type="text" role="combobox" autocomplete="off" [id]="inputId()" [attr.aria-label]="label() || null"
        [attr.aria-expanded]="expanded()" [attr.aria-controls]="listId" aria-autocomplete="list"
        [attr.aria-activedescendant]="expanded() && results().length ? listId + '-' + active() : null"
        [placeholder]="placeholder()" [value]="text()" (input)="type($any($event.target).value)"
        (focus)="openList(); $any($event.target).select()" (blur)="blur()" (keydown)="key($event)" />
      @if (value()) { <button type="button" class="clear" (mousedown)="$event.preventDefault()" (click)="pick(null)">Clear</button> }
    </div>
    @if (expanded()) {
      <ul role="listbox" [id]="listId">
        @for (p of results(); track p.id; let i = $index) {
          <li role="option" [id]="listId + '-' + i" [class.active]="i === active()" [attr.aria-selected]="p.id === value()"
            (mousedown)="$event.preventDefault()" (click)="pick(p)" (mousemove)="active.set(i)">
            @if (p.avatar) { <img class="pic" [src]="photo(p)" alt="" /> } @else { <span class="ini" aria-hidden="true">{{ initials(p.name) }}</span> }
            <span class="txt">{{ p.name }}<span>{{ p.id }} · {{ p.title }}</span></span>
          </li>
        } @empty {
          <li class="empty">{{ loading() ? 'Searching…' : 'No one matches.' }}</li>
        }
      </ul>
    }
  `,
})
export class PersonCombobox {
  private readonly api = inject(Api);
  /** The chosen person's employee ID, or null for no one. */
  readonly value = input<string | null>(null);
  /** Someone who can't be chosen, such as the person being edited (nobody manages themselves). */
  readonly exclude = input<string | null>(null);
  readonly placeholder = input('Search by name or employee ID');
  readonly label = input('');
  readonly inputId = input(`pcb-${nextId++}`);
  readonly changed = output<string | null>();
  readonly listId = `pcb-list-${nextId++}`;
  readonly text = signal('');
  readonly results = signal<PersonMatch[]>([]);
  readonly expanded = signal(false);
  readonly active = signal(0);
  readonly loading = signal(false);
  /** The chosen person's name, shown when the box isn't being typed in. */
  private chosenName = '';
  private timer?: ReturnType<typeof setTimeout>;
  private seq = 0;

  constructor() {
    // Show the current person's name; the form only knows their ID, so look it up.
    effect(() => {
      const id = this.value();
      untracked(async () => {
        if (!id) { this.chosenName = ''; this.text.set(''); return; }
        if (this.chosenName && this.results().some((p) => p.id === id && p.name === this.chosenName)) return;
        const match = (await this.api.searchPeople(id, undefined, 5)).find((p) => p.id === id);
        this.chosenName = match?.name ?? id;
        if (!this.expanded()) this.text.set(this.chosenName);
      });
    });
  }

  openList() {
    this.expanded.set(true);
    // Start from everyone when the box shows the chosen name rather than a search.
    this.search(this.text() === this.chosenName ? '' : this.text(), 0);
  }

  type(q: string) {
    this.text.set(q);
    this.expanded.set(true);
    this.search(q, 180);
  }

  private search(q: string, delay: number) {
    clearTimeout(this.timer);
    const mine = ++this.seq;
    this.loading.set(true);
    this.timer = setTimeout(async () => {
      try {
        const r = (await this.api.searchPeople(q.trim(), undefined, 20)).filter((p) => p.id !== this.exclude());
        if (mine !== this.seq) return;
        this.results.set(r);
        const at = r.findIndex((p) => p.id === this.value());
        this.active.set(at >= 0 && !q.trim() ? at : 0);
        this.reveal();
      } finally {
        if (mine === this.seq) this.loading.set(false);
      }
    }, delay);
  }

  key(e: KeyboardEvent) {
    const n = this.results().length;
    if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
      e.preventDefault();
      if (!this.expanded()) { this.openList(); return; }
      if (n) {
        this.active.set((this.active() + (e.key === 'ArrowDown' ? 1 : n - 1)) % n);
        this.reveal();
      }
    } else if (e.key === 'Enter') {
      if (this.expanded()) {
        e.preventDefault();
        const p = this.results()[this.active()];
        if (p) this.pick(p);
      }
    } else if (e.key === 'Escape' && this.expanded()) {
      // Close just the list, not the dialog around it.
      e.preventDefault();
      e.stopPropagation();
      this.close();
    }
  }

  pick(p: PersonMatch | null) {
    this.chosenName = p?.name ?? '';
    this.text.set(this.chosenName);
    this.expanded.set(false);
    if ((p?.id ?? null) !== this.value()) this.changed.emit(p?.id ?? null);
  }

  blur() { this.close(); }

  /** Keeps the highlighted option in view once it has rendered. */
  private reveal() {
    requestAnimationFrame(() => document.getElementById(`${this.listId}-${this.active()}`)?.scrollIntoView({ block: 'nearest' }));
  }

  /** Leaving the box without picking puts the chosen name back. */
  private close() {
    clearTimeout(this.timer);
    this.seq++;
    this.expanded.set(false);
    this.text.set(this.chosenName);
  }

  photo(p: PersonMatch) { return avatarUrl(p.id, p.avatar!); }
  initials(n: string) { return n.split(' ').map((w) => w[0]).slice(0, 2).join(''); }
}
