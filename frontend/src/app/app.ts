import { Component, computed, effect, inject, signal } from '@angular/core';
import { NgTemplateOutlet } from '@angular/common';
import { Router, RouterLink, RouterLinkActive, RouterOutlet } from '@angular/router';
import { Api, AuthStore, MailStore, StatusStore, avatarUrl } from './api';

type Theme = 'light' | 'dark' | 'system';

/** Outline icons, 24-unit grid, drawn with the link's text colour. */
const ICONS: Record<string, string> = {
  dashboard: 'M4 4h7v7H4zM13 4h7v4h-7zM13 10h7v10h-7zM4 13h7v7H4z',
  tickets: 'M4 6h16v4a2 2 0 0 0 0 4v4H4v-4a2 2 0 0 0 0-4zM10 6v12',
  kb: 'M5 4h9a4 4 0 0 1 4 4v12H9a4 4 0 0 1-4-4zM5 16a4 4 0 0 1 4-4h9',
  changes: 'M4 12h4l3-7 4 14 3-7h2',
  directory: 'M9 11a3.5 3.5 0 1 0 0-7 3.5 3.5 0 0 0 0 7zM3 20c0-3.3 2.7-6 6-6s6 2.7 6 6M16 4.5a3.5 3.5 0 0 1 0 6.5M18 14c2 .8 3 2.8 3 6',
  playbooks: 'M13 3 5 13h6l-1 8 8-10h-6z',
  eval: 'M4 20V10M10 20V4M16 20v-7M22 20H2',
  search: 'M11 18a7 7 0 1 0 0-14 7 7 0 0 0 0 14zM21 21l-4.5-4.5',
  library: 'M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z',
  privacy: 'M12 3 5 6v5c0 4.5 3 8.5 7 10 4-1.5 7-5.5 7-10V6zM9.5 12l2 2 3.5-4',
  settings: 'M4 7h10M18 7h2M4 17h4M12 17h8M16 5v4M10 15v4',
  account: 'M12 12a4 4 0 1 0 0-8 4 4 0 0 0 0 8zM4 21c0-4 3.6-7 8-7s8 3 8 7',
  inbox: 'M3 13l3-8h12l3 8v6H3zM3 13h5l1 3h6l1-3h5',
  interactions: 'M4 5h12v8H9l-4 3v-3H4zM16 9h4v8h-1v3l-4-3h-4v-2',
  voice: 'M12 3a3 3 0 0 0-3 3v6a3 3 0 0 0 6 0V6a3 3 0 0 0-3-3zM5 11a7 7 0 0 0 14 0M12 18v3M8 21h8',
  phone: 'M5 4h4l2 5-2.5 1.5a11 11 0 0 0 5 5L15 13l5 2v4a2 2 0 0 1-2 2A16 16 0 0 1 3 6a2 2 0 0 1 2-2z',
};

@Component({
  selector: 'app-root',
  imports: [RouterOutlet, RouterLink, RouterLinkActive, NgTemplateOutlet],
  template: `
    <div [class.shell]="person()">
      @if (person(); as p) {
        <aside class="sidebar">
          <a class="brand" routerLink="/"><img src="favicon.svg" alt="" width="26" height="26" />
            <span>{{ company() }}<small>Service Desk</small></span></a>
          <nav aria-label="Main">
            @if (auth.staff()) {
              <div class="nav-group">
                <div class="nav-label">Service desk</div>
                @for (l of deskLinks; track l.path) { <ng-container *ngTemplateOutlet="link; context: { $implicit: l }" /> }
              </div>
              <div class="nav-group">
                <div class="nav-label">AI specialist</div>
                <ng-container *ngTemplateOutlet="link; context: { $implicit: { path: '/playbooks', label: 'Playbooks', icon: 'playbooks' } }" />
                @if (auth.admin()) {
                  <ng-container *ngTemplateOutlet="link; context: { $implicit: { path: '/voice-assistant', label: 'Voice assistant', icon: 'voice' } }" />
                  <ng-container *ngTemplateOutlet="link; context: { $implicit: { path: '/eval', label: 'Evaluation', icon: 'eval' } }" />
                }
              </div>
            } @else {
              <div class="nav-group">
                <ng-container *ngTemplateOutlet="link; context: { $implicit: { path: '/tickets', label: 'My tickets', icon: 'tickets' } }" />
                <ng-container *ngTemplateOutlet="link; context: { $implicit: { path: '/call', label: 'Call IT', icon: 'phone' } }" />
                <ng-container *ngTemplateOutlet="link; context: { $implicit: { path: '/inbox', label: 'Inbox', icon: 'inbox', badge: mail.unread() } }" />
                <ng-container *ngTemplateOutlet="link; context: { $implicit: { path: '/account', label: 'My account', icon: 'account' } }" />
              </div>
            }
            @if (auth.admin()) {
              <div class="nav-group">
                <div class="nav-label">Administration</div>
                @for (l of adminLinks; track l.path) { <ng-container *ngTemplateOutlet="link; context: { $implicit: l }" /> }
              </div>
            }
            @if (auth.staff()) {
              <div class="nav-group">
                <div class="nav-label">You</div>
                <ng-container *ngTemplateOutlet="link; context: { $implicit: { path: '/call', label: 'Call IT', icon: 'phone' } }" />
                <ng-container *ngTemplateOutlet="link; context: { $implicit: { path: '/inbox', label: 'Inbox', icon: 'inbox', badge: mail.unread() } }" />
                <ng-container *ngTemplateOutlet="link; context: { $implicit: { path: '/account', label: 'My account', icon: 'account' } }" />
              </div>
            }
          </nav>
          <div class="sidebar-foot">
            @if (auth.staff()) {
              <div class="status-row">
                @if (auth.admin() && store.ingestActive()) {
                  <a class="pill busy" routerLink="/library"><span class="dot"></span>Indexing {{ progress() }}</a>
                }
                @if (status(); as s) {
                  <span class="pill" [class.bad]="!s.ollama.reachable" title="{{ s.ollama.error ?? 'Ollama ' + s.ollama.version }}">
                    <span class="dot"></span>Ollama {{ s.ollama.reachable ? 'connected' : 'unreachable' }}
                  </span>
                }
              </div>
            }
            <div class="seg" role="group" aria-label="Theme">
              @for (t of themes; track t.id) {
                <button type="button" [class.on]="theme() === t.id" [attr.aria-pressed]="theme() === t.id" (click)="setTheme(t.id)">{{ t.label }}</button>
              }
            </div>
            <div class="user-row">
              <a class="who" routerLink="/account" [title]="'Your profile · ' + p.email" aria-label="Your profile">
                @if (photo(); as src) {
                  <img class="avatar" [src]="src" alt="" />
                } @else {
                  <span class="avatar" aria-hidden="true">{{ initials() }}</span>
                }
                <span class="who-text"><b>{{ p.name }}</b><span class="muted">{{ roleLabel() }}</span></span>
              </a>
              <button type="button" class="link" (click)="logout()">Sign out</button>
            </div>
          </div>
        </aside>
      }

      <div class="main-col">
        @if (person()) {
          @if (store.serverDown()) {
            <div class="banner bad" role="alert">The ResolveDesk server isn't responding. Is the jar still running?</div>
          } @else if (auth.staff()) {
            @for (a of alerts(); track a) {
              <div class="banner warn" role="alert">{{ a }}</div>
            }
          }
        }
        <main><router-outlet /></main>
      </div>
    </div>

    <ng-template #link let-l>
      <a class="nav-link" [routerLink]="l.path" routerLinkActive="active">
        <svg viewBox="0 0 24 24" aria-hidden="true"><path [attr.d]="icons[l.icon]" /></svg>{{ l.label }}
        @if (l.badge) { <span class="nav-badge" [attr.aria-label]="l.badge + ' unread'">{{ l.badge }}</span> }
      </a>
    </ng-template>
  `,
})
export class App {
  readonly icons = ICONS;
  readonly deskLinks = [
    { path: '/dashboard', label: 'Dashboard', icon: 'dashboard' },
    { path: '/tickets', label: 'Tickets', icon: 'tickets' },
    { path: '/interactions', label: 'Interactions', icon: 'interactions' },
    { path: '/kb', label: 'Knowledge', icon: 'kb' },
    { path: '/changes', label: 'Changes', icon: 'changes' },
    { path: '/directory', label: 'Directory', icon: 'directory' },
  ];
  readonly adminLinks = [
    { path: '/search', label: 'Docs search', icon: 'search' },
    { path: '/library', label: 'Library', icon: 'library' },
    { path: '/privacy', label: 'Privacy', icon: 'privacy' },
    { path: '/settings', label: 'Settings', icon: 'settings' },
  ];
  readonly themes: { id: Theme; label: string }[] = [
    { id: 'light', label: 'Light' },
    { id: 'dark', label: 'Dark' },
    { id: 'system', label: 'System' },
  ];
  readonly mail = inject(MailStore);

  constructor() {
    effect(() => {
      if (this.person()) {
        this.mail.start();
      } else {
        this.mail.stop();
      }
    });
    // Settings are admin-only on the server, so only an admin's browser asks for them.
    effect(() => {
      if (this.auth.admin() && !this.store.settings()) {
        void this.store.loadSettings();
      }
    });
  }

  readonly theme = signal<Theme>((document.documentElement.dataset['theme'] as Theme) || 'light');

  setTheme(t: Theme) {
    this.theme.set(t);
    document.documentElement.dataset['theme'] = t;
    try {
      localStorage.setItem('resolvedesk.theme', t);
    } catch {
      // Private browsing: the choice lasts for this page only.
    }
  }
  readonly store = inject(StatusStore);
  readonly auth = inject(AuthStore);
  private readonly api = inject(Api);
  private readonly router = inject(Router);
  readonly status = this.store.status;
  readonly person = this.auth.person;
  readonly company = computed(() => (this.auth.me() || null)?.company ?? 'Acme');

  readonly photo = computed(() => {
    const me = this.auth.me();
    return me && me.avatar ? avatarUrl(me.person.id, me.avatar) : null;
  });
  readonly initials = computed(() => (this.person()?.name ?? '').split(' ').map((w) => w[0]).slice(0, 2).join(''));
  readonly roleLabel = computed(() => {
    const p = this.person();
    if (!p) return '';
    if (p.role === 'ADMIN') return 'IT admin';
    if (p.role === 'AGENT') return p.groups[0] ?? 'Support';
    return p.title;
  });

  readonly progress = computed(() => {
    const i = this.status()?.ingest;
    if (!i || !i.bytesTotal) return '';
    return `${Math.floor((100 * i.bytesDone) / i.bytesTotal)}%`;
  });

  readonly alerts = computed(() => {
    const s = this.status();
    const cfg = this.store.settings();
    if (!s) return [];
    if (!s.ollama.reachable) return [`Ollama isn't reachable: ${s.ollama.error}. The AI specialist will hand tickets to people.`];
    if (!cfg) return [];
    const out: string[] = [];
    const has = (m: string) => s.ollama.models.some((n) => n === m || n === `${m}:latest`);
    if (!has(cfg['index'].embeddingModel)) {
      out.push(`The embedding model isn't installed. Run: ollama pull ${cfg['index'].embeddingModel}`);
    }
    if (!has(cfg['generation'].model)) {
      out.push(`The answer model isn't installed. Run: ollama pull ${cfg['generation'].model}, or choose another in Settings.`);
    }
    return out;
  });

  async logout() {
    try {
      await this.api.logout();
    } finally {
      this.auth.set(false);
      this.store.settings.set(null);
      await this.router.navigate(['/login']);
    }
  }
}
