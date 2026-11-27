# Proposed enhancements

Ideas for the next stage of ResolveDesk. Each one builds on something the system already does. They are grouped by
the problem they solve, and the recommended order is at the end.

## 1. Learn from outcomes

### Resolution feedback loop

When an agent resolves a ticket with "Use suggested steps", record which incidents and articles the answer cited.
Then record whether the ticket stays resolved or gets reopened. That gives each source a success rate.

- Store per-source counters: times cited, times the ticket stayed resolved, times it was reopened.
- Add success rate as a ranking signal after recency, smoothed so new sources aren't penalised:
  `(resolved + 1) / (cited + 2)`.
- Effect: a five-year-old fix that keeps working stays high, and a recent fix that keeps getting reopened drops.
- Builds on: `TicketService.resolve`, `reopen`, and the citation list in the `done` event.

### Call IT: a voice channel answered by the AI (in progress)

Design doc: "ResolveDesk design: Call IT, a voice channel answered by the AI specialist".

- **Done (step 1):** the call conversation as text: verification by portal sign-in or employee ID and keypad PIN, PIN
  enrolment and lockouts, problem read-back, a ticket filed and worked by the AI specialist during the call, action
  emails, transcripts without PIN digits.
- **Done (step 2):** voice in the browser: a local Python service with faster-whisper (small.en on the Apple GPU) and
  Piper, speech detection and barge-in in the browser, audio passed through ResolveDesk and never stored.
- **Next:** cut the read-back latency (3 to 6 s with llama3.2:3b) with a smaller or kept-warm model and spoken filler.
- **Then:** the staff Calls page with live transcripts and take over; evaluation with scripted and red-team calls; a real
  phone number through Asterisk.

### Playbooks: learning from experience (in progress)

Design doc: "ResolveDesk design: Playbooks, an AI specialist that learns from experience". The AI specialist builds
experience the way a person does, so repeat issues stop costing a full research pipeline.

- **Done (steps 1 and 2):** the experience log with verdicts (confirmed, held, reopened, learned from a colleague);
  consolidation into playbooks with model-written steps; trust levels (Learning, Assisted, Reflex) with optional Reflex
  approval, off by default; unlearning on change events, repeated failures and disuse; shadow-mode recognition with
  gut-checks, recorded on every run; and a Playbooks page. See "Playbooks" in the README.
- **Done (step 3):** an Assisted match searches without query rewriting, plans from the playbook's steps and skips
  research loops; a plan that still scores below the automatic level falls back to research without the hint. Each
  run counts its model calls, and the Playbooks page shows runs solved with a playbook and how they turned out.
- **Done (step 4):** Reflex applies the playbook's learned actions and steps with no search, planning or critic;
  10% of Reflex runs are spot-checked against the full pipeline, and a disagreement holds the playbook at Assisted
  until a person approves it again.
- **Done:** staff can edit a playbook's steps, who does each one, and its actions; consolidation keeps a person's
  version until it is reset. This fixes small-model labels that sent requester steps to a staff work note.
- **Next (step 5):** evaluation metrics (fast-path rate, model calls per ticket, wrong-recognition rate, quality
  parity), a playbooks ablation, and a learning-curve replay.

This also covers most of the resolution feedback loop above: lessons carry each fix's sources and verdict.

### Evaluation harness (done)

Implemented in `com.resolvedesk.eval`. See "Evaluation harness" in the README. Not done yet: evaluating against your own
tickets (it uses the sample corpus only), and a UI page.

Build a golden set of tickets, each with the sources a correct answer should use, and measure the pipeline against it.

- Retrieval metrics: recall@k, MRR and nDCG for incidents and articles separately.
- Answer metrics: faithfulness (are all citations real and relevant?), step coverage, and LLM-as-judge correctness.
- Ablations: run each stage on and off (rewrite, expansion, rerank, recency, compression, article priority) to see
  what each one is worth.
- Run it as a Maven test profile and as an API endpoint that returns a report.
- Needed before tuning thresholds or switching rerankers. Without it, those changes are guesswork.

## 2. Smarter recency

### Change-aware decay (done)

Implemented: `ChangeEvent`, `ChangeService`, the Changes page, and the "changes" ablation. See "Change events" in the
README. Location scoping and terms are supported; stale articles are listed for review but not auto-drafted yet.

Time decay stands in for "the environment changed". Model the changes directly.

- New record type, the change event: date, product, location, description. Examples: "VPN client replaced
  2026-03-01", "New leave policy effective 2026-07-01".
- Incidents resolved before a matching change (same product, and the same location or a global change) get a
  strong extra decay. Unrelated incidents keep the normal half-life.
- Articles whose `updatedAt` is before a matching change are flagged for review (see section 5).
- Fixes the case a half-life can't handle: a three-week-old fix that a change made obsolete yesterday.

### Version-scoped fixes

- Incidents and articles record the product version they apply to.
- Metadata scoring prefers fixes that match the requester's version, and labels the others "for version X".

## 3. Corrective and agentic RAG

### Retrieval grading with retry

- When coverage is weak (low best relevance, or no article coverage), have the LLM grade the retrieved results.
- If they're poor, rewrite the query differently and search again, for example by broadening the category, dropping
  the product filter or using the expansion terms as primary queries.
- Cap it at one or two retries, and show each attempt in the trace.

### Clarifying questions

- When a ticket is too vague ("laptop not working") and the top candidates disagree, ask one targeted question
  instead of guessing.
- Derive the question from what separates the top candidates, for example "Does it power on?".
- The answer is appended to the ticket description, and retrieval runs again.

### Conversational follow-up

- A chat thread on each ticket. For example: "Step 3 failed with error 0x80…".
- Each turn re-runs retrieval using the ticket plus the conversation so far, and excludes fixes already tried.

## 4. Service desk intelligence

### Auto-triage

- Predict category, assignment group, priority and product from the short description and description.
- Use a nearest-neighbour vote over the top past incidents, which retrieval already returns, weighted by relevance
  and recency.
- Pre-fill the new-ticket form and show a confidence score. The agent can override it.

### Spike and major-incident detection

- Cluster open tickets in a sliding window, for example one hour, using embeddings.
- When a cluster passes a threshold, for example eight "VPN won't connect" tickets, raise a problem record, link the
  tickets to it and show employees a banner.
- When the problem is resolved, offer to resolve the linked tickets with its fix.

### Self-service deflection

- Before an employee submits a ticket, show "try these steps first" from published articles only.
- Track how many submissions this prevents: steps shown, "this fixed it" clicks, and tickets submitted anyway.

## 5. Knowledge base health

### Stale-article detection

- If incidents resolved after an article's publish date keep using a different fix than the article, flag the
  article for review.
- Compare fixes with the duplicate-fix similarity that context compression already uses.
- Optionally draft the updated article from those newer incidents with the existing draft flow.

### Gap dashboard

- Cluster tickets that had no article coverage into topics.
- Rank the topics by volume and recency, and give each one a "Draft article" button.
- This extends the current flow, which drafts from one ticket at a time.

## 6. Trust and safety

Especially important for HR cases.

### Permission-aware retrieval (done)

Implemented: `Ticket.Access`, `Viewer` (a Lucene filter and the same rule in code), `AccessPolicy` rules on the Privacy
page, per-ticket access for staff, and an `access.leak` metric. Articles have no access levels yet; they are curated
and published for everyone.

- HR cases about pay, disciplinary issues or medical leave must not reach the context of other employees or IT
  agents.
- Add access-control fields at index time (visibility: public, group, restricted; allowed groups).
- Filter by the viewer's role in the Lucene query, before retrieval. Filtering after retrieval is not enough.
- Needs authentication and roles, which the app doesn't have yet.

### PII redaction (done)

Implemented in `com.resolvedesk.privacy.PiiRedactor` with a Privacy page: built-in detectors, admin rules, an
allow-list and a test bench. Text is masked as it leaves search rather than at index time, because the incident index
is also the ticket store and the ticket must keep the original.

- Detect names, employee IDs, phone numbers, emails and salary figures.
- Mask them before indexing and before any text reaches the LLM, and keep the originals only on the ticket itself.

## 7. Retrieval quality

- **Exact-match lane.** Add a third retriever for error codes, KB numbers, hostnames and IP addresses, which BM25
  tokenisation and embeddings both handle poorly. Fuse it with RRF like the other two.
- **BGE reranker comparison.** Compare `bge-reranker-base` and `bge-reranker-v2-m3` with the current ms-marco
  MiniLM, using the evaluation harness. Coverage, supersede and context thresholds are tuned for ms-marco scores and
  need retuning after a switch.
- **Attachment understanding.** OCR on screenshots and parsing of pasted logs, so the error text itself becomes
  searchable.
- **Semantic cache.** Reuse answers for near-identical tickets during spikes, keyed by embedding similarity, and
  clear entries when a cited source changes.

## Recommended order

1. **Evaluation harness.** It's needed to measure everything else.
2. **Resolution feedback loop.** The system starts learning from outcomes, and it's cheap because the resolve flow
   already exists.
3. **Change-aware recency.** The most distinctive improvement to the core requirement: newer fixes beat older ones.

For an HR audience, move **permission-aware retrieval** near the top. It's the first question people will ask.
