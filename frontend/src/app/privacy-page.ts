import { Component, computed, inject, signal } from '@angular/core';
import { AccessConfig, AccessRule, Api, PiiBuiltIn, PiiFinding, PiiRule, PrivacyConfig, errorMessage } from './api';

const SAMPLE = `Called Alex Johnson back on +1 212 555 0147 (employee ID E1042). Her base salary is $92,000.
Card 4111 1111 1111 1111 was charged twice; refunds up to $500 need no approval.
For help, email servicedesk@acme.example. My manager Grace Kim approved it.`;

/**
 * PII masking: which built-in detectors run, the admin's own rules, the allow-list, and a test bench that shows
 * what the unsaved configuration would mask.
 */
@Component({
  selector: 'app-privacy-page',
  styles: [`
    .det { display: grid; grid-template-columns: 28px minmax(0, 1fr) auto; gap: 2px 12px; padding: 10px 0; border-top: 1px solid var(--line); align-items: start; }
    .det:first-of-type { border-top: 0; }
    .det .name { font-weight: 550; }
    .det .ph { font-family: ui-monospace, Menlo, monospace; font-size: 12px; color: var(--muted); }
    .det .desc { grid-column: 2 / -1; font-size: 13px; color: var(--muted); }
    .rule { border: 1px solid var(--line); border-radius: 8px; padding: 12px; margin-bottom: 10px; display: grid; gap: 10px; }
    .rule-row { display: grid; grid-template-columns: 1fr 2fr 1fr; gap: 10px; }
    @media (max-width: 800px) { .rule-row { grid-template-columns: 1fr; } }
    .rule-foot { display: flex; gap: 18px; align-items: center; flex-wrap: wrap; font-size: 14px; }
    .rule-foot label { display: inline-flex; gap: 6px; align-items: center; }
    .mono { font-family: ui-monospace, Menlo, monospace; font-size: 13px; }
    .out { white-space: pre-wrap; background: var(--surface-2); border-radius: 6px; padding: 10px 12px; font-size: 14px; min-height: 60px; }
    .savebar { position: sticky; bottom: 0; display: flex; gap: 10px; align-items: center; padding: 10px 0; background: var(--bg); }
    .master { display: flex; align-items: center; gap: 10px; font-weight: 550; }
  `],
  template: `
    <div class="page">
      <div class="card-head">
        <div>
          <h1>Privacy</h1>
          <p class="muted lead">
            Personal data in past incidents and articles is masked before anyone else sees it or it reaches the AI. Tickets
            keep the original, so the requester and staff opening the ticket still see what was written.
          </p>
        </div>
      </div>

      @if (error(); as e) {
        <div class="notice bad" role="alert">{{ e }}</div>
      }
      @if (note(); as n) {
        <div class="notice ok">{{ n }}</div>
      }

      @if (cfg(); as c) {
        <section class="card">
          <label class="master"><input type="checkbox" class="toggle" [checked]="c.enabled" (change)="set('enabled', $any($event.target).checked)" /> Mask personal data</label>
          @if (!c.enabled) {
            <div class="notice warn">Masking is off. Names, emails, salaries and other details in past tickets can reach other employees and the AI.</div>
          }
        </section>

        <section class="card">
          <h2>Built-in detectors</h2>
          @for (b of builtIns(); track b.key) {
            <div class="det">
              <input type="checkbox" class="toggle" [checked]="c[b.key]" (change)="set(b.key, $any($event.target).checked)" [attr.aria-label]="b.label" />
              <span class="name">{{ b.label }}</span>
              <span class="ph">{{ b.placeholder }}</span>
              <span class="desc">{{ b.description }} Example: <span class="mono">{{ b.example }}</span></span>
              @if (b.key === 'employeeIds') {
                <label class="stack desc" style="grid-column: 2 / -1">Company employee ID format (regular expression, blank to turn off)
                  <input #ep type="text" class="mono" [value]="c.employeeIdPattern" (input)="set('employeeIdPattern', ep.value)" />
                </label>
              }
              @if (b.key === 'names') {
                <label class="desc" style="grid-column: 2 / -1; display: flex; gap: 8px; align-items: center">
                  <input type="checkbox" class="toggle" [checked]="c.keepStaffNames" (change)="set('keepStaffNames', $any($event.target).checked)" />
                  Keep support staff names. They're work contacts, so "ask Grace Kim in Payroll" stays readable.
                </label>
              }
            </div>
          }
        </section>

        <section class="card">
          <div class="card-head">
            <div>
              <h2>Your own rules</h2>
              <p class="muted small">Add any other kind of personal data. The pattern is a regular expression; if it has a capture
                group, only the group is masked, so <span class="mono">badge #?(\\d{{ '{' }}5{{ '}' }})</span> keeps the word "badge". Context words
                limit it to sentences that mention one of them, which avoids masking every five-digit number.</p>
            </div>
            <button type="button" class="btn" (click)="addRule()">Add rule</button>
          </div>
          @for (r of c.customRules; track $index; let i = $index) {
            <div class="rule">
              <div class="rule-row">
                <label class="stack">Name
                  <input #rn type="text" maxlength="60" placeholder="Badge number" [value]="r.name" (input)="patchRule(i, { name: rn.value })" />
                </label>
                <label class="stack">Pattern
                  <input #rp type="text" class="mono" maxlength="500" placeholder="#?(\\d{5})" [value]="r.pattern" (input)="patchRule(i, { pattern: rp.value })" />
                </label>
                <label class="stack">Placeholder
                  <input #rh type="text" maxlength="60" [placeholder]="placeholderFor(r)" [value]="r.placeholder" (input)="patchRule(i, { placeholder: rh.value })" />
                </label>
              </div>
              <label class="stack">Context words <span class="muted">(optional, comma-separated)</span>
                <input #rc type="text" placeholder="badge, access card" [value]="r.contextWords.join(', ')" (input)="patchRule(i, { contextWords: split(rc.value) })" />
              </label>
              <div class="rule-foot">
                <label><input type="checkbox" class="toggle" [checked]="r.enabled" (change)="patchRule(i, { enabled: $any($event.target).checked })" /> On</label>
                <label><input type="checkbox" class="toggle" [checked]="r.caseSensitive" (change)="patchRule(i, { caseSensitive: $any($event.target).checked })" /> Case-sensitive</label>
                <button type="button" class="link" (click)="removeRule(i)">Remove</button>
              </div>
            </div>
          } @empty {
            <p class="muted">No rules of your own yet.</p>
          }
        </section>

        <section class="card">
          <h2>Never mask</h2>
          <p class="muted small">Contact details that should stay in resolution steps, such as support mailboxes and phone lines.
            One per line. <span class="mono">*</span> matches anything, as in <span class="mono">*&#64;support.acme.example</span>.
            Phone numbers match by digits, so spacing doesn't matter.</p>
          <textarea #al class="plain mono" rows="6" style="width: 100%" [value]="c.allowList.join('\\n')" (input)="set('allowList', lines(al.value))"></textarea>
        </section>

        @if (access(); as ac) {
          <section class="card">
            <div class="card-head">
              <div>
                <h2>Restricted cases</h2>
                <p class="muted small">Sensitive tickets are restricted as soon as they're filed: only the requester, the
                  assignee and the groups below can see them, in ticket lists and in every search, the AI specialist's
                  included. Masking hides details; restriction hides the whole case. The IT admin has no automatic access.
                  Staff can also change access on any ticket they can see.</p>
              </div>
            </div>
            <label class="master"><input type="checkbox" class="toggle" [checked]="ac.enabled" (change)="patchAccess({ enabled: $any($event.target).checked })" /> Restrict sensitive cases</label>
            @for (r of ac.rules; track $index; let i = $index) {
              <div class="rule" style="margin-top: 10px">
                <div class="rule-row" style="grid-template-columns: 1fr 2fr">
                  <label class="stack">Name
                    <input #an type="text" maxlength="60" [value]="r.name" (input)="patchAccessRule(i, { name: an.value })" />
                  </label>
                  <label class="stack">Phrases <span class="muted">(comma-separated, whole words, any case)</span>
                    <input #ap type="text" [value]="r.phrases.join(', ')" (input)="patchAccessRule(i, { phrases: split(ap.value) })" />
                  </label>
                </div>
                <div class="rule-foot">
                  <span class="muted small">Categories:</span>
                  @for (c of categories; track c) {
                    <button type="button" class="chip" [class.on]="r.categories.includes(c)" (click)="toggleIn(i, 'categories', c)">{{ c }}</button>
                  }
                  <span class="muted small">{{ r.categories.length ? '' : '(all)' }}</span>
                </div>
                <div class="rule-foot">
                  <span class="muted small">Share with:</span>
                  @for (g of groups(); track g) {
                    <button type="button" class="chip" [class.on]="r.groups.includes(g)" (click)="toggleIn(i, 'groups', g)">{{ g }}</button>
                  }
                </div>
                <div class="rule-foot">
                  <label><input type="checkbox" class="toggle" [checked]="r.enabled" (change)="patchAccessRule(i, { enabled: $any($event.target).checked })" /> On</label>
                  <button type="button" class="link" (click)="removeAccessRule(i)">Remove</button>
                </div>
              </div>
            }
            <div class="row" style="margin-top: 12px; gap: 10px">
              <button type="button" class="btn" (click)="addAccessRule()">Add rule</button>
              <button type="button" class="btn primary" [disabled]="busy() || !accessDirty()" (click)="saveAccess()">Save rules</button>
              <button type="button" class="btn" [disabled]="busy() || accessDirty()" (click)="applyAccess()" title="Run the saved rules over existing tickets. Tickets whose access a person set are left alone.">Apply to existing tickets</button>
            </div>
          </section>
        }

        <section class="card">
          <h2>Test</h2>
          <p class="muted small">Uses the settings on this page, saved or not.</p>
          <textarea #tt class="plain" rows="5" style="width: 100%" [value]="sample()" (input)="sample.set(tt.value)"></textarea>
          <div class="row" style="margin: 10px 0">
            <button type="button" class="btn" [disabled]="busy()" (click)="test()">Test</button>
          </div>
          @if (result(); as r) {
            <div class="out">{{ r.redacted }}</div>
            @if (r.findings.length) {
              <table style="margin-top: 10px">
                <thead><tr><th>Kind</th><th>Found</th><th>Masked as</th></tr></thead>
                <tbody>
                  @for (f of r.findings; track $index) {
                    <tr><td>{{ f.kind }}</td><td class="mono">{{ f.value }}</td><td class="mono">{{ f.placeholder }}</td></tr>
                  }
                </tbody>
              </table>
            } @else {
              <p class="muted small">Nothing to mask.</p>
            }
          }
        </section>

        <div class="savebar">
          <button type="button" class="btn primary" [disabled]="busy() || !dirty()" (click)="save()">Save</button>
          <button type="button" class="btn" [disabled]="busy() || !dirty()" (click)="revert()">Discard changes</button>
          @if (dirty()) { <span class="muted small">Unsaved changes</span> }
        </div>
      } @else if (!error()) {
        <p class="muted">Loading…</p>
      }
    </div>
  `,
})
export class PrivacyPage {
  private readonly api = inject(Api);
  readonly cfg = signal<PrivacyConfig | null>(null);
  private readonly saved = signal<string>('');
  readonly builtIns = signal<PiiBuiltIn[]>([]);
  readonly error = signal<string | null>(null);
  readonly note = signal<string | null>(null);
  readonly busy = signal(false);
  readonly sample = signal(SAMPLE);
  readonly result = signal<{ redacted: string; findings: PiiFinding[] } | null>(null);
  readonly dirty = computed(() => this.cfg() !== null && JSON.stringify(this.cfg()) !== this.saved());
  readonly categories = ['IT', 'HR', 'CSM'];
  readonly access = signal<AccessConfig | null>(null);
  private readonly accessSaved = signal('');
  readonly accessDirty = computed(() => this.access() !== null && JSON.stringify(this.access()) !== this.accessSaved());
  readonly groups = signal<string[]>([]);

  constructor() {
    void this.load();
  }

  async load() {
    try {
      const r = await this.api.privacy();
      this.builtIns.set(r.builtIns);
      this.cfg.set(r.config);
      this.saved.set(JSON.stringify(r.config));
      const [ac, org] = await Promise.all([this.api.accessRules(), this.api.org()]);
      this.access.set(ac);
      this.accessSaved.set(JSON.stringify(ac));
      this.groups.set(org.groups.map((g) => g.name));
      this.error.set(null);
      await this.test();
    } catch (err) {
      this.error.set(errorMessage(err));
    }
  }

  set<K extends keyof PrivacyConfig>(key: K, value: PrivacyConfig[K]) {
    this.note.set(null);
    this.cfg.update((c) => (c ? { ...c, [key]: value } : c));
  }

  addRule() {
    this.set('customRules', [...this.cfg()!.customRules,
      { name: '', pattern: '', placeholder: '', contextWords: [], caseSensitive: false, enabled: true }]);
  }

  patchRule(i: number, p: Partial<PiiRule>) {
    this.set('customRules', this.cfg()!.customRules.map((r, j) => (j === i ? { ...r, ...p } : r)));
  }

  removeRule(i: number) {
    this.set('customRules', this.cfg()!.customRules.filter((_, j) => j !== i));
  }

  placeholderFor(r: PiiRule) {
    return r.name.trim() ? `[${r.name.trim().toUpperCase()}]` : '[BADGE NUMBER]';
  }

  split(v: string) {
    return v.split(',').map((x) => x.trim()).filter((x) => x);
  }

  lines(v: string) {
    return v.split('\n').map((x) => x.trim()).filter((x) => x);
  }

  /** Rules still being typed (no name or pattern yet) are left out of tests rather than failing them. */
  private usable(c: PrivacyConfig): PrivacyConfig {
    return { ...c, customRules: c.customRules.filter((r) => r.name.trim() && r.pattern.trim()) };
  }

  async test() {
    const c = this.cfg();
    if (!c) return;
    this.busy.set(true);
    try {
      this.result.set(await this.api.testPrivacy(this.sample(), this.usable(c)));
      this.error.set(null);
    } catch (err) {
      this.error.set(errorMessage(err));
    } finally {
      this.busy.set(false);
    }
  }

  async save() {
    const c = this.cfg();
    if (!c) return;
    const incomplete = c.customRules.filter((r) => !r.name.trim() || !r.pattern.trim()).length;
    if (incomplete) {
      this.error.set(`${incomplete} rule${incomplete > 1 ? 's need' : ' needs'} a name and a pattern before saving.`);
      return;
    }
    this.busy.set(true);
    try {
      const saved = await this.api.savePrivacy(c);
      this.cfg.set(saved);
      this.saved.set(JSON.stringify(saved));
      this.note.set('Saved. The next search uses these settings.');
      this.error.set(null);
    } catch (err) {
      this.error.set(errorMessage(err));
    } finally {
      this.busy.set(false);
    }
  }

  patchAccess(p: Partial<AccessConfig>) {
    this.note.set(null);
    this.access.update((a) => (a ? { ...a, ...p } : a));
  }

  patchAccessRule(i: number, p: Partial<AccessRule>) {
    this.patchAccess({ rules: this.access()!.rules.map((r, j) => (j === i ? { ...r, ...p } : r)) });
  }

  toggleIn(i: number, key: 'categories' | 'groups', v: string) {
    const list = this.access()!.rules[i][key];
    this.patchAccessRule(i, { [key]: list.includes(v) ? list.filter((x) => x !== v) : [...list, v] });
  }

  addAccessRule() {
    this.patchAccess({ rules: [...this.access()!.rules, { name: '', phrases: [], categories: [], groups: [], enabled: true }] });
  }

  removeAccessRule(i: number) {
    this.patchAccess({ rules: this.access()!.rules.filter((_, j) => j !== i) });
  }

  async saveAccess() {
    const a = this.access();
    if (!a) return;
    const bad = a.rules.filter((r) => !r.name.trim() || !r.phrases.length || !r.groups.length).length;
    if (bad) {
      this.error.set(`${bad} rule${bad > 1 ? 's need' : ' needs'} a name, at least one phrase and a group to share with.`);
      return;
    }
    this.busy.set(true);
    try {
      const saved = await this.api.saveAccessRules(a);
      this.access.set(saved);
      this.accessSaved.set(JSON.stringify(saved));
      this.note.set('Rules saved. New tickets follow them now; apply them to existing tickets when you\'re ready.');
      this.error.set(null);
    } catch (err) {
      this.error.set(errorMessage(err));
    } finally {
      this.busy.set(false);
    }
  }

  async applyAccess() {
    this.busy.set(true);
    try {
      const r = await this.api.applyAccessRules();
      this.note.set(`Applied. ${r.restricted} ticket${r.restricted === 1 ? ' is' : 's are'} restricted.`);
      this.error.set(null);
    } catch (err) {
      this.error.set(errorMessage(err));
    } finally {
      this.busy.set(false);
    }
  }

  revert() {
    this.cfg.set(JSON.parse(this.saved()));
    this.note.set(null);
    this.error.set(null);
  }
}
