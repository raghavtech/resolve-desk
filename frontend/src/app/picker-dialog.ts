import { Component, ElementRef, effect, input, output, signal, untracked, viewChild } from '@angular/core';

/** One row in the picker. A disabled row is shown, with its note, but can't be chosen (say, already a member). */
export interface PickItem { id: string; name: string; sub: string; photo?: string | null; disabled?: boolean; note?: string }

/**
 * Pick several things from a list too long to scroll: type to search, tick results, and confirm them together.
 * The search runs on every pause in typing, so it can be a server call.
 */
@Component({
  selector: 'app-picker-dialog',
  styles: [`
    dialog { border: 1px solid var(--line); border-radius: 12px; padding: 0; width: min(560px, calc(100vw - 32px));
      background: var(--surface); color: var(--ink); box-shadow: 0 20px 60px rgb(0 0 0 / 25%); }
    dialog::backdrop { background: rgb(15 20 25 / 45%); }
    .body { padding: 20px 22px 8px; display: grid; gap: 10px; }
    h2 { font-size: 18px; margin: 0; }
    input[type=search] { width: 100%; }
    .chips { display: flex; flex-wrap: wrap; gap: 6px; }
    .chip { display: inline-flex; align-items: center; gap: 4px; padding: 3px 4px 3px 10px; border-radius: 999px;
      background: var(--accent-soft, var(--surface-2)); font-size: 13px; }
    .chip button { border: 0; background: none; cursor: pointer; color: inherit; font-size: 15px; line-height: 1; padding: 0 4px; }
    ul { list-style: none; margin: 0; padding: 0; height: 320px; overflow-y: auto; border: 1px solid var(--line); border-radius: 8px; }
    li label { display: flex; gap: 10px; align-items: center; padding: 8px 12px; cursor: pointer; border-bottom: 1px solid var(--line); }
    li:last-child label { border-bottom: 0; }
    li label:hover { background: var(--surface-2); }
    li.off label { cursor: default; opacity: 0.6; }
    .pic, .ini { width: 30px; height: 30px; border-radius: 50%; flex: none; object-fit: cover; }
    .ini { display: inline-flex; align-items: center; justify-content: center; background: var(--surface-2); font-size: 12px; font-weight: 650; color: var(--muted); }
    .txt { display: grid; min-width: 0; }
    .txt b { font-weight: 600; }
    .txt span { font-size: 12px; color: var(--muted); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
    .note { margin-left: auto; font-size: 12px; color: var(--muted); white-space: nowrap; }
    .empty { padding: 16px 12px; color: var(--muted); font-size: 14px; }
    .hint { font-size: 12px; color: var(--muted); margin: 0; }
    .foot { display: flex; justify-content: flex-end; align-items: center; gap: 8px; padding: 12px 22px 18px; }
    .foot .count { margin-right: auto; font-size: 13px; color: var(--muted); }
  `],
  template: `
    <dialog #dlg (cancel)="$event.preventDefault(); cancel.emit()" aria-labelledby="pk-title">
      <div class="body">
        <h2 id="pk-title">{{ title() }}</h2>
        <input #q type="search" [placeholder]="placeholder()" [value]="query()" (input)="type(q.value)" aria-label="Search" autofocus />
        @if (chosen().length) {
          <div class="chips" aria-label="Selected">
            @for (c of chosen(); track c.id) {
              <span class="chip">{{ c.name }}<button type="button" (click)="toggle(c)" [attr.aria-label]="'Remove ' + c.name">×</button></span>
            }
          </div>
        }
        <ul role="listbox" aria-multiselectable="true" [attr.aria-busy]="loading()">
          @for (it of results(); track it.id) {
            <li [class.off]="it.disabled">
              <label>
                <input type="checkbox" [checked]="it.disabled || isChosen(it.id)" [disabled]="it.disabled" (change)="toggle(it)" />
                @if (it.photo) { <img class="pic" [src]="it.photo" alt="" /> } @else { <span class="ini" aria-hidden="true">{{ initials(it.name) }}</span> }
                <span class="txt"><b>{{ it.name }}</b><span>{{ it.sub }}</span></span>
                @if (it.note) { <span class="note">{{ it.note }}</span> }
              </label>
            </li>
          } @empty {
            <li class="empty">{{ loading() ? 'Searching…' : query() ? 'No matches for “' + query() + '”.' : 'Nothing to show.' }}</li>
          }
        </ul>
        @if (results().length >= limit()) { <p class="hint">Showing the first {{ limit() }} matches. Type more to narrow it down.</p> }
        @if (error(); as e) { <div class="notice bad" role="alert" style="margin: 0">{{ e }}</div> }
      </div>
      <div class="foot">
        <span class="count">{{ chosen().length ? chosen().length + ' selected' : '' }}</span>
        <button type="button" class="btn" [disabled]="busy()" (click)="cancel.emit()">Cancel</button>
        <button type="button" class="btn primary" [disabled]="busy() || !chosen().length" (click)="picked.emit(chosen())">{{ busy() ? 'Adding…' : confirmLabel() }}</button>
      </div>
    </dialog>
  `,
})
export class PickerDialog {
  readonly open = input(false);
  readonly title = input('Add');
  readonly placeholder = input('Search');
  readonly confirmLabel = input('Add');
  readonly busy = input(false);
  readonly error = input<string | null>(null);
  readonly limit = input(20);
  /** Called with what's typed; returns the rows to show. */
  readonly search = input.required<(q: string) => Promise<PickItem[]>>();
  readonly picked = output<PickItem[]>();
  readonly cancel = output<void>();
  readonly query = signal('');
  readonly results = signal<PickItem[]>([]);
  readonly chosen = signal<PickItem[]>([]);
  readonly loading = signal(false);
  private readonly dlg = viewChild.required<ElementRef<HTMLDialogElement>>('dlg');
  private timer?: ReturnType<typeof setTimeout>;
  private seq = 0;

  constructor() {
    effect(() => {
      const d = this.dlg().nativeElement, open = this.open();
      if (open && !d.open) {
        untracked(() => { this.query.set(''); this.chosen.set([]); void this.run(''); });
        d.showModal();
      }
      if (!open && d.open) d.close();
    });
  }

  type(q: string) {
    this.query.set(q);
    clearTimeout(this.timer);
    this.timer = setTimeout(() => void this.run(q), 200);
  }

  private async run(q: string) {
    const mine = ++this.seq;
    this.loading.set(true);
    try {
      const r = await this.search()(q.trim());
      if (mine === this.seq) this.results.set(r);
    } finally {
      if (mine === this.seq) this.loading.set(false);
    }
  }

  isChosen(id: string) { return this.chosen().some((c) => c.id === id); }
  toggle(it: PickItem) {
    if (it.disabled) return;
    this.chosen.update((c) => (c.some((x) => x.id === it.id) ? c.filter((x) => x.id !== it.id) : [...c, it]));
  }
  initials(n: string) { return n.split(' ').map((w) => w[0]).slice(0, 2).join(''); }
}
