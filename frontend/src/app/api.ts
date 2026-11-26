import { HttpClient, HttpErrorResponse } from '@angular/common/http';
import { Injectable, computed, inject, signal } from '@angular/core';
import { firstValueFrom } from 'rxjs';

export type RetrievalMode = 'HYBRID' | 'VECTOR' | 'KEYWORD';
export type FileStatus = 'INDEXED' | 'EMPTY' | 'FAILED';
export type Settings = Record<string, any> & { sources: string[] };

export interface IngestStatus {
  state: 'IDLE' | 'SCANNING' | 'RUNNING' | 'CANCELLING' | 'DONE' | 'CANCELLED' | 'FAILED';
  message: string | null;
  startedAt: number;
  finishedAt: number;
  filesFound: number;
  filesToProcess: number;
  filesDone: number;
  filesFailed: number;
  filesEmpty: number;
  filesDeleted: number;
  bytesTotal: number;
  bytesDone: number;
  chunks: number;
  chunksPerSecond: number;
  etaSeconds: number;
  currentFiles: string[];
  recentErrors: string[];
}

export interface Status {
  ollama: { reachable: boolean; version?: string; error?: string; models: string[] };
  reranker: {
    enabled: boolean;
    repo: string;
    installed: boolean;
    download: { running: boolean; bytesDone: number; bytesTotal: number; error: string | null };
  };
  index: {
    chunks: number;
    files: number;
    indexed: number;
    empty: number;
    failed: number;
    diskBytes: number;
    extensions: Record<string, number>;
  };
  activeSpec: Record<string, any> | null;
  dimensions: number;
  reindexRequired: boolean;
  ingest: IngestStatus;
  dataDir: string;
}

export interface SearchHit {
  rank: number;
  fileId: string;
  path: string;
  filename: string;
  ext: string;
  title: string | null;
  section: string | null;
  chunkIndex: number;
  page: number;
  pageEnd: number;
  text: string;
  snippet: string;
  score: number;
  keywordRank: number | null;
  keywordScore: number | null;
  vectorRank: number | null;
  vectorScore: number | null;
  fusedScore: number;
  rerankScore: number | null;
}

export interface SearchResult {
  hits: SearchHit[];
  trace: { name: string; results: number; millis: number; detail: string | null }[];
  warnings: string[];
  totalMillis: number;
}

export interface AnswerStats {
  model?: string;
  passages: number;
  usedRanks?: number[];
  contextChars?: number;
  contextTrimmed?: boolean;
  contextFull?: boolean;
  promptTokens?: number;
  outputTokens?: number;
  evalMillis?: number;
  totalMillis?: number;
}

export interface FileRecord {
  id: string;
  path: string;
  ext: string;
  size: number;
  mtime: number;
  status: FileStatus;
  error: string | null;
  chunks: number;
  chars: number;
  pages: number;
  truncated: boolean;
  indexedAt: number;
}

export interface SearchParams {
  mode?: RetrievalMode;
  rerank?: boolean;
  extensions?: string[];
  pathPrefix?: string;
}

export type Category = 'IT' | 'HR' | 'CSM';
export type TicketState = 'NEW' | 'IN_PROGRESS' | 'RESOLVED' | 'CLOSED';

export interface Ticket {
  number: string;
  category: Category;
  state: TicketState;
  shortDescription: string;
  description: string | null;
  resolution: string | null;
  assignmentGroup: string | null;
  product: string | null;
  location: string | null;
  requester: string | null;
  openedAt: string;
  resolvedAt: string | null;
}

export interface TicketStats {
  total: number;
  searchable: number;
  byCategory: Record<string, number>;
  byState: Record<string, number>;
  oldestResolved: string | null;
  newestResolved: string | null;
  embeddingModel: string | null;
  products: string[];
  locations: string[];
  groups: string[];
}

export interface ImportReport {
  rows: number;
  imported: number;
  searchable: number;
  errors: string[];
}

export interface IncidentQuery {
  shortDescription: string;
  description?: string;
  category?: string;
  rewrite?: boolean;
  expand?: boolean;
  rerank?: boolean;
  recency?: boolean;
  topK?: number;
  excludeNumber?: string;
  product?: string;
  location?: string;
  assignmentGroup?: string;
}

export interface IncidentHit {
  rank: number;
  relevanceRank: number;
  number: string;
  category: Category;
  shortDescription: string;
  description: string | null;
  resolution: string;
  assignmentGroup: string | null;
  product: string | null;
  location: string | null;
  openedAt: string;
  resolvedAt: string;
  ageDays: number;
  keywordRank: number | null;
  vectorRank: number | null;
  vectorScore: number | null;
  matchedQueries: number;
  expansionMatch: boolean;
  fusedScore: number;
  rerankScore: number | null;
  relevance: number;
  metadataMatch: number | null;
  recency: number;
  score: number;
}

export type ArticleState = 'DRAFT' | 'REVIEW' | 'PUBLISHED' | 'RETIRED';

export interface Article {
  number: string;
  category: Category;
  state: ArticleState;
  active: boolean;
  title: string;
  symptoms: string | null;
  cause: string | null;
  steps: string;
  keywords: string[];
  product: string | null;
  location: string | null;
  author: string | null;
  sourceIncidents: string[];
  createdAt: string;
  updatedAt: string;
  publishedAt: string | null;
  validTo: string | null;
}

export interface ArticleInput {
  title: string;
  category: string;
  symptoms?: string;
  cause?: string;
  steps: string;
  keywords?: string[];
  product?: string;
  location?: string;
  author?: string;
  active?: boolean;
  validTo?: string;
  sourceIncidents?: string[];
}

export interface KbStats {
  total: number;
  usable: number;
  byState: Record<string, number>;
  byCategory: Record<string, number>;
  products: string[];
}

export interface ArticleHit {
  rank: number;
  relevanceRank: number;
  number: string;
  category: Category;
  title: string;
  symptoms: string | null;
  cause: string | null;
  steps: string;
  keywords: string[];
  product: string | null;
  location: string | null;
  updatedAt: string;
  ageDays: number;
  keywordRank: number | null;
  vectorRank: number | null;
  matchedQueries: number;
  expansionMatch: boolean;
  fusedScore: number;
  rerankScore: number | null;
  relevance: number;
  metadataMatch: number | null;
  recency: number;
  score: number;
}

export interface Coverage {
  searched: boolean;
  covered: boolean;
  bestArticle: string | null;
  bestRelevance: number | null;
  threshold: number;
}

export interface DraftResult {
  article: Article;
  generated: boolean;
  sources: string[];
  warning: string | null;
}

export interface IncidentResult {
  hits: IncidentHit[];
  articles: ArticleHit[];
  knowledge: Coverage;
  queries: string[];
  expansions: string[];
  trace: SearchResult['trace'];
  warnings: string[];
  scoring: {
    rerank: boolean;
    recency: boolean;
    halfLifeDays: number;
    weight: number;
    maxAgeDays: number;
    metadataMode: 'BOOST' | 'FILTER' | 'OFF';
    metadataWeight: number;
  };
  totalMillis: number;
}

export interface SuggestStats {
  model?: string;
  incidents: number;
  used?: string[];
  articles?: number;
  usedArticles?: string[];
  articlePriority?: 'BALANCED' | 'ARTICLES_FIRST' | 'ARTICLES_ONLY';
  heldBack?: string[];
  sameFix?: Record<string, string[]>;
  supersededBy?: Record<string, string>;
  unknownCitations?: string[];
  context?: string;
  contextChars?: number;
  contextCharsBefore?: number;
  contextTrimmed?: boolean;
  contextFull?: boolean;
  promptTokens?: number;
  outputTokens?: number;
  evalMillis?: number;
}

export function errorMessage(e: unknown): string {
  if (e instanceof HttpErrorResponse) {
    return e.error?.error ?? (e.status === 0 ? 'The RAG Search server is not responding.' : e.message);
  }
  return e instanceof Error ? e.message : String(e);
}

@Injectable({ providedIn: 'root' })
export class Api {
  private readonly http = inject(HttpClient);

  status() {
    return firstValueFrom(this.http.get<Status>('/api/status'));
  }
  settings() {
    return firstValueFrom(this.http.get<Settings>('/api/settings'));
  }
  defaults() {
    return firstValueFrom(this.http.get<Settings>('/api/settings/defaults'));
  }
  saveSettings(s: Settings) {
    return firstValueFrom(this.http.put<Settings>('/api/settings', s));
  }
  checkSource(path: string) {
    return firstValueFrom(this.http.post<{ path: string; ok: boolean }>('/api/sources/check', { path }));
  }
  search(query: string, params: SearchParams) {
    return firstValueFrom(this.http.post<SearchResult>('/api/search', { query, ...params }));
  }
  startIngest(retryFailed = false) {
    return firstValueFrom(this.http.post<IngestStatus>(`/api/ingest/start?retryFailed=${retryFailed}`, null));
  }
  reindex() {
    return firstValueFrom(this.http.post<IngestStatus>('/api/ingest/reindex', null));
  }
  cancelIngest() {
    return firstValueFrom(this.http.post<IngestStatus>('/api/ingest/cancel', null));
  }
  files(q: string, status: string, offset: number, limit: number) {
    const params: Record<string, string | number> = { offset, limit };
    if (q) params['q'] = q;
    if (status) params['status'] = status;
    return firstValueFrom(this.http.get<{ total: number; files: FileRecord[] }>('/api/files', { params }));
  }
  downloadReranker() {
    return firstValueFrom(this.http.post<unknown>('/api/reranker/download', null));
  }

  tickets(category: string, state: string, offset: number, limit: number) {
    const params: Record<string, string | number> = { offset, limit };
    if (category) params['category'] = category;
    if (state) params['state'] = state;
    return firstValueFrom(this.http.get<{ total: number; tickets: Ticket[] }>('/api/tickets', { params }));
  }
  ticketStats() {
    return firstValueFrom(this.http.get<TicketStats>('/api/tickets/stats'));
  }
  ticket(number: string) {
    return firstValueFrom(this.http.get<Ticket>(`/api/tickets/${encodeURIComponent(number)}`));
  }
  createTicket(t: {
    category: string;
    shortDescription: string;
    description?: string;
    requester?: string;
    product?: string;
    location?: string;
  }) {
    return firstValueFrom(this.http.post<Ticket>('/api/tickets', t));
  }
  resolveTicket(number: string, resolution: string, assignmentGroup?: string) {
    return firstValueFrom(this.http.post<Ticket>(`/api/tickets/${encodeURIComponent(number)}/resolve`, { resolution, assignmentGroup }));
  }
  reopenTicket(number: string) {
    return firstValueFrom(this.http.post<Ticket>(`/api/tickets/${encodeURIComponent(number)}/reopen`, null));
  }
  importTickets(file: File, replace: boolean) {
    const form = new FormData();
    form.append('file', file);
    return firstValueFrom(this.http.post<ImportReport>(`/api/tickets/import?replace=${replace}`, form));
  }
  importSampleTickets() {
    return firstValueFrom(this.http.post<ImportReport>('/api/tickets/import/sample?replace=true', null));
  }
  deleteTickets() {
    return firstValueFrom(this.http.delete<unknown>('/api/tickets'));
  }
  articles(category: string, state: string, offset: number, limit: number) {
    const params: Record<string, string | number> = { offset, limit };
    if (category) params['category'] = category;
    if (state) params['state'] = state;
    return firstValueFrom(this.http.get<{ total: number; articles: Article[] }>('/api/kb', { params }));
  }
  kbStats() {
    return firstValueFrom(this.http.get<KbStats>('/api/kb/stats'));
  }
  article(number: string) {
    return firstValueFrom(this.http.get<Article>(`/api/kb/${encodeURIComponent(number)}`));
  }
  createArticle(a: ArticleInput) {
    return firstValueFrom(this.http.post<Article>('/api/kb', a));
  }
  updateArticle(number: string, a: ArticleInput) {
    return firstValueFrom(this.http.put<Article>(`/api/kb/${encodeURIComponent(number)}`, a));
  }
  setArticleState(number: string, state: ArticleState) {
    return firstValueFrom(this.http.post<Article>(`/api/kb/${encodeURIComponent(number)}/state`, { state }));
  }
  draftArticle(req: {
    ticketNumber?: string;
    shortDescription?: string;
    description?: string;
    category?: string;
    product?: string;
    location?: string;
    resolution?: string;
  }) {
    return firstValueFrom(this.http.post<DraftResult>('/api/kb/draft', req));
  }
  importArticles(file: File, replace: boolean) {
    const form = new FormData();
    form.append('file', file);
    return firstValueFrom(this.http.post<{ rows: number; imported: number; usable: number; errors: string[] }>(`/api/kb/import?replace=${replace}`, form));
  }
  importSampleArticles() {
    return firstValueFrom(this.http.post<{ rows: number; imported: number; usable: number; errors: string[] }>('/api/kb/import/sample', null));
  }
  deleteArticles() {
    return firstValueFrom(this.http.delete<unknown>('/api/kb'));
  }
  similarIncidents(q: IncidentQuery) {
    return firstValueFrom(this.http.post<IncidentResult>('/api/tickets/similar', q));
  }
  /** Streams similar incidents, then suggested resolution steps. */
  suggest(q: IncidentQuery, signal: AbortSignal, on: (event: string, data: any) => void): Promise<void> {
    return this.stream('/api/tickets/suggest', q, signal, on);
  }

  /** Streams an answer. EventSource can't POST, so this reads the SSE format from fetch directly. */
  ask(question: string, params: SearchParams, signal: AbortSignal, on: (event: string, data: any) => void): Promise<void> {
    return this.stream('/api/ask', { question, ...params }, signal, on);
  }

  private async stream(url: string, body: unknown, signal: AbortSignal, on: (event: string, data: any) => void): Promise<void> {
    const res = await fetch(url, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Accept: 'text/event-stream' },
      body: JSON.stringify(body),
      signal,
    });
    if (!res.ok || !res.body) {
      const err = await res.json().catch(() => null);
      throw new Error(err?.error ?? `The server returned HTTP ${res.status}.`);
    }
    const reader = res.body.pipeThrough(new TextDecoderStream()).getReader();
    let buffer = '';
    for (;;) {
      const { value, done } = await reader.read();
      if (done) return;
      buffer += value;
      let split: number;
      while ((split = buffer.indexOf('\n\n')) >= 0) {
        const frame = buffer.slice(0, split);
        buffer = buffer.slice(split + 2);
        let event = 'message';
        const data: string[] = [];
        for (const line of frame.split('\n')) {
          if (line.startsWith('event:')) event = line.slice(6).trim();
          else if (line.startsWith('data:')) data.push(line.slice(5).replace(/^ /, ''));
        }
        if (data.length) on(event, JSON.parse(data.join('\n')));
      }
    }
  }
}

/** Polls server status for the whole app: quickly during an ingest, gently otherwise. */
@Injectable({ providedIn: 'root' })
export class StatusStore {
  private readonly api = inject(Api);
  readonly status = signal<Status | null>(null);
  readonly serverDown = signal(false);
  readonly settings = signal<Settings | null>(null);
  readonly ingestActive = computed(() => {
    const state = this.status()?.ingest.state;
    return state === 'SCANNING' || state === 'RUNNING' || state === 'CANCELLING';
  });

  constructor() {
    void this.loop();
    void this.loadSettings();
  }

  async loadSettings() {
    try {
      this.settings.set(await this.api.settings());
    } catch {
      // The status loop reports an unreachable server.
    }
  }

  async refresh() {
    try {
      this.status.set(await this.api.status());
      this.serverDown.set(false);
    } catch {
      this.serverDown.set(true);
    }
  }

  private async loop() {
    for (;;) {
      await this.refresh();
      const busy = this.ingestActive() || this.status()?.reranker.download.running;
      await new Promise((r) => setTimeout(r, busy ? 1000 : 5000));
    }
  }
}

export function bytes(n: number): string {
  if (!n) return '0 B';
  const units = ['B', 'KB', 'MB', 'GB', 'TB'];
  const i = Math.min(Math.floor(Math.log(n) / Math.log(1024)), units.length - 1);
  return `${(n / 1024 ** i).toFixed(i === 0 ? 0 : 1)} ${units[i]}`;
}

export function duration(seconds: number): string {
  if (seconds < 0) return '–';
  if (seconds < 60) return `${Math.round(seconds)}s`;
  if (seconds < 3600) return `${Math.floor(seconds / 60)}m ${Math.round(seconds % 60)}s`;
  return `${Math.floor(seconds / 3600)}h ${Math.round((seconds % 3600) / 60)}m`;
}

export function age(days: number): string {
  if (days < 1) return 'today';
  if (days < 60) return `${Math.round(days)} days ago`;
  if (days < 730) return `${Math.round(days / 30.4)} months ago`;
  return `${(days / 365.25).toFixed(1)} years ago`;
}

export const CATEGORY_LABELS: Record<Category, string> = { IT: 'IT', HR: 'HR', CSM: 'Customer service' };
export const STATE_LABELS: Record<TicketState, string> = { NEW: 'New', IN_PROGRESS: 'In progress', RESOLVED: 'Resolved', CLOSED: 'Closed' };

export const ARTICLE_STATE_LABELS: Record<ArticleState, string> = {
  DRAFT: 'Draft',
  REVIEW: 'In review',
  PUBLISHED: 'Published',
  RETIRED: 'Retired',
};

/** Whether search can use the article right now: published, active and not past its valid-to date. */
export function articleUsable(a: Article): boolean {
  return a.state === 'PUBLISHED' && a.active && (!a.validTo || new Date(a.validTo) > new Date());
}
