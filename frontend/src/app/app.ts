import { Component, computed, inject } from '@angular/core';
import { Router, RouterLink, RouterLinkActive, RouterOutlet } from '@angular/router';
import { Api, AuthStore, StatusStore } from './api';

@Component({
  selector: 'app-root',
  imports: [RouterOutlet, RouterLink, RouterLinkActive],
  template: `
    @if (person(); as p) {
      <header class="topbar">
        <a class="brand" routerLink="/"><img src="favicon.svg" alt="" width="22" height="22" />{{ company() }} Service Desk</a>
        <nav aria-label="Main">
          @if (auth.staff()) {
            <a routerLink="/dashboard" routerLinkActive="active">Dashboard</a>
            <a routerLink="/tickets" routerLinkActive="active">Tickets</a>
            <a routerLink="/kb" routerLinkActive="active">Knowledge</a>
            <a routerLink="/playbooks" routerLinkActive="active">Playbooks</a>
            <a routerLink="/changes" routerLinkActive="active">Changes</a>
            <a routerLink="/directory" routerLinkActive="active">Directory</a>
          } @else {
            <a routerLink="/tickets" routerLinkActive="active">My tickets</a>
          }
          <a routerLink="/inbox" routerLinkActive="active">My account</a>
          @if (auth.admin()) {
            <a routerLink="/search" routerLinkActive="active">Docs search</a>
            <a routerLink="/library" routerLinkActive="active">Library</a>
            <a routerLink="/eval" routerLinkActive="active">Evaluation</a>
            <a routerLink="/privacy" routerLinkActive="active">Privacy</a>
            <a routerLink="/settings" routerLinkActive="active">Settings</a>
          }
        </nav>
        <div class="topstatus">
          @if (auth.admin() && store.ingestActive()) {
            <a class="pill busy" routerLink="/library"><span class="dot"></span>Indexing {{ progress() }}</a>
          }
          @if (auth.staff() && status(); as s) {
            <span class="pill" [class.bad]="!s.ollama.reachable" title="{{ s.ollama.error ?? 'Ollama ' + s.ollama.version }}">
              <span class="dot"></span>Ollama
            </span>
          }
          <span class="who" [title]="p.title + ' · ' + p.email">
            <span class="avatar" aria-hidden="true">{{ initials() }}</span>
            <span class="who-text"><b>{{ p.name }}</b><span class="muted">{{ roleLabel() }}</span></span>
          </span>
          <button type="button" class="link" (click)="logout()">Sign out</button>
        </div>
      </header>

      @if (store.serverDown()) {
        <div class="banner bad" role="alert">The ResolveDesk server isn't responding. Is the jar still running?</div>
      } @else if (auth.staff()) {
        @for (a of alerts(); track a) {
          <div class="banner warn" role="alert">{{ a }}</div>
        }
      }
    }

    <main><router-outlet /></main>
  `,
})
export class App {
  readonly store = inject(StatusStore);
  readonly auth = inject(AuthStore);
  private readonly api = inject(Api);
  private readonly router = inject(Router);
  readonly status = this.store.status;
  readonly person = this.auth.person;
  readonly company = computed(() => (this.auth.me() || null)?.company ?? 'Acme');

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
