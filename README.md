# ResolveDesk

![ResolveDesk architecture: intake, AI specialist, advanced RAG pipeline, policy gate and outcomes](docs/images/resolvedesk-architecture.png)

An AI service desk for IT, HR and customer service tickets that runs entirely on your laptop. An **AI specialist** picks up each new ticket. It triages the ticket, searches knowledge articles and recently resolved incidents with an advanced RAG pipeline (query rewriting and expansion, hybrid search, reranking and recency ranking), plans a fix, and scores its own confidence. It then fixes what it safely can, such as unlocking an account, and hands the rest to the right support group with its notes.

ResolveDesk also searches and answers questions across your own documents: text, Markdown, PDF, Word, HTML, RTF, ODT and PowerPoint. One jar contains the backend and the Angular UI, and the only other thing it needs is Ollama.

## Quick start

Requires Java 17 or newer and [Ollama](https://ollama.com) running locally.

```bash
ollama pull nomic-embed-text            # embeddings
mvn package -DskipTests                 # builds target/resolvedesk.jar (fetches its own Node for the UI)
./resolvedesk.sh start
```

Open <http://localhost:8484> and sign in. The demo company, Acme Corp, has employees, support staff and an IT admin, and everyone shares the password `acme123` (change it with `--resolvedesk.demo-password=...`). The sign-in page lists the accounts. Sign in as **priya.raman** (IT admin) for everything below.

1. **Library:** add a folder and click **Scan for changes**.
2. **Settings > Reranking:** click **Download model**. This fetches the reranker from Hugging Face once, and it is the only time the app uses the internet.
3. **Search:** use **Ask** for a cited answer, or **Search** for ranked passages.

By default, the index, settings, models and logs live in `~/.resolvedesk`.

## Running it in the background

```bash
./resolvedesk.sh start            # starts it and waits until it's ready
./resolvedesk.sh status           # process, Ollama, index and ingest state
./resolvedesk.sh logs             # last 100 lines
./resolvedesk.sh logs -f          # follow the log (Ctrl+C to exit)
./resolvedesk.sh stop             # saves ingest progress, then exits
./resolvedesk.sh restart
```

Set `RESOLVEDESK_PORT`, `RESOLVEDESK_DATA_DIR` or `JAVA_OPTS` to change the port, data folder or JVM options, for example `RESOLVEDESK_PORT=9000 JAVA_OPTS=-Xmx12g ./resolvedesk.sh start`.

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

**For the requester**, a ticket page has the actions at the top: **Reopen ticket** once it's resolved or closed, **Attach files**, and **Close ticket**, which closes it with a reason when they no longer need help. A ticket closed this way has no resolution, so it never becomes a searchable past incident. Requesters can comment on any ticket that isn't closed. A comment asking for an update ("any news?", "status?") gets an automatic status reply. Attachments (logs, screenshots, documents) are up to 10 MB each, 25 per ticket. They are stored under random ids outside the search index and are always served as downloads, only to people who can see the ticket. The last lines of a text log are passed to the AI specialist as context. Email arrives in the **Inbox**: subjects on the left, the open message on the right, with an unread count in the sidebar.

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
7. **Change awareness.** Age is only a guess at whether a fix still works. A **change event** says it outright: "Cisco AnyConnect retired, GlobalProtect replaces it, 2026-03-01". An incident resolved before a change that applies to it keeps only a tenth of its score (Settings > Incident search > Change penalty), however recent it is. In the prompt it's labeled OUTDATED with the change's name, and a current source supersedes it. Articles last updated before a change are flagged for review, not demoted. See [Change events](#change-events).
8. **Context compression.** Each incident sends only its problem and resolution, not the description. Then four more steps run:
   - Incidents older than a year are labeled MAY BE OUTDATED, and newer ones are labeled current.
   - When a current incident is clearly relevant, outdated ones are left out as superseded.
   - Incidents with nearly the same fix are merged into one entry.
   - Work-log chatter ("Called user, no answer") is removed, and long notes are cut down to their relevant sentences. Numbered steps are always kept.
9. **Generation.** The model writes cited steps. Any cited number that wasn't retrieved is flagged in the UI, and **Show context sent to the model** shows exactly what the model received.

Answer quality depends mostly on the answer model. With `llama3.2:3b`, the context is right but answers vary from run to run, and the model sometimes adds generic steps. A 7–8B model, set under Settings > Answer generation, follows the context much more closely.

Each suggestion shows the queries and expansion terms that were searched, and how long each stage took. For every incident it shows its relevance, metadata match, recency and final score, whether it moved, and whether it was merged or superseded. When an agent resolves a ticket, it becomes a past incident for future tickets. All of this is tunable under Settings > Incident search.

API: `POST /api/tickets/suggest` (streamed steps, the same format as `/api/ask`), `POST /api/tickets/similar` (ranked incidents only), `POST /api/tickets`, `POST /api/tickets/{number}/resolve`, `POST /api/tickets/import`. Tickets are stored in their own Lucene index under `incidents/` in the data folder, separate from the document library.

## Directory: groups, users and roles

**Directory** (staff) has two lists. **Groups** shows each assignment group with its type (IT, HR, customer service), manager, members, the roles it grants and its open tickets; a group's record lists its members (the AI specialist first, as first assignee), its manager, and what its roles allow. **Users** lists everyone with their employee ID, title, department, location, roles and account status, with search and filters; a user's record shows their profile, manager and direct reports, their groups (member, manager or both), their network account (with lock and unlock for demos), and each role with where it comes from: **Everyone** (Employee), **Inherited from group …** (Agent, from each support group they're in), **Included in Admin**, or **Assigned directly** (Admin). Effective roles combine the role assigned directly with the roles granted by the person's groups, so adding someone to a support group makes them an Agent and removing them takes it away.

**Managing users and groups** (admins). **New user** and **New group** are on the Directory lists; the records have **Edit** and **Delete**, and users also have **Deactivate**. Users are added to groups from either side: **Add to groups** on the user's record or **Add members** on the group's. Both open a picker: type part of a name, employee ID, title or email, tick several results, and add them together. People search runs on the server and shows the first 20 matches, so it works for a large company; anyone already in the group is shown greyed out. **Remove** is on each row. The **Manager** field on the user and group forms is a search box too: type a name or employee ID, then pick with the mouse or the arrow keys and Enter; **Clear** removes the manager.
- A new user gets the next employee ID, and a username and email made from their name (first.last, numbered if taken). The username and email don't change when the user is edited.
- **Deactivate** is the usual way to offboard: the user is signed out, can't sign in, drops out of groups and assignment lists, and keeps their history. **Delete** removes them for good, after a confirmation that says what happens: their reports move to their manager, and their PIN and photo are deleted. Delete is refused while they have open tickets assigned or manage a group.
- A group's name is fixed once created, since tickets refer to groups by name. A group that routing sends tickets to, or that has open tickets, can't be deleted.
- There's always at least one active admin: a change that would leave none is refused, and admins can't deactivate or delete themselves.
- Deleting a user or group, or removing a member, asks for confirmation first, and the dialog says what will change (for example, losing the Agent role).

The bundled `org/company.json` seeds an editable copy at `~/.resolvedesk/org/directory.json` on first start; changes are saved there. API: `GET /api/org`, `GET /api/org/groups/{name}`, `GET /api/org/people/{id}`; admins only: `POST /api/org/people`, `PUT|DELETE /api/org/people/{id}`, `POST /api/org/people/{id}/active`, `POST /api/org/groups`, `PUT|DELETE /api/org/groups/{name}`, `POST|DELETE /api/org/groups/{name}/members/{id}`; staff: `GET /api/org/people/search?q=&group=&limit=`.

The name and photo at the bottom of the sidebar open **My account**.

## My account and profile photos

**My account** shows the employee's profile (employee ID, name, job title, department, location, email), their simulated network account, and their phone PIN for Call IT. They can upload a profile photo, shown there and in the sidebar. Only real PNG or JPEG images up to 2 MB are accepted, checked by their bytes and by decoding them; the browser crops the photo to a square first, and the server re-encodes it as a 256-pixel JPEG, which removes location and other metadata. Photos are stored in `avatars/` in the data folder. A new data folder starts with photos for the sample employees, bundled in `src/main/resources/org/avatars/` (portraits from [Unsplash](https://unsplash.com), free to use under the Unsplash License); people can replace or remove theirs, and a removed photo stays removed. API: `POST|DELETE /api/me/avatar`, `GET /api/people/{id}/avatar`.

## Call IT: a call line answered by the AI

Employees can call the service desk from **Call IT** in the sidebar and talk to the AI through their microphone and speaker, or type. Speech is handled on this machine by a small Python voice service: faster-whisper (small.en, on the Apple GPU) turns speech into text in about 0.4 s, and Piper speaks a reply in about 0.3 s. Audio is never stored.

**Set up voice once** (needs ffmpeg: `brew install ffmpeg`):

```
python3 -m venv voice/.venv
voice/.venv/bin/pip install -r voice/requirements.txt
voice/.venv/bin/python -m piper.download_voices en_US-lessac-medium --data-dir voice/models
mkdir -p voice/models/kokoro && for f in kokoro-v1.0.onnx voices-v1.0.bin; do
  curl -L -o voice/models/kokoro/$f https://github.com/thewh1teagle/kokoro-onnx/releases/download/model-files-v1.0/$f; done
```

Kokoro (about 350 MB) gives the natural voices; without it only the Piper voice is offered.

`./resolvedesk.sh start` then starts the voice service too (127.0.0.1:8485 only); `voice/voice.sh start|stop|status` runs it alone. Whisper downloads its model (about 480 MB) on first start. Without the voice service, Call IT works by typing. The browser detects when you start and stop talking, sends each utterance through ResolveDesk to the voice service, and plays each reply; talking over the assistant stops it. Use headphones if it hears itself. The design is in the Claude Docs design doc "ResolveDesk design: Call IT, a voice channel answered by the AI specialist".

- **Verification.** A portal caller is verified by their sign-in. **Simulate a phone line** makes the caller give their employee ID and type a PIN on the keypad, as a real phone line will. Employees set the PIN on **My account**; it's stored only as a PBKDF2 hash, and weak PINs (1234, 0000, digits of the employee ID) are refused. Three wrong PINs in a row lock phone verification for 30 minutes and email the employee. Two failures in one call, or too many attempts from one caller in an hour, pass the call to a person. A wrong employee ID and a wrong PIN sound the same.
- **The conversation.** A fixed state machine owns the stages (identify, PIN, problem, confirm, work, steps check, anything else), so nothing a caller says skips verification. The model only reads the problem back and asks up to two clarifying questions; everything about identity or an account uses fixed wording.
- **On the call.** Once the caller confirms the problem, the AI files a ticket in their name and runs the AI specialist while they wait. It reads out what it fixed (for example an unlock and a reset link), the steps to try, or its question, and records the caller's answers on the ticket. Every account change made on a call is confirmed by email ("If this wasn't you, contact IT").
- **Privacy.** Only the transcript is kept, never audio. PIN digits never enter it: keypad entries show as "[PIN entered on the keypad]", and digits spoken after "PIN" are removed. Transcripts are deleted after 90 days (Settings > Call IT).
- **Walking through steps.** When the fix is steps the caller does, the assistant reads one step at a time and waits: "done" or "next" moves on, "repeat" reads it again, "hold on" waits, "it's working" ends early, and "I'm stuck" asks what they see, notes it on the ticket and passes them to a person. A clear problem isn't read back; the assistant only checks its understanding when the problem stayed unclear, and asks again when speech-to-text wasn't confident. Phrases like "all done, thanks", "that's all" and "I'm good" end the call; replies no phrase covers are classified by the model.
- **Voices.** Settings > Call IT > Assistant voice offers Kokoro voices (US and UK English, female and male), with **Play sample**, a speaking speed, and the faster but more synthetic Piper voice. Replies are spoken sentence by sentence, so the first plays while the rest are made.
- **Voice assistant page** (admins, under AI specialist). Sets the assistant's name and voice (with a greeting preview and a sample), free-text **instructions** that guide the model's tone and clarifying questions, and the **script**: every line it says, with placeholders like `{firstName}` and `{ticket}`, blank for the built-in wording. **Tools** switch on or off fixing account problems on the call, filing tickets, step-by-step walk-throughs, and telling callers about their open tickets. **Behaviour** covers when to read the problem back (never, when unclear, always), clarifying questions, extra phrases that mean "get me a person", and topics to redirect (keywords and a reply, for example payroll → HR). What can't be configured away: verifying callers, passing them to a person, the policy gate, and the disclosure (`{disclosure}` must stay in both greetings).
- **Interaction records.** Every call gets a number like IMS0010012. Staff see them under **Interactions**: caller and how they were verified, channel, duration, outcome, the incidents opened on the call as related records with their live state, and the transcript. **Summarize** writes a short summary with the model; incident states come from the tickets, not the model. An incident opened on a call links back to its interaction.
- **Asking for a person**, sounding frustrated, failed verification, or steps that didn't help end the AI's part of the call. Live hand-over to staff comes with the staff Calls page.

API: `POST /api/calls` (`{"phone": true}` simulates a phone line), `GET /api/calls/{id}`, `POST /api/calls/{id}/say`, `POST /api/calls/{id}/audio` (recorded speech), `GET /api/calls/{id}/turns/{n}/speech`, `GET /api/calls/voice`, `POST /api/calls/{id}/keypad`, `POST /api/calls/{id}/hangup`, `GET /api/calls` (staff, `?ticket=` for one incident's calls), `GET /api/calls/{id}/related`, `POST /api/calls/{id}/summary`, `GET /api/calls/voices`, `GET /api/calls/voices/sample`, `GET|POST /api/me/pin`. Call records are in `calls/` and PIN hashes in `phone-pins.json` in the data folder.

## Change events

The **Changes** page records when a tool is replaced or a policy changes. Support staff can see the list, and the IT admin can edit it. Each change has a date it took effect, a title, an optional description, and a scope:

- **Product:** only incidents and articles for this product are affected.
- **Location:** blank means everywhere; otherwise only that location.
- **Terms:** optional. Only records that mention one of them are affected, for example "AnyConnect" or "ADP". Terms alone can span products.

A change needs a product or terms, so it can't mark everything as outdated. It applies to incidents resolved before its date, and each row shows how many incidents it affects. **Articles to review** lists published articles last updated before a change that applies to them.

**Load sample changes** adds 13 changes that match the sample tickets, such as AnyConnect → GlobalProtect, ADP → Workday and Duo → Okta Verify. Their dates shift with the sample, so each falls between the old fixes and the newer tickets. The Teams camera fix from 2025 has no change, so it keeps ranking by age alone.

API: `GET /api/changes` (with the number of incidents and articles each affects), `GET /api/changes/stale-articles`, `POST /api/changes` (`{"effectiveAt": "2026-03-01", "title": "...", "product": "VPN", "location": null, "terms": ["AnyConnect"]}`), `PUT/DELETE /api/changes/{id}`, `POST /api/changes/sample`. Changes are stored in `changes.json` in the data folder.

## Privacy: PII masking

Past incidents are shown to other people and sent to the AI, so personal data in them is masked first: `Called [PERSON] on [PHONE]` instead of a real name and number. Tickets keep the original, so the requester and the staff working the ticket still see what was written.

What is masked, and where:
- **Everything search returns:** incident and article text in similar-incident results, ticket suggestions, the AI specialist's context and plans, and the pipeline trace. Ranking still uses the original text, which never leaves search. The trace shows a "PII redaction" stage with counts.
- **Knowledge drafts,** which become articles everyone can read.
- **The AI specialist's replies to requesters.** The requester's own name, email and whatever they wrote in their ticket are kept; anyone else's details are masked.

The **Privacy** page (IT admin) controls it:
- **Built-in detectors**, each switchable:
  - emails and phone numbers (9 to 15 digits, so `ext. 4357` stays);
  - ID numbers (US SSN, Aadhaar, PAN, UK NI);
  - employee IDs (company format, `E1042` by default, and any number after "employee ID");
  - card numbers (Luhn-checked) and bank accounts (IBAN, or a number after "account" or "routing");
  - salary figures: an amount counts only when its sentence is about pay, so a $500 refund limit stays;
  - names: everyone in the directory, names after Mr/Ms/Dr, and two-word names after words like "called", "manager" or "customer".
- **Keep support staff names** (on by default): staff are work contacts, so "ask Grace Kim in Payroll" stays readable.
- **Your own rules:** a name, a regular expression (with a capture group, only the group is masked), an optional placeholder, and optional context words that limit the rule to sentences mentioning them, for example a badge rule `#?(\d{5})` only near "badge".
- **Never mask:** an allow-list of contact details that must survive in resolution steps, such as `servicedesk@acme.example` or `*@support.acme.example`. Phone entries match by digits, so spacing doesn't matter.
- **Test:** paste text and see what the settings on the page, saved or not, would mask and why.

Detection is rules, not a model: fast, predictable and testable, but it can miss a name that isn't in the directory and isn't introduced by a cue word. A test runs the detectors over the whole sample corpus and checks that they find exactly the seeded details and nothing else.

API (admin): `GET/PUT /api/privacy`, `POST /api/privacy/test` (`{"text": "...", "config": {...}}`).

## Restricted cases: permission-aware retrieval

Masking hides details; restriction hides the whole case. A sensitive HR ticket, such as medical leave, a harassment complaint or a salary dispute, is **restricted** the moment it's filed. Only its requester, its assignee and the support groups it's shared with can see it, in ticket lists, on its page, on the dashboard, in the approval queue, and in every search.

- **Filtered before retrieval.** Restricted tickets carry access fields in the Lucene index, and every search runs *as* someone: the employee for similar-incident lookups, the requester when the AI specialist works their ticket (so it can't learn from or paraphrase a case they couldn't open), staff for suggestions, and nobody (public tickets only) for knowledge drafts and triage votes. The filter is part of the Lucene query, so a hidden case is never retrieved, reranked or sent to a model. Filtering after retrieval would still let it shape the results.
- **Classified by rules,** under Privacy > Restricted cases. The defaults are medical and health (HR Operations and Benefits), conduct and grievances (HR Operations), and pay disputes and compensation (Payroll). Each rule has phrases matched as whole words, optional categories, and the groups to share with. New and changed tickets follow the rules at once; **Apply to existing tickets** reruns them over the rest.
- **People decide too.** Staff who can see a ticket can make it public or restrict it to chosen groups (**Who can see this?** on the ticket page). A person's choice is noted on the ticket and the rules never override it.
- **No automatic admin access.** The IT admin runs the system but isn't in HR's groups, so they don't see HR's restricted cases.
- **Routing follows access.** The AI specialist routes a restricted case only to a group that may see it.
- The sample data includes three restricted cases: HRC0010011 (medical leave), HRC0010012 (a harassment complaint) and HRC0010013 (a salary review).

API: `POST /api/tickets/{number}/access` (`{"restricted": true, "groups": ["HR Operations"]}`), `GET/PUT /api/privacy/access`, `POST /api/privacy/access/apply`.

## Playbooks: learning from experience

The AI specialist learns from resolved tickets instead of researching every repeat issue from scratch.

- **Lessons.** Every resolved ticket becomes a lesson: the PII-masked problem, the fix, its sources, and a verdict. A fix is *confirmed* when the requester says it worked, *held* when nobody reopens it within the hold window (7 days), and *failed* when it's reopened or the requester says the steps didn't help. When a person resolves a ticket the AI handed off, the AI learns from that colleague. Restricted tickets never become lessons. **Learn from past tickets** imports the existing history.
- **Playbooks.** Consolidation groups lessons about the same problem by their problem embeddings (cosine similarity of 0.75 or more, calibrated on the sample data with nomic-embed-text) and writes each group's title and steps with one model call. It runs after every 5 new lessons, or with **Consolidate now**.
- **Trust levels.** Learning (fewer than 3 fixes), Assisted (3 or more at 80%), Reflex (10 or more at 90%, at most 10% reopened). Reflex can require a person's approval: **Settings > Playbooks > Reflex needs approval**, off by default. Two failures in a row cost a level, and so do 90 days unused.
- **Unlearning.** Lessons from before a change event that applies to them stop counting. A playbook built on them is suspended until it's relearned from fixes after the change.
- **Recognition.** Each time the AI picks up a ticket, it matches the ticket's stored embedding against the playbooks of its category. That costs no model call. It then runs gut-checks: familiar enough, a clear winner over the next playbook, no words that point to a neighbouring playbook, and no earlier failure for this requester. The run records the path: Reflex, Assisted or the full pipeline. The Playbooks page shows how often the recognised playbook matched the fix that worked.
- **Assisted path.** When an Assisted playbook matches and every gut-check passes, the search runs without the model's query rewrite and adds the playbook's title as a query. The explorer gets the playbook's steps as a strong hint, and research loops are skipped. On the sample data that's 3 model calls instead of 4 to 10. If the critic still scores the plan below the automatic level, the playbook didn't fit: the run says so and researches as usual, without the hint. The policy gate runs either way. **Settings > Playbooks > Use playbooks** turns playbooks off, which leaves recognition in shadow mode: recorded only.
- **Reflex path.** A Reflex match skips search, planning and the critic: the playbook's actions and steps become the plan, with no model call after triage. Actions come only from the AI's own verified fixes (those run in at least half of them), and the policy gate still decides each one. A staff step that an action already does is left out. The playbook's record stands in for the critic's score, at the automatic level.
- **Spot checks.** A share of Reflex runs (10% by default, **Spot-check share**) then run the full pipeline without touching the ticket and compare: the same actions, a source in common, and at least 30% of step words shared. The extra model calls are counted separately from the run's own. A playbook whose spot check disagrees gets a work note on the ticket, a **Needs review** tag, and is held at Assisted until someone approves it again. A spot check where the full pipeline finds no confident plan is inconclusive and changes nothing.
- **Editing.** Staff can edit a playbook's title, summary, steps, who does each step, and its automated actions with **Edit steps** on the Playbooks page. A small model sometimes labels self-service steps as staff steps, which sends them to a work note instead of the requester; editing fixes that. After an edit, consolidation keeps updating the record but never rewrites the edited steps or actions. **Reset to learned steps** hands them back to the model. A step with personal details, such as a name or phone number, is refused, because playbooks are shown to every requester they match.

API: `GET /api/playbooks`, `GET /api/playbooks/{id}`, `POST /api/playbooks/consolidate`, `POST /api/playbooks/learn-history`, `PUT /api/playbooks/{id}`, `DELETE /api/playbooks/{id}/edit`, `POST|DELETE /api/playbooks/{id}/approve`, `POST /api/playbooks/{id}/retire`, `POST /api/playbooks/{id}/reinstate`, `DELETE /api/playbooks` (admin).

## Knowledge base

The **Knowledge** page holds the company's documented fixes for specific issues. Each article has a title, symptoms, an optional cause, numbered steps, keywords, and optionally a product, location and valid-to date. Articles move through **Draft → In review → Published → Retired**. **Search uses an article only while it is published, active and within its valid-to date.** The valid-to date is checked on every search, so an article expires without anyone touching it.

Each ticket is searched against both sources. Query rewriting and expansion run once. Articles and incidents then each get their own hybrid search and fusion, one reranker pass scores both, and they're listed separately. The prompt treats articles as the approved procedure and incidents as supporting detail. A relevant article also supersedes outdated incidents, so a 2022 fix can't contradict today's documented one. Articles age more slowly than incidents (half-life 365 days, weight 0.2), because someone maintains them.

**Article priority** (Settings > Knowledge base) decides what the model reads when a published article covers the issue. **Articles first**, the default, sends the article plus at most one supporting incident, which the prompt labels as extra detail only. **Articles only** sends just the article. **Balanced** sends incidents as usual. The incidents are still listed on the ticket either way, and any left out are tagged "Held back". Priority applies only when the covering article actually reaches the prompt, so the model is never left with neither.

**Undocumented issues.** When no published article reaches the coverage threshold (relevance 0.5 by default), the ticket page says so and offers **Draft knowledge article**. Resolved tickets also offer **Draft a knowledge article from this fix**. The model writes the draft from the ticket, its resolution if it has one, and the most relevant current incidents. Outdated and superseded incidents are left out. If the model is unavailable, the draft is assembled from the ticket instead. Drafts are saved in the Draft state and name their sources, so nothing reaches employees until an agent reviews and publishes them. Once published, the issue counts as documented on the next search.

To try it, click **Load sample articles** on the Knowledge page. Seven of the 12 sample articles are usable. The other five are deliberately not used: one is retired, one is in review, one is a draft, one has expired and one is inactive. That's why the VPN, payslip and refund tickets are covered while the Outlook, Wi-Fi and API rate-limit tickets are reported as undocumented.

API: `GET/POST /api/kb`, `GET/PUT /api/kb/{number}`, `POST /api/kb/{number}/state` (`{"state": "PUBLISHED"}`), `POST /api/kb/draft` (`{"ticketNumber": "INC0010081"}`), `POST /api/kb/import`. Articles live in their own Lucene index under `knowledge/`, so replacing the ticket data never touches them.

## AI specialist

New tickets are worked by an **AI specialist** before a person sees them. It is a team of agents run in a fixed order by a **resolver**:

1. **Triage.** Predicts category, sub-category and priority. Similar past incidents vote, then the model classifies against a fixed taxonomy and rates impact and urgency. A fixed impact × urgency matrix gives P1 to P4, and a ticket that says the person can't work is never low urgency. The new-ticket form shows the prediction while you type, and **Let AI decide** files under the predicted category.
2. **Routing.** The ticket goes to the support group that owns that kind of problem, for example Identity & Access for account problems or Payroll for payslips. **The AI specialist is a member of every group and is assigned first.**
3. **Explorer.** Runs the RAG search described above, then writes a plan as typed steps: **actions** the service desk can run, **requester** steps, and **staff** steps, each citing its sources.
4. **Critic.** Scores the plan from 1 to 5. Retrieval evidence sets a cap, and the model's own judgment can only lower it. Evidence includes article coverage, reranker relevance, agreement between incidents, superseded outdated fixes, citations, and whether the ticket says enough to act on. Without the reranker, coverage is only keyword overlap, so the cap is 4.
5. **Research loops.** While the score is below the automatic level, the critic names what's missing and suggests search queries. The explorer searches again with those queries added, rewrites the plan, and the critic scores it again. This repeats up to **3 times** by default (Settings > AI specialist > Research loops, 0 to 5), stops early when there's nothing new to search for, and keeps the best attempt. A ticket that's simply too vague skips research and gets a clarifying question.
6. **Policy gate and remediation.** Each action is checked separately from the critic:
   - the action is allowed in Settings;
   - the requester is signed in, and actions only ever target **their own** account (the action takes no parameters, so ticket text can't redirect it);
   - the account is enabled and in the right state, for example actually locked;
   - reset links are rate-limited;
   - the ticket asks for it and doesn't name another employee;
   - the score is high enough.

   Passing actions run and are then **verified** by a separate read. Otherwise they wait for a support person to **approve** or **reject** them.
7. **Outcome.**
   - Verified actions → the ticket is resolved, and the requester gets a comment and an email.
   - A confident plan of requester steps → the steps are sent, and the requester confirms whether they worked.
   - A vague ticket → one clarifying question; the AI runs again when the requester replies.
   - Otherwise → **hand-off** to the least busy person in the same group, with a staff-only work note: the AI's problem interpretation, triage, critic score and reasons, actions tried, the unverified plan and its sources.

   Reopening an AI-resolved ticket sends it to a person.

The demo actions are **Unlock network account** and **Send password reset link**, against a simulated directory. Network accounts are separate from the portal sign-in, so a locked-out employee can still file a ticket. Reset links go only to the registered work address, work once, and expire. **Resolution notes contain no names or addresses**, because resolved tickets become searchable past incidents.

**Execution trace.** Support staff get an **Execution trace** tab on every ticket the AI specialist worked. It shows every step in order, with what went in and what came out:
- **Model calls** (triage, query rewriting, explorer, critic, research suggestions): the exact system prompt, prompt and raw reply, with model, size and timing.
- **RAG searches**: the input; the ticket, rewritten and research queries; expansion terms; each pipeline stage with result counts and timings; every article and incident with its BM25 rank, vector rank, rerank score, relevance, recency and final score; why each was used or left out (superseded, same fix, held back); and the exact context sent to the model.
- **Decisions and actions**: triage, routing, the critic's verdict and evidence, each research loop, every policy check, action results and verification, comments, work notes and the outcome.

Each run has its own trace, approvals are added to the run they belong to, and each run's trace can be downloaded as JSON. Traces are stored in `agent-trace/` in the data folder. Employees can't see them: `/api/agent/...` is staff-only.

**Tickets have two kinds of journal entry:**
- **Comments** are visible to the requester: questions, steps, resolutions and replies.
- **Work notes** are visible to support staff only.

**Roles:**
- **Employees** see only their own tickets, comments, network account and simulated inbox.
- **Support staff** see every ticket, work notes, the AI's full reasoning, the approval controls, the dashboard and the directory.
- **The IT admin** can also change settings, import data, and use document search.

**Try it:**
1. As priya.raman, load the sample tickets and articles.
2. On **Directory**, click **Simulate lockout** for Oliver Brown.
3. Sign in as **oliver.brown** and file "Locked out after too many password attempts".
4. Watch the AI specialist panel on the ticket.
5. Open **Inbox** to find the reset link.
6. Sign back in as priya.raman and open the **Dashboard**: new, in-progress and resolved counts, opened vs resolved per day, open tickets by category and priority, and the AI specialist's outcomes and critic scores.

On llama3.2:3b a run takes 15 to 30 seconds, plus about 15 seconds for each research loop. **Install the reranker** (Settings > Reranking): without it, relevance isn't calibrated, and the critic caps its confidence accordingly.

## Evaluation harness

The evaluation harness measures the ticket pipeline against a **golden set**: 27 new tickets worded differently from the sample data, in [eval/golden-set.json](src/main/resources/eval/golden-set.json). Each one lists the sources a correct answer should use (grade 2 for the current fix, grade 1 for a related one), the outdated fixes it should avoid, phrases a correct answer contains, phrases from outdated fixes it must not contain, and a reference fix in a senior agent's words. Three of the tickets have no public fix, so the right answer is to hand them to a person. A third of the tickets leave the product blank, as real ones often do.

Each run builds a **sandbox**: the sample tickets, articles and change events indexed in a temporary folder, using your current settings, Ollama models and reranker. Your own tickets, articles and settings are never read or changed, and every run sees the same corpus.

| Group | Metrics |
| --- | --- |
| Retrieval, incidents | hit@1, recall@5, MRR, graded nDCG@5, **currentFirst** (the current fix ranks above every outdated one), stale@5 (share of the top 5 that is outdated) |
| Retrieval, articles | recall@3, MRR, nDCG@3, and unusableLeak (a draft, retired, inactive or expired article was retrieved, which must never happen) |
| Coverage | Whether "documented" or "undocumented" was judged correctly |
| Context | Recall (current fixes that reached the prompt), precision, whether an outdated source reached it, and its size |
| Answers | Citation validity (cited numbers that were retrieved), citation relevance, cites an outdated source, step coverage, forbidden outdated steps, correct hand-off, and an LLM-as-judge grade from 1 to 5 |
| Access | Leak: a restricted sample case reached the results, prompt or answer for an ordinary employee. Every golden ticket is searched as one. Must be 0 |
| Privacy | Leak: any of the personal details seeded into the sample tickets came out of search, reached the prompt, or appeared in an answer. Must be 0 |

**Ablations** switch one stage at a time the other way from your settings and show each metric's change from the baseline. The stages are rewriting, expansion, reranking, recency, change awareness, permission-aware retrieval, PII masking, metadata matching, compression, superseding outdated incidents, and article priority. The sandbox loads the sample change events too. Each ticket is rewritten once per run and the rewrites are reused by every variant, so a change comes only from the stage that was switched. Answers are generated for the baseline only, unless you pass `answerAblations`.

Run it from Maven (it needs Ollama, and takes a few minutes with answers):

```bash
mvn test -Peval -DskipFrontend                              # full run; report in target/eval/report.md and report.json
mvn test -Peval -DskipFrontend -Deval.answers=false         # retrieval and context only, much faster
mvn test -Peval -DskipFrontend -Deval.judgeModel=qwen2.5:14b -Deval.cases=vpn-home,printer-jobs
mvn test -Peval -DskipFrontend -Deval.min.incidents.ndcg@5=0.8 -Deval.max.context.outdated=0   # fail the build on a regression
```

It reads settings and the reranker model from `~/.resolvedesk`, or from `-Deval.dataDir`. The normal `mvn test` doesn't run it.

Or run it through the API (IT admin only). A run happens in the background, one at a time, and its report is saved under `eval/` in the data folder:

```bash
POST   /api/eval                     # {"ablations": true, "answers": true, "judge": true, "judgeModel": "", "caseIds": [], "kIncidents": 5, "kArticles": 3}
GET    /api/eval                     # progress, and the latest report's summary
DELETE /api/eval                     # cancel the run
GET    /api/eval/reports/latest      # full JSON report: every case, with ranked sources, context, answer and judge reason
GET    /api/eval/reports/latest.md   # the same as Markdown
GET    /api/eval/golden-set
```

Run it before tuning thresholds or switching rerankers, and compare reports. Two cautions. If the judge is the answer model, it tends to grade its own answers generously, so pass a larger `judgeModel` for a stricter grade. And without the downloaded reranker, coverage is judged on keyword overlap, so it reports almost every ticket as documented; the report warns about this.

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
| AI specialist | On/off, auto pickup, score thresholds, research loops, questions, per-action Automatic / Needs approval / Off, reset link limits, model | Next ticket |

Each search result shows its BM25 rank, vector rank and rerank score, and a timing strip shows each pipeline stage, so you can see what a setting changed.

When index settings change, search keeps using the existing index, with the embedding model it was built with, and scanning is blocked until you reindex or revert. This stops old and new vectors from being mixed.

## Good to know

- **Scanned PDFs need OCR first.** They contain no extractable text, so they appear in the Library as “No text”.
- **Answer quality depends on the model.** Installed small models are usable, but a larger one gives noticeably better answers. Choose it under Settings > Answer generation.
- **Document text could try to steer the model.** A prompt tells the model to ignore instructions inside documents, but no prompt fully prevents this. Be careful with answers drawn from documents you don't trust. The browser policy stops an answer from sending data elsewhere through remote images or scripts.
- **Questions are single-turn.** Each question is answered on its own, without memory of earlier ones.
- **New and changed files are picked up by a scan.** Folders are not watched continuously.

## Privacy and security

- The server listens on `127.0.0.1` only. Sign-in is a demo: one shared password, in-memory sessions (a restart signs everyone out), an HttpOnly SameSite=Strict cookie, and a one-minute lockout after 5 failed attempts. It is not production authentication.
- It rejects requests with a foreign `Host` or `Origin` header, which blocks DNS rebinding and cross-site requests from other web pages.
- Indexed HTML is served in a sandbox, so its scripts can't reach the API.
- DJL's tokenizer library has built-in telemetry, which this app turns off in code.
- After the reranker download, the app only talks to the Ollama URL in Settings, which is localhost by default.

## Development

```bash
mvn test                            # backend tests
mvn test -Peval -DskipFrontend      # golden-set evaluation against Ollama (see Evaluation harness)
mvn package -DskipFrontend          # backend only
cd frontend && npm install && npm start   # UI dev server on :4200, proxied to a running backend
```
