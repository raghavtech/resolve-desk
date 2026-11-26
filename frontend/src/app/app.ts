import { Component, computed, inject } from '@angular/core';
import { RouterLink, RouterLinkActive, RouterOutlet } from '@angular/router';
import { StatusStore } from './api';

@Component({
  selector: 'app-root',
  imports: [RouterOutlet, RouterLink, RouterLinkActive],
  template: `
    <header class="topbar">
      <a class="brand" routerLink="/"><img src="favicon.svg" alt="" width="22" height="22" />RAG Search</a>
      <nav aria-label="Main">
        <a routerLink="/" routerLinkActive="active" [routerLinkActiveOptions]="{ exact: true }">Search</a>
        <a routerLink="/tickets" routerLinkActive="active">Service desk</a>
        <a routerLink="/kb" routerLinkActive="active">Knowledge</a>
        <a routerLink="/library" routerLinkActive="active">Library</a>
        <a routerLink="/settings" routerLinkActive="active">Settings</a>
      </nav>
      <div class="topstatus">
        @if (store.ingestActive()) {
          <a class="pill busy" routerLink="/library"><span class="dot"></span>Indexing {{ progress() }}</a>
        }
        @if (status(); as s) {
          <span class="muted num">{{ s.index.chunks.toLocaleString() }} chunks</span>
          <span class="pill" [class.bad]="!s.ollama.reachable" title="{{ s.ollama.error ?? 'Ollama ' + s.ollama.version }}">
            <span class="dot"></span>Ollama
          </span>
        }
      </div>
    </header>

    @if (store.serverDown()) {
      <div class="banner bad" role="alert">The RAG Search server isn't responding. Is the jar still running?</div>
    } @else {
      @for (a of alerts(); track a) {
        <div class="banner warn" role="alert">{{ a }}</div>
      }
    }

    <main><router-outlet /></main>
  `,
})
export class App {
  readonly store = inject(StatusStore);
  readonly status = this.store.status;

  readonly progress = computed(() => {
    const i = this.status()?.ingest;
    if (!i || !i.bytesTotal) return '';
    return `${Math.floor((100 * i.bytesDone) / i.bytesTotal)}%`;
  });

  readonly alerts = computed(() => {
    const s = this.status();
    const cfg = this.store.settings();
    if (!s) return [];
    if (!s.ollama.reachable) return [`Ollama isn't reachable: ${s.ollama.error}`];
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
}
