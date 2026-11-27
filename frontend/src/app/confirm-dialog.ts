import { Component, ElementRef, effect, input, output, viewChild } from '@angular/core';

/**
 * A confirmation for something that can't be undone, like deleting a user or a group. It says what will happen and
 * what's kept, and the destructive button is the one that needs a deliberate click.
 */
@Component({
  selector: 'app-confirm-dialog',
  styles: [`
    dialog { border: 1px solid var(--line); border-radius: 12px; padding: 0; width: min(480px, calc(100vw - 32px));
      background: var(--surface); color: var(--ink); box-shadow: 0 20px 60px rgb(0 0 0 / 25%); }
    dialog::backdrop { background: rgb(15 20 25 / 45%); }
    .body { padding: 20px 22px 8px; }
    h2 { font-size: 18px; margin: 0 0 8px; }
    ul { margin: 8px 0 0; padding-left: 20px; font-size: 14px; }
    li { margin: 4px 0; }
    .foot { display: flex; justify-content: flex-end; gap: 8px; padding: 14px 22px 18px; }
    .btn.destroy { background: var(--bad-ink); border-color: var(--bad-ink); color: #fff; }
    .btn.destroy:hover:not(:disabled) { filter: brightness(1.08); background: var(--bad-ink); }
  `],
  template: `
    <dialog #dlg (close)="closed()" (cancel)="$event.preventDefault(); cancel.emit()" aria-labelledby="confirm-title">
      <div class="body">
        <h2 id="confirm-title">{{ title() }}</h2>
        <p style="margin: 0">{{ message() }}</p>
        @if (points().length) {
          <ul>@for (p of points(); track $index) { <li>{{ p }}</li> }</ul>
        }
        @if (error(); as e) { <div class="notice bad" role="alert" style="margin-bottom: 0">{{ e }}</div> }
      </div>
      <div class="foot">
        <button type="button" class="btn" [disabled]="busy()" (click)="cancel.emit()" autofocus>Cancel</button>
        <button type="button" class="btn destroy" [disabled]="busy()" (click)="confirm.emit()">{{ busy() ? 'Working…' : confirmLabel() }}</button>
      </div>
    </dialog>
  `,
})
export class ConfirmDialog {
  readonly open = input(false);
  readonly title = input('Are you sure?');
  readonly message = input('');
  readonly points = input<string[]>([]);
  readonly confirmLabel = input('Delete');
  readonly busy = input(false);
  readonly error = input<string | null>(null);
  readonly confirm = output<void>();
  readonly cancel = output<void>();
  private readonly dlg = viewChild.required<ElementRef<HTMLDialogElement>>('dlg');

  constructor() {
    effect(() => {
      const d = this.dlg().nativeElement;
      if (this.open() && !d.open) d.showModal();
      if (!this.open() && d.open) d.close();
    });
  }

  closed() {
    if (this.open()) this.cancel.emit();
  }
}
