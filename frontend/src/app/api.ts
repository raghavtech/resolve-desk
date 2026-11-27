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
  subCategory: string | null;
  priority: Priority | null;
  requesterId: string | null;
  assignedTo: string | null;
  /** Restricted tickets are seen only by the requester, the assignee and members of these groups. */
  access: { restricted: boolean; groups: string[]; reasons: string[]; manual: boolean };
}

export interface AccessRule { name: string; phrases: string[]; categories: string[]; groups: string[]; enabled: boolean }
export interface AccessConfig { enabled: boolean; rules: AccessRule[] }

export type Priority = 'P1' | 'P2' | 'P3' | 'P4';
export const PRIORITY_LABELS: Record<Priority, string> = { P1: 'Critical', P2: 'High', P3: 'Moderate', P4: 'Low' };
export type Role = 'EMPLOYEE' | 'AGENT' | 'ADMIN' | 'AI';

export interface Person {
  id: string;
  name: string;
  title: string;
  department: string;
  location: string;
  role: Role;
  manager: string | null;
  groups: string[];
  username: string;
  email: string;
}

export interface Me {
  person: Person;
  company: string;
  staff: boolean;
  admin: boolean;
  /** The profile photo's version, or null without one. */
  avatar: string | null;
}

export function avatarUrl(personId: string, version: string) {
  return `/api/people/${encodeURIComponent(personId)}/avatar?v=${encodeURIComponent(version)}`;
}

export interface NetworkAccount {
  enabled: boolean;
  locked: boolean;
  failedAttempts: number;
  lockedAt: string | null;
  passwordLastSet: string | null;
  unlockedAt: string | null;
  unlockedBy: string | null;
}

export interface InboxMessage {
  id: string;
  to: string;
  from: string;
  subject: string;
  body: string;
  at: string;
  resetToken: string | null;
  ticket: string | null;
  readAt: string | null;
}

export interface Attachment { id: string; name: string; size: number; contentType: string }

export type CallStage = 'IDENTIFY' | 'PIN' | 'PROBLEM' | 'CONFIRM' | 'WORKING' | 'STEPS_CHECK' | 'ANSWER' | 'ANYTHING_ELSE' | 'TRANSFERRED' | 'ENDED';

/** A Call IT session. Step 1 carries the caller's words as text. */
export interface Call {
  id: string;
  number: string;
  verifiedBy: string | null;
  summaryText: string | null;
  summaryAt: string | null;
  transcriptPurged: boolean;
  channel: 'BROWSER' | 'PHONE';
  verifiedEmployeeId: string | null;
  verifiedName: string | null;
  stage: CallStage;
  ticket: string | null;
  tickets: string[];
  actions: string[];
  outcome: 'RESOLVED' | 'TICKET_FILED' | 'TRANSFERRED' | 'ABANDONED' | null;
  transferReason: string | null;
  busy: boolean;
  startedAt: string;
  endedAt: string | null;
  turns: { speaker: 'CALLER' | 'AI' | 'SYSTEM'; text: string; at: string }[];
}

export interface RelatedIncident {
  number: string; shortDescription: string; state: TicketState | null; priority: string | null; group: string | null;
  assignee: string | null; resolvedAt: string | null;
}

export interface CallSummary { summary: string; incidents: RelatedIncident[]; at: string; model: string }

export interface PinStatus { set: boolean; setAt: string | null; lockedUntil: string | null }

export interface Triage {
  category: Category;
  subCategory: string;
  priority: Priority;
  priorityLabel: string;
  impact: 'INDIVIDUAL' | 'TEAM' | 'ORGANIZATION';
  urgency: 'LOW' | 'MEDIUM' | 'HIGH';
  confidence: 'high' | 'medium' | 'low';
  reason: string;
  source: 'llm' | 'rules';
  categoryVotes: Record<string, number>;
  neighbours: string[];
}

export interface JournalEntry {
  id: string;
  ticket: string;
  kind: 'COMMENT' | 'WORK_NOTE';
  authorId: string;
  authorName: string;
  authorRole: Role;
  text: string;
  tag: string | null;
  at: string;
  attachments: Attachment[] | null;
}

export type RunStatus = 'RUNNING' | 'AWAITING_APPROVAL' | 'AWAITING_REQUESTER' | 'RESOLVED' | 'HANDED_OFF' | 'FAILED' | 'CONTINUED' | 'CLOSED';
export type ActionStatus = 'PENDING_APPROVAL' | 'VERIFIED' | 'UNVERIFIED' | 'FAILED' | 'SKIPPED' | 'BLOCKED' | 'REJECTED';
export type AgentRole = 'RESOLVER' | 'EXPLORER' | 'CRITIC' | 'REMEDIATION';

export interface PlanStep {
  type: 'ACTION' | 'USER' | 'AGENT';
  text: string;
  action: string | null;
  cites: string[];
}

export interface AgentRun {
  id: string;
  ticket: string;
  status: RunStatus;
  trigger: string;
  startedAt: string;
  updatedAt: string;
  finishedAt: string | null;
  triage: Triage | null;
  sources: { articles: string[]; incidents: string[]; coveredBy: string | null; millis: number } | null;
  plan: { interpretation: string; summary: string; question: string | null; steps: PlanStep[]; source: string; unknownCites: string[] } | null;
  revisions: number;
  research: { loop: number; queries: string[]; newSources: number; score: number }[];
  critique: {
    score: number;
    evidenceCap: number;
    llmScore: number | null;
    signals: { name: string; ok: boolean; detail: string; cap: number | null }[];
    issues: string[];
    strengths: string[];
    gaps: string[];
    searchFor: string[];
  } | null;
  actions: {
    action: string;
    label: string;
    decision: 'AUTO' | 'APPROVAL' | 'SKIP' | 'BLOCKED';
    checks: { name: string; ok: boolean; detail: string }[];
    reason: string;
    status: ActionStatus;
    detail: string | null;
    verification: string | null;
    decidedBy: string | null;
    at: string;
  }[];
  steps: { role: AgentRole; title: string; detail?: string; at: string; millis?: number }[];
  handoff: { group: string; assigneeId: string | null; assigneeName: string | null; reason: string } | null;
  recognition: Recognition | null;
  /** The playbook this run acted on; fellBack when its plan scored too low and the run researched as usual. */
  playbook: { id: string; title: string; path: RecognitionPath; fellBack: boolean; note: string } | null;
  modelCalls: number;
  spotCheck: { playbookId: string; agreed: boolean; inconclusive: boolean; detail: string; at: string } | null;
  spotCheckCalls: number;
  awaitingReply: boolean;
  error: string | null;
}

export interface OrgPersonView {
  person: Person; account: NetworkAccount | null; openAssigned: number; avatar: string | null; roles: string[];
  active: boolean; directRole: Role | null;
}

export interface PersonInput { name: string; title: string; department: string; location: string; role: Role; manager: string | null; groups: string[] | null }
export interface GroupInput { name: string; category: Category; description: string; manager: string | null; roles: string[]; includeAi: boolean }

export interface OrgGroupView {
  name: string; category: Category; description: string; members: string[]; includesAi: boolean; open: number;
  manager: string | null; roles: string[];
}

export interface OrgView {
  company: string;
  domain: string;
  departments: { id: string; name: string; head: string }[];
  groups: OrgGroupView[];
  people: OrgPersonView[];
}

/** A person found by the directory search; member says whether they're already in the group searched for. */
export interface PersonMatch { id: string; name: string; title: string; department: string; email: string; avatar: string | null; member: boolean }

export interface RoleGrant { id: string; name: string; description: string; sources: string[] }

export interface PersonDetail {
  view: OrgPersonView; manager: Person | null; reports: Person[];
  groups: { group: string; category: Category; manager: boolean; member: boolean }[];
  roles: RoleGrant[]; openRequested: number; departmentName: string;
}

export interface GroupDetail {
  group: OrgGroupView; manager: Person | null; members: OrgPersonView[];
  roles: { id: string; name: string; description: string }[]; openByState: Record<string, number>;
}

export const ROLE_NAMES: Record<string, string> = { employee: 'Employee', agent: 'Agent', admin: 'Admin', ai: 'AI specialist' };

export interface Dashboard {
  counts: Record<'NEW' | 'IN_PROGRESS' | 'RESOLVED' | 'CLOSED' | 'OPEN' | 'DONE' | 'TOTAL', number>;
  byCategory: { key: Category; label: string; newCount: number; inProgress: number; resolved: number }[];
  openByPriority: Record<Priority | 'NONE', number>;
  openByGroup: Record<string, number>;
  openByAssignee: Record<string, number>;
  daily: { date: string; opened: number; resolved: number }[];
  oldestOpen: Ticket[];
  ai: {
    tickets: number;
    byStatus: Record<RunStatus, number>;
    resolvedByAi: number;
    resolutionRate: number | null;
    averageScore: number | null;
    scores: Record<string, number>;
    actions: Record<string, number>;
    recent: { ticket: string; shortDescription: string | null; status: RunStatus; score: number | null; at: string; handedTo: string | null }[];
  };
}

export type TraceKind = 'LLM' | 'SEARCH' | 'DECISION' | 'ACTION' | 'NOTE';

export interface TraceEntry {
  seq: number;
  stage: string;
  kind: TraceKind;
  title: string;
  summary: string | null;
  at: string;
  millis: number;
  data: Record<string, any>;
}

export interface AgentTrace {
  runId: string;
  ticket: string;
  trigger: string | null;
  startedAt: string;
  entries: TraceEntry[];
}

export const RUN_STATUS_LABELS: Record<RunStatus, string> = {
  RUNNING: 'Working on it',
  AWAITING_APPROVAL: 'Waiting for approval',
  AWAITING_REQUESTER: 'Waiting for the requester',
  RESOLVED: 'Resolved by AI',
  HANDED_OFF: 'Handed off to a person',
  FAILED: 'Failed',
  CONTINUED: 'Continued in a newer run',
  CLOSED: 'Closed by the requester',
};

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

export interface PiiRule {
  name: string;
  pattern: string;
  placeholder: string;
  contextWords: string[];
  caseSensitive: boolean;
  enabled: boolean;
}

export interface PrivacyConfig {
  enabled: boolean;
  emails: boolean;
  phones: boolean;
  idNumbers: boolean;
  employeeIds: boolean;
  financial: boolean;
  salary: boolean;
  names: boolean;
  keepStaffNames: boolean;
  employeeIdPattern: string;
  customRules: PiiRule[];
  allowList: string[];
}

export interface PiiBuiltIn { key: keyof PrivacyConfig; label: string; placeholder: string; description: string; example: string }
export interface PiiFinding { kind: string; placeholder: string; start: number; end: number; value: string }

export type PlaybookLevel = 'LEARNING' | 'ASSISTED' | 'REFLEX';
export type RecognitionPath = 'REFLEX' | 'ASSISTED' | 'SLOW';

export interface Recognition {
  playbookId: string | null;
  title: string | null;
  level: PlaybookLevel | null;
  similarity: number;
  margin: number;
  runnerUp: string | null;
  checks: { name: string; ok: boolean; detail: string }[];
  path: RecognitionPath;
  reason: string;
  shadow: boolean;
  at: string;
}

export interface PlaybookStep { type: 'USER' | 'STAFF' | 'STEP'; text: string }

/** A person's version of a playbook. Consolidation won't rewrite it until it is reset. */
export interface PlaybookEdit { title: string; summary: string; steps: { type: 'USER' | 'STAFF'; text: string }[]; actions: string[] }

export interface Playbook {
  id: string;
  title: string;
  summary: string | null;
  category: string;
  product: string | null;
  level: PlaybookLevel;
  readyForReflex: boolean;
  levelReason: string | null;
  status: 'ACTIVE' | 'SUSPENDED' | 'RETIRED';
  statusReason: string | null;
  approvedBy: string | null;
  approvedAt: string | null;
  /** Action ids the AI ran in at least half of its own successful fixes. */
  actions: string[];
  editedBy: string | null;
  editedAt: string | null;
  /** A spot check disagreed: held at Assisted until approved again. */
  reviewReason: string | null;
  reviewSince: string | null;
  radius: number;
  cues: string[];
  neighbour: { id: string; title: string; similarity: number; terms: string[] } | null;
  steps: PlaybookStep[];
  sources: string[];
  lessonIds: string[];
  distilledBy: string | null;
  successes: number;
  failures: number;
  confirmed: number;
  lastUsed: string | null;
  createdAt: string;
  updatedAt: string;
}

export interface Lesson {
  id: string;
  ticket: string;
  category: string;
  subCategory: string | null;
  product: string | null;
  problem: string;
  resolution: string | null;
  steps: PlaybookStep[];
  sources: string[];
  by: 'AI' | 'STAFF';
  afterHandoff: boolean;
  fromHistory: boolean;
  verdict: 'PENDING' | 'CONFIRMED' | 'HELD' | 'REOPENED';
  resolvedAt: string;
  verdictAt: string | null;
  recognised: string | null;
  recognisedPath: RecognitionPath | null;
  usedPlaybook: string | null;
  fellBack: boolean;
  playbookId: string | null;
  outdatedBy: string | null;
}

export interface PlaybookOverview {
  stats: {
    lessons: number; pending: number; confirmed: number; held: number; reopened: number; byAi: number; byStaff: number;
    learnedFromColleagues: number; fromHistory: number; outdated: number; playbooks: number; learning: number;
    assisted: number; reflex: number; readyForReflex: number; suspended: number; retired: number;
  };
  shadow: { recognitions: number; wouldUse: number; wouldReflex: number; judged: number; agreed: number; agreement: number | null };
  acted: { runs: number; fellBack: number; judged: number; succeeded: number; successRate: number | null };
  spot: { checked: number; agreed: number; disagreed: number; inconclusive: number };
  playbooks: Playbook[];
  lastRun: {
    at: string; millis: number; lessons: number; counted: number; outdated: number; playbooks: number; created: number;
    updated: number; suspended: number; distilled: number; error: string | null;
  } | null;
  consolidating: boolean;
  settings: { enabled: boolean; act: boolean; spotCheckRate: number; holdDays: number; minLessons: number; similarity: number; reflexRequiresApproval: boolean;
    assistedMinSuccesses: number; reflexMinSuccesses: number; assistedMinRate: number; reflexMinRate: number };
}

export interface PlaybookDetail {
  playbook: Playbook;
  lessons: Lesson[];
  recognitions: Record<string, Recognition>[];
}

export interface ChangeRef { id: string; title: string; effectiveAt: string }

export interface ChangeEvent {
  id: string;
  effectiveAt: string;
  title: string;
  description: string | null;
  product: string | null;
  location: string | null;
  terms: string[];
  createdAt: string;
  createdBy: string | null;
}

export interface ChangeInput {
  effectiveAt: string;
  title: string;
  description?: string;
  product?: string;
  location?: string;
  terms?: string[];
}

export interface StaleArticle { number: string; title: string; product: string | null; updatedAt: string; change: ChangeEvent }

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
  /** The change event that makes this outdated: resolved, or for an article last updated, before it. */
  change: ChangeRef | null;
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
  /** The change event that makes this outdated: resolved, or for an article last updated, before it. */
  change: ChangeRef | null;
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
    changeAware: boolean;
    changeWeight: number;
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

// ---- Evaluation harness ------------------------------------------------------------------------------------

export type MetricMap = Record<string, number | null>;

export interface EvalVariant {
  id: string;
  label: string;
  stage: string | null;
  skipped: boolean;
  note: string | null;
  metrics: MetricMap;
  delta: MetricMap;
  millis: number;
}

export interface EvalRanked { number: string; grade: number; outdated: boolean; score: number; relevance: number }

export interface EvalAnswer {
  text: string;
  cited: string[];
  unknownCitations: string[];
  stepsFound: string[];
  stepsMissing: string[];
  forbiddenFound: string[];
  abstained: boolean;
  judgeScore: number | null;
  judgeReason: string | null;
  millis: number;
}

export interface EvalCase {
  id: string;
  shortDescription: string;
  incidents: EvalRanked[];
  articles: EvalRanked[];
  covered: boolean;
  documented: boolean;
  context: string[];
  metrics: MetricMap;
  answer: EvalAnswer | null;
  warnings: string[];
}

export interface EvalSetup {
  cases: number;
  goldenSetVersion: number;
  kIncidents: number;
  kArticles: number;
  answers: boolean;
  judge: boolean;
  answerModel: string;
  judgeModel: string | null;
  rewriteModel: string;
  embeddingModel: string;
  reranker: string;
  rerankerAvailable: boolean;
  stages: Record<string, string>;
}

export interface EvalReport {
  id: string;
  startedAt: string;
  totalMillis: number;
  setup: EvalSetup;
  glossary: Record<string, string>;
  baseline: EvalVariant;
  ablations: EvalVariant[];
  cases: EvalCase[];
  warnings: string[];
}

export interface EvalStatus {
  running: boolean;
  phase: string | null;
  done: number;
  total: number;
  startedAt: string | null;
  finishedAt: string | null;
  error: string | null;
  reportId: string | null;
}

export interface EvalRequest {
  ablations?: boolean;
  answers?: boolean;
  judge?: boolean;
  answerAblations?: boolean;
  judgeModel?: string;
  caseIds?: string[];
}

/** Metrics where a smaller number is better, so a drop is an improvement. */
export function lowerIsBetter(metric: string): boolean {
  return ['stale@', 'unusableLeak', 'context.outdated', 'context.chars', 'citesOutdated', 'answer.forbidden', 'privacy.leak', 'access.leak'].some((m) => metric.includes(m));
}

export function errorMessage(e: unknown): string {
  if (e instanceof HttpErrorResponse) {
    return e.error?.error ?? (e.status === 0 ? 'The ResolveDesk server is not responding.' : e.message);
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
  myTickets(state: string, assignedTo: string, category: string, offset: number, limit: number) {
    const params: Record<string, string | number> = { offset, limit };
    if (category) params['category'] = category;
    if (state) params['state'] = state;
    if (assignedTo) params['assignedTo'] = assignedTo;
    return firstValueFrom(this.http.get<{ total: number; tickets: Ticket[] }>('/api/tickets', { params }));
  }

  // ---- Sign-in ----
  login(username: string, password: string) {
    return firstValueFrom(this.http.post<Me>('/api/auth/login', { username, password }));
  }
  logout() {
    return firstValueFrom(this.http.post<unknown>('/api/auth/logout', null));
  }
  me() {
    return firstValueFrom(this.http.get<Me>('/api/auth/me'));
  }
  demoAccounts() {
    return firstValueFrom(this.http.get<{ username: string; name: string; title: string; role: Role }[]>('/api/auth/demo-accounts'));
  }

  // ---- The signed-in person's account and inbox ----
  myAccount() {
    return firstValueFrom(this.http.get<NetworkAccount>('/api/me/account'));
  }
  simulateLockout() {
    return firstValueFrom(this.http.post<NetworkAccount>('/api/me/account/simulate-lockout', null));
  }
  inbox(all = false) {
    return firstValueFrom(this.http.get<InboxMessage[]>(`/api/me/inbox?all=${all}`));
  }
  startCall(phone: boolean) {
    return firstValueFrom(this.http.post<Call>('/api/calls', { phone }));
  }
  call(id: string) {
    return firstValueFrom(this.http.get<Call>(`/api/calls/${encodeURIComponent(id)}`));
  }
  callSay(id: string, text: string) {
    return firstValueFrom(this.http.post<Call>(`/api/calls/${encodeURIComponent(id)}/say`, { text }));
  }
  callKeypad(id: string, digits: string) {
    return firstValueFrom(this.http.post<Call>(`/api/calls/${encodeURIComponent(id)}/keypad`, { digits }));
  }
  interactions(ticket?: string) {
    return firstValueFrom(this.http.get<Call[]>(`/api/calls${ticket ? '?ticket=' + encodeURIComponent(ticket) : ''}`));
  }
  callRelated(id: string) {
    return firstValueFrom(this.http.get<RelatedIncident[]>(`/api/calls/${encodeURIComponent(id)}/related`));
  }
  summarizeCall(id: string) {
    return firstValueFrom(this.http.post<CallSummary>(`/api/calls/${encodeURIComponent(id)}/summary`, null));
  }
  callScript() {
    return firstValueFrom(this.http.get<{ defaults: Record<string, string> }>('/api/calls/script'));
  }
  voiceSample(voice: string, speed: number) {
    return firstValueFrom(this.http.get(`/api/calls/voices/sample?voice=${encodeURIComponent(voice)}&speed=${speed}`, { responseType: 'arraybuffer' }));
  }
  callSpeechParts(id: string, turn: number) {
    return firstValueFrom(this.http.get<{ parts: number }>(`/api/calls/${encodeURIComponent(id)}/turns/${turn}/parts`));
  }
  voiceAvailable() {
    return firstValueFrom(this.http.get<{ available: boolean }>('/api/calls/voice'));
  }
  /** Recorded speech: transcribed locally, then handled like typed words. */
  callAudio(id: string, wav: Blob) {
    return firstValueFrom(this.http.post<{ heard: string; millis: number; call: Call }>(
      `/api/calls/${encodeURIComponent(id)}/audio`, wav, { headers: { 'Content-Type': 'audio/wav' } }));
  }
  callSpeech(id: string, turn: number, part?: number) {
    const q = part === undefined ? '' : `?part=${part}`;
    return firstValueFrom(this.http.get(`/api/calls/${encodeURIComponent(id)}/turns/${turn}/speech${q}`, { responseType: 'arraybuffer' }));
  }
  hangUp(id: string) {
    return firstValueFrom(this.http.post<Call>(`/api/calls/${encodeURIComponent(id)}/hangup`, null));
  }
  uploadAvatar(photo: Blob) {
    return firstValueFrom(this.http.post<{ avatar: string }>('/api/me/avatar', photo, { headers: { 'Content-Type': photo.type || 'image/jpeg' } }));
  }
  removeAvatar() {
    return firstValueFrom(this.http.delete<{ removed: boolean }>('/api/me/avatar'));
  }
  pinStatus() {
    return firstValueFrom(this.http.get<PinStatus>('/api/me/pin'));
  }
  setPin(pin: string) {
    return firstValueFrom(this.http.post<PinStatus>('/api/me/pin', { pin }));
  }
  unreadMail() {
    return firstValueFrom(this.http.get<{ count: number }>('/api/me/inbox/unread'));
  }
  markRead(id: string) {
    return firstValueFrom(this.http.post<InboxMessage>(`/api/me/inbox/${encodeURIComponent(id)}/read`, null));
  }
  resetLink(token: string) {
    return firstValueFrom(this.http.get<{ valid: boolean; used: boolean; expiresAt: string | null; mine: boolean }>(`/api/me/reset/${encodeURIComponent(token)}`));
  }
  completeReset(token: string, password: string) {
    return firstValueFrom(this.http.post<NetworkAccount>(`/api/me/reset/${encodeURIComponent(token)}`, { password }));
  }

  // ---- Triage, journal and the AI specialist ----
  triage(shortDescription: string, description?: string, category?: string) {
    return firstValueFrom(this.http.post<Triage>('/api/tickets/triage', { shortDescription, description, category }));
  }
  journal(number: string) {
    return firstValueFrom(this.http.get<JournalEntry[]>(`/api/tickets/${encodeURIComponent(number)}/journal`));
  }
  addJournal(number: string, text: string, kind: 'COMMENT' | 'WORK_NOTE') {
    return firstValueFrom(this.http.post<JournalEntry>(`/api/tickets/${encodeURIComponent(number)}/comments`, { text, kind }));
  }
  /** Files with an optional comment. */
  attach(number: string, files: File[], text: string, kind: 'COMMENT' | 'WORK_NOTE') {
    const form = new FormData();
    files.forEach((f) => form.append('files', f, f.name));
    if (text) form.append('text', text);
    form.append('kind', kind);
    return firstValueFrom(this.http.post<JournalEntry>(`/api/tickets/${encodeURIComponent(number)}/attachments`, form));
  }
  attachmentUrl(number: string, id: string) {
    return `/api/tickets/${encodeURIComponent(number)}/attachments/${encodeURIComponent(id)}`;
  }
  closeTicket(number: string, comment: string) {
    return firstValueFrom(this.http.post<Ticket>(`/api/tickets/${encodeURIComponent(number)}/close`, { comment }));
  }
  agentRun(number: string) {
    return firstValueFrom(this.http.get<{ busy: boolean; run: AgentRun | null; history?: number }>(`/api/tickets/${encodeURIComponent(number)}/agent`));
  }
  confirmFix(number: string, fixed: boolean) {
    return firstValueFrom(this.http.post<AgentRun>(`/api/tickets/${encodeURIComponent(number)}/confirm`, { fixed }));
  }
  assignTicket(number: string, assignee: string | null, group?: string) {
    return firstValueFrom(this.http.post<Ticket>(`/api/tickets/${encodeURIComponent(number)}/assign`, { assignee, group }));
  }
  approveActions(number: string) {
    return firstValueFrom(this.http.post<AgentRun>(`/api/agent/${encodeURIComponent(number)}/approve`, null));
  }
  rejectActions(number: string, reason: string) {
    return firstValueFrom(this.http.post<AgentRun>(`/api/agent/${encodeURIComponent(number)}/reject`, { reason }));
  }
  agentTrace(number: string) {
    return firstValueFrom(this.http.get<AgentTrace[]>(`/api/agent/${encodeURIComponent(number)}/trace`));
  }
  approvals() {
    return firstValueFrom(this.http.get<AgentRun[]>('/api/agent/approvals'));
  }
  dashboard(days = 14) {
    return firstValueFrom(this.http.get<Dashboard>(`/api/dashboard?days=${days}`));
  }
  accessRules() {
    return firstValueFrom(this.http.get<AccessConfig>('/api/privacy/access'));
  }
  saveAccessRules(config: AccessConfig) {
    return firstValueFrom(this.http.put<AccessConfig>('/api/privacy/access', config));
  }
  applyAccessRules() {
    return firstValueFrom(this.http.post<{ restricted: number }>('/api/privacy/access/apply', null));
  }
  setTicketAccess(number: string, restricted: boolean, groups: string[]) {
    return firstValueFrom(this.http.post<Ticket>(`/api/tickets/${encodeURIComponent(number)}/access`, { restricted, groups }));
  }
  privacy() {
    return firstValueFrom(this.http.get<{ config: PrivacyConfig; builtIns: PiiBuiltIn[] }>('/api/privacy'));
  }
  savePrivacy(config: PrivacyConfig) {
    return firstValueFrom(this.http.put<PrivacyConfig>('/api/privacy', config));
  }
  testPrivacy(text: string, config: PrivacyConfig) {
    return firstValueFrom(this.http.post<{ redacted: string; findings: PiiFinding[] }>('/api/privacy/test', { text, config }));
  }
  playbooks() {
    return firstValueFrom(this.http.get<PlaybookOverview>('/api/playbooks'));
  }
  playbook(id: string) {
    return firstValueFrom(this.http.get<PlaybookDetail>(`/api/playbooks/${encodeURIComponent(id)}`));
  }
  consolidatePlaybooks() {
    return firstValueFrom(this.http.post<{ started: boolean }>('/api/playbooks/consolidate', null));
  }
  learnFromHistory() {
    return firstValueFrom(this.http.post<{ added: number; started: boolean }>('/api/playbooks/learn-history', null));
  }
  approvePlaybook(id: string) {
    return firstValueFrom(this.http.post<Playbook>(`/api/playbooks/${encodeURIComponent(id)}/approve`, null));
  }
  revokePlaybook(id: string) {
    return firstValueFrom(this.http.delete<Playbook>(`/api/playbooks/${encodeURIComponent(id)}/approve`));
  }
  retirePlaybook(id: string) {
    return firstValueFrom(this.http.post<Playbook>(`/api/playbooks/${encodeURIComponent(id)}/retire`, null));
  }
  editPlaybook(id: string, edit: PlaybookEdit) {
    return firstValueFrom(this.http.put<Playbook>(`/api/playbooks/${encodeURIComponent(id)}`, edit));
  }
  resetPlaybookEdit(id: string) {
    return firstValueFrom(this.http.delete<Playbook>(`/api/playbooks/${encodeURIComponent(id)}/edit`));
  }
  reinstatePlaybook(id: string) {
    return firstValueFrom(this.http.post<Playbook>(`/api/playbooks/${encodeURIComponent(id)}/reinstate`, null));
  }
  resetExperience() {
    return firstValueFrom(this.http.delete<unknown>('/api/playbooks'));
  }
  changes() {
    return firstValueFrom(this.http.get<{ change: ChangeEvent; incidents: number; articles: number }[]>('/api/changes'));
  }
  staleArticles() {
    return firstValueFrom(this.http.get<StaleArticle[]>('/api/changes/stale-articles'));
  }
  createChange(c: ChangeInput) {
    return firstValueFrom(this.http.post<ChangeEvent>('/api/changes', c));
  }
  updateChange(id: string, c: ChangeInput) {
    return firstValueFrom(this.http.put<ChangeEvent>(`/api/changes/${encodeURIComponent(id)}`, c));
  }
  deleteChange(id: string) {
    return firstValueFrom(this.http.delete<unknown>(`/api/changes/${encodeURIComponent(id)}`));
  }
  deleteAllChanges() {
    return firstValueFrom(this.http.delete<unknown>('/api/changes'));
  }
  sampleChanges() {
    return firstValueFrom(this.http.post<{ imported: number; errors: string[] }>('/api/changes/sample', null));
  }
  evalStatus() {
    return firstValueFrom(this.http.get<{ status: EvalStatus; reports: string[] }>('/api/eval'));
  }
  startEval(req: EvalRequest) {
    return firstValueFrom(this.http.post<EvalStatus>('/api/eval', req));
  }
  cancelEval() {
    return firstValueFrom(this.http.delete<EvalStatus>('/api/eval'));
  }
  evalReport(id: string) {
    return firstValueFrom(this.http.get<EvalReport>(`/api/eval/reports/${encodeURIComponent(id)}`));
  }
  goldenSet() {
    return firstValueFrom(this.http.get<{ version: number; cases: { id: string; ticket: { shortDescription: string } }[] }>('/api/eval/golden-set'));
  }
  org() {
    return firstValueFrom(this.http.get<OrgView>('/api/org'));
  }
  createPerson(p: PersonInput) {
    return firstValueFrom(this.http.post<OrgPersonView>('/api/org/people', p));
  }
  updatePerson(id: string, p: PersonInput) {
    return firstValueFrom(this.http.put<OrgPersonView>(`/api/org/people/${encodeURIComponent(id)}`, p));
  }
  setPersonActive(id: string, active: boolean) {
    return firstValueFrom(this.http.post<OrgPersonView>(`/api/org/people/${encodeURIComponent(id)}/active`, { active }));
  }
  deletePerson(id: string) {
    return firstValueFrom(this.http.delete<{ deleted: boolean }>(`/api/org/people/${encodeURIComponent(id)}`));
  }
  createGroup(g: GroupInput) {
    return firstValueFrom(this.http.post<OrgGroupView>('/api/org/groups', g));
  }
  updateGroup(name: string, g: GroupInput) {
    return firstValueFrom(this.http.put<OrgGroupView>(`/api/org/groups/${encodeURIComponent(name)}`, g));
  }
  deleteGroup(name: string) {
    return firstValueFrom(this.http.delete<{ deleted: boolean }>(`/api/org/groups/${encodeURIComponent(name)}`));
  }
  searchPeople(q: string, group?: string, limit = 20) {
    const params: Record<string, string> = { q, limit: String(limit) };
    if (group) params['group'] = group;
    return firstValueFrom(this.http.get<PersonMatch[]>('/api/org/people/search', { params }));
  }
  addMember(group: string, id: string) {
    return firstValueFrom(this.http.post<OrgPersonView>(`/api/org/groups/${encodeURIComponent(group)}/members/${encodeURIComponent(id)}`, null));
  }
  removeMember(group: string, id: string) {
    return firstValueFrom(this.http.delete<OrgPersonView>(`/api/org/groups/${encodeURIComponent(group)}/members/${encodeURIComponent(id)}`));
  }
  orgPerson(id: string) {
    return firstValueFrom(this.http.get<PersonDetail>(`/api/org/people/${encodeURIComponent(id)}`));
  }
  orgGroup(name: string) {
    return firstValueFrom(this.http.get<GroupDetail>(`/api/org/groups/${encodeURIComponent(name)}`));
  }
  lockAccount(id: string) {
    return firstValueFrom(this.http.post<NetworkAccount>(`/api/org/accounts/${encodeURIComponent(id)}/lock`, null));
  }
  unlockAccount(id: string) {
    return firstValueFrom(this.http.post<NetworkAccount>(`/api/org/accounts/${encodeURIComponent(id)}/unlock`, null));
  }
  resetDirectory() {
    return firstValueFrom(this.http.post<unknown>('/api/org/reset', null));
  }

  createTicket(t: {
    category: string;
    shortDescription: string;
    description?: string;
    requester?: string;
    product?: string;
    location?: string;
    subCategory?: string;
    priority?: string;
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
    if (res.status === 401) {
      location.hash = '#/login';
    }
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

/** Who is signed in. Null until checked; then a Me, or false when nobody is. */
@Injectable({ providedIn: 'root' })
export class AuthStore {
  private readonly api = inject(Api);
  readonly me = signal<Me | null | false>(null);
  readonly person = computed(() => (this.me() || null)?.person ?? null);
  readonly staff = computed(() => !!(this.me() || null)?.staff);
  readonly admin = computed(() => !!(this.me() || null)?.admin);
  private checking: Promise<Me | false> | null = null;

  /** Resolves once the session is known, asking the server at most once at a time. */
  ensure(): Promise<Me | false> {
    const m = this.me();
    if (m !== null) return Promise.resolve(m);
    this.checking ??= this.api.me().then(
      (me) => (this.me.set(me), me),
      () => (this.me.set(false), false as const),
    ).finally(() => (this.checking = null));
    return this.checking;
  }

  set(me: Me | false) {
    this.me.set(me);
  }
}

/** Polls server status for the whole app: quickly during an ingest, gently otherwise. */
/** Unread mail for the sidebar badge, refreshed every 30 seconds while someone is signed in. */
@Injectable({ providedIn: 'root' })
export class MailStore {
  private readonly api = inject(Api);
  readonly unread = signal(0);
  private timer: ReturnType<typeof setInterval> | null = null;

  start() {
    void this.refresh();
    this.timer ??= setInterval(() => void this.refresh(), 30_000);
  }

  stop() {
    if (this.timer) clearInterval(this.timer);
    this.timer = null;
    this.unread.set(0);
  }

  async refresh() {
    try {
      this.unread.set((await this.api.unreadMail()).count);
    } catch {
      // Signed out or the server is down; the badge just stays as it was.
    }
  }
}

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
