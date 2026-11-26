# RAG Search

Search and ask questions across your own documents, entirely on your laptop. It handles text, Markdown, PDF, Word, HTML, RTF, ODT and PowerPoint files. One jar contains the backend and the Angular UI, and the only other thing it needs is Ollama.

## Quick start

Requires Java 17 or newer and [Ollama](https://ollama.com) running locally.

```bash
ollama pull nomic-embed-text            # embeddings
mvn package -DskipTests                 # builds target/ragsearch.jar (fetches its own Node for the UI)
./ragsearch.sh start
```

Open <http://localhost:8484>, then:

1. **Library:** add a folder and click **Scan for changes**.
2. **Settings > Reranking:** click **Download model**. This fetches the reranker from Hugging Face once, and it is the only time the app uses the internet.
3. **Search:** use **Ask** for a cited answer, or **Search** for ranked passages.

By default, the index, settings, models and logs live in `~/.ragsearch`.

## Running it in the background

```bash
./ragsearch.sh start            # starts it and waits until it's ready
./ragsearch.sh status           # process, Ollama, index and ingest state
./ragsearch.sh logs             # last 100 lines
./ragsearch.sh logs -f          # follow the log (Ctrl+C to exit)
./ragsearch.sh stop             # saves ingest progress, then exits
./ragsearch.sh restart
```

Set `RAGSEARCH_PORT`, `RAGSEARCH_DATA_DIR` or `JAVA_OPTS` to change the port, data folder or JVM options, for example `RAGSEARCH_PORT=9000 JAVA_OPTS=-Xmx12g ./ragsearch.sh start`.

## How it works

```
Files ─ Apache Tika ─ chunker ─ Ollama embeddings ─┐
                                                   ▼
                              Lucene index (BM25 text + HNSW vectors + file records)
                                                   │
Query ─┬─ BM25 ──────────┐                         │
       └─ vector search ─┴─ fusion ─ cross-encoder rerank ─ MMR ─ prompt ─ Ollama ─ streamed, cited answer
```

| Part | Component | License |
| --- | --- | --- |
| Server | Spring Boot 4 | Apache 2.0 |
| Keyword and vector search | Apache Lucene 9.12 | Apache 2.0 |
| Document parsing | Apache Tika 3 | Apache 2.0 |
| Reranking | ONNX Runtime, DJL tokenizers | MIT, Apache 2.0 |
| Embeddings and answers | Ollama | MIT |
| UI | Angular 22, marked | MIT |

There is no separate database. A file's chunks and its record are written in one atomic Lucene update, so a crash can't leave a file half-indexed. Lucene 9.12 is used because Lucene 10 needs Java 21.

## Service desk and similar-incident search

The **Service desk** page is a simple ticketing system for IT, HR and customer service (CSM). When someone files a ticket, the app searches past resolved incidents for the same problem and writes resolution steps from them. Each step cites the incident it came from. Recently resolved incidents rank higher, because an old fix may describe tools or policies that have since changed.

To try it, open **Service desk** and click **Load sample tickets**. The sample covers 2021 to 2026, and in it newer fixes replace older ones: AnyConnect is replaced by GlobalProtect, the print server by PaperCut, ADP by Workday, and Duo by Okta Verify. The loader shifts the dates so the newest ticket is always two days old. You can also import your own JSON or CSV export. Columns are matched loosely, so ServiceNow names like `short_description`, `close_notes` and `resolved_at` work.

```
Ticket ─ rewriting + expansion (one LLM call) ─┬─ query 1 ─┬─ BM25 (+ expansion terms) ─┐
         metadata filter (category, age, …) ───┼─ query 2 ─┤                            ├─ RRF ─ rerank ─ metadata + recency
                                               └─ ticket  ─┴─ vector ───────────────────┘        │
                              cited steps ─ LLM ─ context compression (supersede, merge, trim) ──┘
```

This follows the advanced RAG pipeline: query rewriting, expansion, hybrid search, metadata filtering, multi-query retrieval, reranking, context compression and generation. Recency ranking is added on top.

1. **Query rewriting and expansion.** A single LLM call does both. It writes a few alternative queries (the symptom, the terms an agent would use, and plain words), and it lists related terms such as "pay stub" and "pay statement" for "payslip". The ticket text is always searched too, so a failed call only costs recall.
2. **Metadata filtering.** Only resolved tickets with resolution notes are searched, by default only in the same category and optionally within a maximum age. Product, location and assignment group either boost matches (the default: a mismatch keeps 70% of its score, and an unknown value counts as half a match) or filter to exact matches.
3. **Multi-query hybrid retrieval.** Every query runs as BM25 keyword search, with the expansion terms added as low-weight phrases, and as vector search.
4. **Fusion.** Reciprocal rank fusion merges all the lists. An incident found by several queries and both retrievers rises to the top.
5. **Reranking.** The cross-encoder from Settings > Reranking scores the ticket against each candidate's problem and resolution, from 0 to 1.
6. **Metadata and recency.** `score = relevance × metadata factor × ((1 − w) + w × 0.5^(age / half-life))`. With the defaults (half-life 180 days, weight 0.5), a fix from today keeps all its relevance and a very old one keeps half. Every factor multiplies relevance, so a new but unrelated ticket can never outrank a real match.
7. **Context compression.** Each incident sends only its problem and resolution, not the description. Then four more steps run:
   - Incidents older than a year are labeled MAY BE OUTDATED, and newer ones are labeled current.
   - When a current incident is clearly relevant, outdated ones are left out as superseded.
   - Incidents with nearly the same fix are merged into one entry.
   - Work-log chatter ("Called user, no answer") is removed, and long notes are cut down to their relevant sentences. Numbered steps are always kept.
8. **Generation.** The model writes cited steps. Any cited number that wasn't retrieved is flagged in the UI, and **Show context sent to the model** shows exactly what the model received.

Answer quality depends mostly on the answer model. With `llama3.2:3b`, the context is right but answers vary from run to run, and the model sometimes adds generic steps. A 7–8B model, set under Settings > Answer generation, follows the context much more closely.

Each suggestion shows the queries and expansion terms that were searched, and how long each stage took. For every incident it shows its relevance, metadata match, recency and final score, whether it moved, and whether it was merged or superseded. When an agent resolves a ticket, it becomes a past incident for future tickets. All of this is tunable under Settings > Incident search.

API: `POST /api/tickets/suggest` (streamed steps, the same format as `/api/ask`), `POST /api/tickets/similar` (ranked incidents only), `POST /api/tickets`, `POST /api/tickets/{number}/resolve`, `POST /api/tickets/import`. Tickets are stored in their own Lucene index under `incidents/` in the data folder, separate from the document library.

## Knowledge base

The **Knowledge** page holds the company's documented fixes for specific issues. Each article has a title, symptoms, an optional cause, numbered steps, keywords, and optionally a product, location and valid-to date. Articles move through **Draft → In review → Published → Retired**. **Search uses an article only while it is published, active and within its valid-to date.** The valid-to date is checked on every search, so an article expires without anyone touching it.

Each ticket is searched against both sources. Query rewriting and expansion run once. Articles and incidents then each get their own hybrid search and fusion, one reranker pass scores both, and they're listed separately. The prompt treats articles as the approved procedure and incidents as supporting detail. A relevant article also supersedes outdated incidents, so a 2022 fix can't contradict today's documented one. Articles age more slowly than incidents (half-life 365 days, weight 0.2), because someone maintains them.

**Article priority** (Settings > Knowledge base) decides what the model reads when a published article covers the issue. **Articles first**, the default, sends the article plus at most one supporting incident, which the prompt labels as extra detail only. **Articles only** sends just the article. **Balanced** sends incidents as usual. The incidents are still listed on the ticket either way, and any left out are tagged "Held back". Priority applies only when the covering article actually reaches the prompt, so the model is never left with neither.

**Undocumented issues.** When no published article reaches the coverage threshold (relevance 0.5 by default), the ticket page says so and offers **Draft knowledge article**. Resolved tickets also offer **Draft a knowledge article from this fix**. The model writes the draft from the ticket, its resolution if it has one, and the most relevant current incidents. Outdated and superseded incidents are left out. If the model is unavailable, the draft is assembled from the ticket instead. Drafts are saved in the Draft state and name their sources, so nothing reaches employees until an agent reviews and publishes them. Once published, the issue counts as documented on the next search.

To try it, click **Load sample articles** on the Knowledge page. Seven of the 12 sample articles are usable. The other five are deliberately not used: one is retired, one is in review, one is a draft, one has expired and one is inactive. That's why the VPN, payslip and refund tickets are covered while the Outlook, Wi-Fi and API rate-limit tickets are reported as undocumented.

API: `GET/POST /api/kb`, `GET/PUT /api/kb/{number}`, `POST /api/kb/{number}/state` (`{"state": "PUBLISHED"}`), `POST /api/kb/draft` (`{"ticketNumber": "INC0010081"}`), `POST /api/kb/import`. Articles live in their own Lucene index under `knowledge/`, so replacing the ticket data never touches them.

## Configuration

Everything is on the Settings page, with an explanation beside each option, and is saved to `settings.json` in the data folder.

| Section | What you control | Applies |
| --- | --- | --- |
| Retrieval | Mode, candidate counts, HNSW breadth, RRF or weighted fusion, deduplication, per-file limits, MMR | Next query |
| Reranking | Model, candidates, score threshold, tokens, batch size, threads | Next query |
| Full-text search | Query syntax, AND/OR, BM25 k1 and b, field boosts, phrase boost and slop, typo tolerance, snippets | Next query |
| Answer generation | Model, context size and filtering, neighbor chunks, sampling, prompts | Next question |
| Embedding & chunking | Model, prefixes, strategy, size, overlap | Reindex |
| Text analysis | Language, stemming, stopwords | Reindex |
| Vector index | HNSW M and build breadth, quantization | Reindex |
| Ingestion | File types, exclusions, size limits, timeouts, parallelism, save interval | Next scan |

Each search result shows its BM25 rank, vector rank and rerank score, and a timing strip shows each pipeline stage, so you can see what a setting changed.

When index settings change, search keeps using the existing index, with the embedding model it was built with, and scanning is blocked until you reindex or revert. This stops old and new vectors from being mixed.

## Good to know

- **Scanned PDFs need OCR first.** They contain no extractable text, so they appear in the Library as “No text”.
- **Answer quality depends on the model.** Installed small models are usable, but a larger one gives noticeably better answers. Choose it under Settings > Answer generation.
- **Document text could try to steer the model.** A prompt tells the model to ignore instructions inside documents, but no prompt fully prevents this. Be careful with answers drawn from documents you don't trust. The browser policy stops an answer from sending data elsewhere through remote images or scripts.
- **Questions are single-turn.** Each question is answered on its own, without memory of earlier ones.
- **New and changed files are picked up by a scan.** Folders are not watched continuously.

## Privacy and security

- The server listens on `127.0.0.1` only, and has no login.
- It rejects requests with a foreign `Host` or `Origin` header, which blocks DNS rebinding and cross-site requests from other web pages.
- Indexed HTML is served in a sandbox, so its scripts can't reach the API.
- DJL's tokenizer library has built-in telemetry, which this app turns off in code.
- After the reranker download, the app only talks to the Ollama URL in Settings, which is localhost by default.

## Development

```bash
mvn test                            # backend tests
mvn package -DskipFrontend          # backend only
cd frontend && npm install && npm start   # UI dev server on :4200, proxied to a running backend
```
