export interface Field {
  path: string;
  label: string;
  help: string;
  type: 'number' | 'text' | 'textarea' | 'toggle' | 'select' | 'list' | 'model';
  min?: number;
  max?: number;
  step?: number;
  unit?: string;
  options?: { value: string; label: string }[];
  /** Adds a button that plays a sample of the chosen option. */
  preview?: 'voice';
  /** Hides the field unless this returns true, for options that only apply in some modes. */
  when?: (s: any) => boolean;
}

export interface Group {
  id: string;
  title: string;
  intro: string;
  reindex?: boolean;
  fields: Field[];
}

const n = (path: string, label: string, help: string, min: number, max: number, step = 1, unit?: string, when?: Field['when']): Field => ({
  path, label, help, type: 'number', min, max, step, unit, when,
});
const t = (path: string, label: string, help: string, when?: Field['when']): Field => ({ path, label, help, type: 'toggle', when });
const s = (path: string, label: string, help: string, options: [string, string][], when?: Field['when']): Field => ({
  path, label, help, type: 'select', options: options.map(([value, label]) => ({ value, label })), when,
});

export const GROUPS: Group[] = [
  {
    id: 'retrieval',
    title: 'Retrieval',
    intro: 'How candidates are found and merged. Changes apply to the next query.',
    fields: [
      s('retrieval.mode', 'Mode', 'Hybrid runs both retrievers and merges them, and suits most collections. Keyword is best for exact names and codes, vector for paraphrased questions.', [['HYBRID', 'Hybrid'], ['VECTOR', 'Vector only'], ['KEYWORD', 'Keyword only']]),
      n('retrieval.keywordTopK', 'Keyword candidates', 'How many BM25 results go into fusion.', 1, 2000),
      n('retrieval.vectorTopK', 'Vector candidates', 'How many vector results go into fusion.', 1, 2000),
      n('retrieval.vectorNumCandidates', 'HNSW search breadth', 'How widely the vector graph is explored. Higher finds true nearest neighbors more reliably but searches more slowly. Must be at least the vector candidates.', 1, 10000),
      n('retrieval.minVectorScore', 'Minimum vector score', 'Drops vector results below this normalized cosine score, from 0 to 1. 0 keeps everything.', 0, 1, 0.01),
      s('retrieval.fusion', 'Fusion method', 'RRF combines rank positions and needs no score tuning. Weighted combines min-max normalized scores and reacts more to how strong each match is.', [['RRF', 'Reciprocal rank fusion'], ['WEIGHTED', 'Weighted scores']]),
      n('retrieval.rrfK', 'RRF constant (k)', 'Higher values flatten the advantage of top ranks. 60 is the standard choice.', 1, 1000, 1, undefined, (c) => c.retrieval.fusion === 'RRF'),
      n('retrieval.keywordWeight', 'Keyword weight', 'Weight of the keyword results in fusion.', 0, 100, 0.1),
      n('retrieval.vectorWeight', 'Vector weight', 'Weight of the vector results in fusion.', 0, 100, 0.1),
      t('retrieval.dedupeChunks', 'Collapse identical chunks', 'Keeps one copy when the same text appears in several files.'),
      n('retrieval.maxPerFile', 'Max results per file', 'Stops one long document from filling every slot.', 1, 1000),
      t('retrieval.mmrEnabled', 'Diversify with MMR', 'Prefers passages that add something new over near-repeats of ones already picked.'),
      n('retrieval.mmrLambda', 'MMR relevance balance', '1 is pure relevance, 0 is pure variety.', 0, 1, 0.05, undefined, (c) => c.retrieval.mmrEnabled),
      n('retrieval.topK', 'Results to return', 'How many results the search shows.', 1, 200),
    ],
  },
  {
    id: 'incidents',
    title: 'Incident search',
    intro: 'How the service desk finds past resolved incidents for a ticket: query rewriting, hybrid search, reranking, then recency. Changes apply to the next ticket.',
    fields: [
      t('incidents.rewriteEnabled', 'Query rewriting', 'An LLM writes extra search queries for each ticket, which helps when employees describe a problem differently from the past incident. Adds a second or two per ticket.'),
      { path: 'incidents.rewriteModel', label: 'Rewrite model', help: 'An Ollama model for query rewriting. Leave blank to use the answer model. A small model like llama3.2:1b is fast enough.', type: 'text', when: (c) => c.incidents.rewriteEnabled },
      n('incidents.rewriteCount', 'Rewritten queries', 'How many extra queries to write. Each one runs its own keyword and vector search.', 1, 5, 1, undefined, (c) => c.incidents.rewriteEnabled),
      t('incidents.expansionEnabled', 'Query expansion', 'The same LLM call lists synonyms and related terms, like “pay stub” for “payslip”. They are added to keyword search at a low weight, so incidents that use other words still match.'),
      n('incidents.maxExpansionTerms', 'Expansion terms', 'The most related terms to add.', 1, 30, 1, undefined, (c) => c.incidents.expansionEnabled),
      n('incidents.expansionBoost', 'Expansion weight', 'Keyword weight of the expansion terms, relative to the ticket\'s own words. Keep it below 1 so the ticket\'s own words count most.', 0, 10, 0.05, undefined, (c) => c.incidents.expansionEnabled),
      n('incidents.keywordTopK', 'Keyword candidates', 'BM25 results per query.', 1, 1000),
      n('incidents.vectorTopK', 'Vector candidates', 'Vector results per query.', 1, 1000),
      n('incidents.rrfK', 'RRF constant (k)', 'Reciprocal rank fusion merges every query and retriever. Higher values flatten the advantage of top ranks.', 1, 1000),
      n('incidents.shortDescriptionBoost', 'Short description boost', 'Keyword weight of the short description.', 0, 100, 0.1),
      n('incidents.descriptionBoost', 'Description boost', 'Keyword weight of the full description.', 0, 100, 0.1),
      n('incidents.resolutionBoost', 'Resolution boost', 'Keyword weight of the resolution notes. Keep it low, since you match on the problem, not the fix.', 0, 100, 0.1),
      t('incidents.sameCategoryOnly', 'Same category only', 'Search only incidents in the ticket\'s category: IT, HR or customer service.'),
      s('incidents.metadataMode', 'Metadata (product, location, group)', 'Boost scales relevance by how well these match, so a mislabeled ticket still finds its fix. Filter shows only exact matches. Off ignores them.', [['BOOST', 'Boost matches'], ['FILTER', 'Filter to matches'], ['OFF', 'Ignore']]),
      n('incidents.metadataWeight', 'Metadata weight', 'How much metadata affects the score in Boost mode. At 0.3, an incident from a different product keeps 70% of its score. Unknown values count as half a match.', 0, 1, 0.05, undefined, (c) => c.incidents.metadataMode === 'BOOST'),
      t('incidents.rerankEnabled', 'Rerank with the cross-encoder', 'Scores each candidate against the ticket from 0 to 1. It uses the model under Reranking. Without it, relevance is the fused score.'),
      n('incidents.rerankCandidates', 'Candidates to rerank', 'How many fused results get rescored.', 1, 500, 1, undefined, (c) => c.incidents.rerankEnabled),
      n('incidents.minRelevance', 'Minimum relevance', 'Drops candidates below this relevance before recency is applied, so recency can never surface an unrelated ticket.', 0, 1, 0.01),
      t('incidents.recencyEnabled', 'Favor recent incidents', 'Newer resolutions reflect current tools and policies, so they rank higher.'),
      n('incidents.recencyHalfLifeDays', 'Recency half-life', 'An incident loses half of its recency credit every this many days.', 1, 36500, 1, 'days', (c) => c.incidents.recencyEnabled),
      n('incidents.recencyWeight', 'Recency weight', 'How much recency affects the score. At 0.5, a very old incident keeps half its relevance. At 1, the oldest incidents drop to zero. At 0, recency is ignored.', 0, 1, 0.05, undefined, (c) => c.incidents.recencyEnabled),
      n('incidents.maxAgeDays', 'Ignore incidents older than', 'Hard cutoff on resolution age. 0 keeps everything.', 0, 36500, 30, 'days'),
      t('incidents.changeAwareEnabled', 'Change-aware ranking', 'Incidents resolved before a recorded change (a tool replaced, a policy rewritten) that applies to them rank lower and are marked outdated for the AI, however recent they are. Record changes on the Changes page.'),
      n('incidents.changeWeight', 'Change penalty', 'How much of its score an incident from before a change loses. At 0.9 it keeps a tenth. At 1 it drops to zero, so it only appears when nothing else matches.', 0, 1, 0.05, undefined, (c) => c.incidents.changeAwareEnabled),
      n('incidents.topK', 'Incidents to show', 'Similar incidents listed on a ticket.', 1, 100),
      n('incidents.contextIncidents', 'Incidents in the prompt', 'How many top incidents the model reads to write the steps.', 1, 20),
      n('incidents.maxContextChars', 'Context budget', 'Upper limit on incident text in the prompt.', 200, 200000, 100, 'chars'),
      n('incidents.contextMinRelevance', 'Minimum relevance for the prompt', 'Incidents below this relevance stay out of the prompt but are still listed. The best incident always goes in.', 0, 1, 0.01),
      n('incidents.outdatedAfterDays', 'Label as outdated after', 'Older incidents are marked MAY BE OUTDATED in the prompt, so the model prefers newer fixes. 0 turns the labels off.', 0, 36500, 30, 'days'),
      t('incidents.supersedeOutdated', 'Leave out superseded incidents', 'When a current incident is clearly relevant, outdated ones stay out of the prompt, so their old steps can\'t leak into the answer. They are still listed and marked Superseded.'),
      n('incidents.supersedeMinRelevance', 'Superseding relevance', 'How relevant a current incident must be before it replaces outdated ones.', 0, 1, 0.05, undefined, (c) => c.incidents.supersedeOutdated),
      t('incidents.compressionEnabled', 'Compress context', 'Sends only each incident\'s problem and resolution, merges incidents with the same fix, removes work-log chatter, and trims long notes to their relevant sentences. Numbered steps are always kept.'),
      n('incidents.compressAboveChars', 'Trim notes longer than', 'Resolution notes longer than this are cut down to their relevant sentences, using the reranker.', 50, 100000, 50, 'chars', (c) => c.incidents.compressionEnabled),
      n('incidents.compressKeepSentences', 'Sentences always kept', 'The best-scoring sentences kept from each long note, whatever their score.', 1, 50, 1, undefined, (c) => c.incidents.compressionEnabled),
      n('incidents.compressMinScore', 'Sentence relevance cutoff', 'Other sentences are kept only if the reranker scores them at least this high against the ticket.', 0, 1, 0.01, undefined, (c) => c.incidents.compressionEnabled),
      n('incidents.duplicateSimilarity', 'Duplicate fix similarity', 'Incidents whose resolutions share at least this much of their wording are merged into one entry. 1 merges only identical fixes.', 0, 1, 0.05, undefined, (c) => c.incidents.compressionEnabled),
      { path: 'incidents.systemPrompt', label: 'System prompt', help: 'Instructions for the model that writes resolution steps.', type: 'textarea' },
      { path: 'incidents.userTemplate', label: 'Prompt template', help: 'Must contain {incidents} and {ticket}. Keep the [INC…] citation rule, or the links to incidents stop working.', type: 'textarea' },
    ],
  },
  {
    id: 'knowledge',
    title: 'Knowledge base',
    intro: 'Knowledge articles are searched alongside past incidents. Only published, active articles within their valid-to date are used. Changes apply to the next ticket.',
    fields: [
      t('knowledge.enabled', 'Search knowledge articles', 'Includes published articles in suggestions. The prompt treats them as the approved procedure.'),
      n('knowledge.topK', 'Articles to show', 'Matching articles listed on a ticket.', 1, 50),
      n('knowledge.contextArticles', 'Articles in the prompt', 'How many top articles the model reads. 0 lists them without using them in the answer.', 0, 10),
      s('knowledge.priority', 'Article priority', 'What the model reads when a published article covers the issue. Articles first sends the article plus a few supporting incidents for extra detail. Articles only sends just the article. Balanced sends incidents as usual. Incidents are still listed on the ticket either way.', [['ARTICLES_FIRST', 'Articles first'], ['ARTICLES_ONLY', 'Articles only'], ['BALANCED', 'Balanced']]),
      n('knowledge.supportingIncidents', 'Supporting incidents', 'With Articles first, the most incidents sent alongside a covering article.', 0, 20, 1, undefined, (c) => c.knowledge.priority === 'ARTICLES_FIRST'),
      n('knowledge.coveredMinRelevance', 'Documented when relevance is at least', 'Below this best-article relevance, the issue counts as undocumented and the ticket page offers to draft an article.', 0, 1, 0.05),
      n('knowledge.keywordTopK', 'Keyword candidates', 'BM25 article results per query.', 1, 1000),
      n('knowledge.vectorTopK', 'Vector candidates', 'Vector article results per query.', 1, 1000),
      n('knowledge.rerankCandidates', 'Candidates to rerank', 'How many fused articles get rescored.', 1, 200),
      n('knowledge.titleBoost', 'Title boost', 'Keyword weight of the article title.', 0, 100, 0.1),
      n('knowledge.symptomsBoost', 'Symptoms boost', 'Keyword weight of the symptoms.', 0, 100, 0.1),
      n('knowledge.keywordsBoost', 'Keywords boost', 'Keyword weight of the article keywords.', 0, 100, 0.1),
      n('knowledge.stepsBoost', 'Steps boost', 'Keyword weight of the resolution steps. Keep it low, since you match on the problem, not the fix.', 0, 100, 0.1),
      n('knowledge.recencyHalfLifeDays', 'Recency half-life', 'Articles are maintained, so they age more slowly than incidents.', 1, 36500, 1, 'days'),
      n('knowledge.recencyWeight', 'Recency weight', 'How much an article\'s last update date affects its score.', 0, 1, 0.05),
      n('knowledge.maxArticleChars', 'Article length in the prompt', 'Longer articles are cut to this length.', 200, 100000, 100, 'chars'),
      { path: 'knowledge.draftModel', label: 'Drafting model', help: 'An Ollama model for drafting new articles. Leave blank to use the answer model.', type: 'text' },
      n('knowledge.draftMaxTokens', 'Draft length', 'Token limit for a drafted article.', 256, 8192, 64, 'tokens'),
    ],
  },
  {
    id: 'agent',
    title: 'AI specialist',
    intro: 'The resolver runs the explorer (RAG search and plan), the critic (1 to 5 confidence) and remediation (actions). Tickets are routed to a support group and worked by the AI specialist first; what it can\'t resolve goes to the group\'s people. Changes apply to the next ticket.',
    fields: [
      t('agent.enabled', 'AI specialist on', 'Off, new tickets wait in their group\'s queue for a person.'),
      t('agent.autoPickup', 'Pick up new tickets', 'New tickets go to the AI specialist straight away. Off, staff send tickets to it from the ticket page.', (c) => c.agent.enabled),
      t('agent.triageEnabled', 'Predict with the model', 'Triage uses the model for category, sub-category, impact and urgency. Off, keyword rules and similar incidents decide.'),
      n('agent.autoMinScore', 'Act automatically from score', 'Critic score at which allowed actions run without a person. Below it they wait for approval.', 1, 5),
      n('agent.approvalMinScore', 'Lowest usable score', 'Below this the plan goes to a person instead of the requester. Must not be above the automatic score.', 1, 5),
      n('agent.researchLoops', 'Research loops', 'When the critic scores below the automatic level, the explorer searches again for the gaps the critic named, rewrites the plan and is scored again, up to this many times. The best attempt is kept. 0 turns research off.', 0, 5),
      n('agent.maxQuestions', 'Clarifying questions', 'How many questions the AI may ask the requester before handing off.', 0, 3),
      s('agent.unlockAccount', 'Unlock network account', 'Automatic runs it when every check passes. Approval always asks a person first.', [['AUTO', 'Automatic'], ['APPROVAL', 'Needs approval'], ['OFF', 'Off']]),
      s('agent.passwordResetLink', 'Send password reset link', 'The link goes only to the requester\'s registered work email.', [['AUTO', 'Automatic'], ['APPROVAL', 'Needs approval'], ['OFF', 'Off']]),
      n('agent.maxResetLinksPerDay', 'Reset links per person per day', 'More than this needs a person, since repeated requests can mean someone else is asking.', 1, 20),
      n('agent.resetLinkMinutes', 'Reset link lifetime', 'How long a reset link works.', 5, 1440, 5, 'minutes'),
      { path: 'agent.model', label: 'Agent model', help: 'An Ollama model for triage, explorer and critic. Leave blank to use the answer model.', type: 'text' },
      n('agent.planMaxTokens', 'Plan length', 'Token limit for the explorer\'s plan.', 200, 8192, 50, 'tokens'),
    ],
  },
  {
    id: 'phone',
    title: 'Call IT',
    intro: 'A call line answered by the AI assistant. Browser calls are verified by the portal sign-in; phone lines by employee ID and a keypad PIN. Only transcripts are kept, never audio.',
    fields: [
      t('phone.enabled', 'Call IT', 'Let employees call the service desk from the portal.'),
      n('phone.maxPinFailures', 'Wrong PINs before a lock', 'Wrong PINs in a row before phone verification locks for that employee. The employee gets an email.', 1, 10, 1, undefined, (c) => c.phone.enabled),
      n('phone.lockMinutes', 'Lock length', 'How long phone verification stays locked. Setting a new PIN in the portal also clears it.', 1, 1440, 1, 'minutes', (c) => c.phone.enabled),
      n('phone.verifyAttemptsPerCall', 'Verification attempts per call', 'Failed attempts in one call before it goes to a person.', 1, 5, 1, undefined, (c) => c.phone.enabled),
      n('phone.verifyAttemptsPerHour', 'Attempts per caller per hour', 'Verification attempts allowed from one calling device or number in an hour.', 1, 100, 1, undefined, (c) => c.phone.enabled),
      n('phone.waitSeconds', 'Time on the line', 'How long the caller waits while the AI specialist works, before hearing the steps will follow on the ticket.', 5, 300, 5, 'seconds', (c) => c.phone.enabled),
      n('phone.maxClarifyingQuestions', 'Clarifying questions', 'Questions the assistant may ask before it files what it has.', 0, 5, 1, undefined, (c) => c.phone.enabled),
      n('phone.transcriptDays', 'Keep transcripts', 'Transcripts are deleted after this long. The call record keeps its outcome.', 1, 3650, 1, 'days', (c) => c.phone.enabled),
      t('phone.voice', 'Voice calls', 'Callers speak and hear the assistant through the local voice service (voice/voice.sh). Off, calls are typed.', (c) => c.phone.enabled),
      { ...s('phone.voiceName', 'Assistant voice', 'Kokoro voices sound natural and take about half a second a sentence. The Piper voice is faster but more synthetic. All run on this computer.', [
        ['af_heart', 'US English · female · Heart (recommended)'], ['af_bella', 'US English · female · Bella'],
        ['af_nicole', 'US English · female · Nicole'], ['af_sarah', 'US English · female · Sarah'], ['af_sky', 'US English · female · Sky'],
        ['am_michael', 'US English · male · Michael'], ['am_adam', 'US English · male · Adam'], ['am_eric', 'US English · male · Eric'],
        ['bf_emma', 'UK English · female · Emma'], ['bf_isabella', 'UK English · female · Isabella'],
        ['bf_alice', 'UK English · female · Alice'], ['bf_lily', 'UK English · female · Lily'],
        ['bm_george', 'UK English · male · George'], ['bm_lewis', 'UK English · male · Lewis'], ['bm_daniel', 'UK English · male · Daniel'],
        ['piper_lessac', 'US English · female · Lessac (fastest, more synthetic)'],
      ], (c) => c.phone.enabled && c.phone.voice), preview: 'voice' },
      n('phone.voiceSpeed', 'Speaking speed', '1 is normal. Slightly slower can help on a noisy line.', 0.7, 1.4, 0.05, '×', (c) => c.phone.enabled && c.phone.voice),
      n('phone.minConfidence', 'Ask again below', "Speech-to-text confidence (average log probability per word, about −0.2 when clear) below which the assistant says it didn't catch that instead of guessing.", -3, 0, 0.1, undefined, (c) => c.phone.enabled && c.phone.voice),
      { path: 'phone.model', label: 'Conversation model', help: 'An Ollama model for understanding the caller. Leave blank to use the agent model. A small model keeps replies fast.', type: 'text', when: (c) => c.phone.enabled },
    ],
  },
  {
    id: 'playbooks',
    title: 'Playbooks',
    intro: 'The AI specialist learns from resolved tickets. Each fix that is confirmed or holds becomes a lesson; fixes for the same problem become a playbook, which earns trust from its record. A Reflex playbook is applied with no search and no model call, and some of those runs are spot-checked against the full pipeline. An Assisted playbook skips query rewriting and research loops; if its plan scores too low, the run researches as usual.',
    fields: [
      t('playbooks.enabled', 'Learn from experience', 'Record lessons, build playbooks and recognise new tickets against them.'),
      t('playbooks.act', 'Use playbooks', 'On, an Assisted match searches without query rewriting, plans from the playbook and skips research loops. Off is shadow mode: the AI only records which playbook it would have used.', (c) => c.playbooks.enabled),
      n('playbooks.spotCheckRate', 'Spot-check share', 'Share of Reflex runs that also run the full pipeline afterwards, without touching the ticket. A playbook whose spot check disagrees is held at Assisted until someone reviews it.', 0, 1, 0.05, undefined, (c) => c.playbooks.enabled && c.playbooks.act),
      n('playbooks.holdDays', 'Hold window', 'A fix not reopened within this long counts as one that held.', 1, 90, 1, 'days', (c) => c.playbooks.enabled),
      n('playbooks.similarity', 'Same-problem similarity', 'Cosine similarity of problem embeddings from which two tickets count as the same problem. Higher makes narrower playbooks.', 0.5, 0.99, 0.01, undefined, (c) => c.playbooks.enabled),
      n('playbooks.margin', 'Clear-match margin', 'How much closer the best playbook must be than the next before the AI trusts its recognition.', 0, 0.5, 0.01, undefined, (c) => c.playbooks.enabled),
      n('playbooks.minLessons', 'Fixes to form a playbook', 'Successful lessons about one problem before they become a playbook.', 1, 20, 1, undefined, (c) => c.playbooks.enabled),
      n('playbooks.assistedMinSuccesses', 'Assisted: fixes needed', 'From here the playbook guides the search: no query rewriting, no research loops.', 1, 1000, 1, undefined, (c) => c.playbooks.enabled),
      n('playbooks.assistedMinRate', 'Assisted: success rate', 'Share of its fixes that held.', 0, 1, 0.05, undefined, (c) => c.playbooks.enabled),
      n('playbooks.reflexMinSuccesses', 'Reflex: fixes needed', 'From here the AI applies the playbook without searching. The policy gate still runs.', 1, 1000, 1, undefined, (c) => c.playbooks.enabled),
      n('playbooks.reflexMinRate', 'Reflex: success rate', 'Share of its fixes that held.', 0, 1, 0.05, undefined, (c) => c.playbooks.enabled),
      n('playbooks.reflexMaxReopenRate', 'Reflex: most reopens', 'Share of its fixes that may have been reopened.', 0, 1, 0.05, undefined, (c) => c.playbooks.enabled),
      t('playbooks.reflexRequiresApproval', 'Reflex needs approval', 'On, a playbook that qualifies for Reflex waits for a person to approve it on the Playbooks page. Off, it reaches Reflex automatically.', (c) => c.playbooks.enabled),
      n('playbooks.consolidateEvery', 'Consolidate after', 'Rebuild playbooks automatically after this many new lessons.', 1, 1000, 1, 'lessons', (c) => c.playbooks.enabled),
      n('playbooks.fadeDays', 'Fade after', 'A playbook unused this long drops a level.', 7, 3650, 1, 'days', (c) => c.playbooks.enabled),
      t('playbooks.distillWithModel', 'Write steps with the model', 'One model call per new or changed playbook writes its title and steps. Off, the latest fix is used as written.', (c) => c.playbooks.enabled),
    ],
  },
  {
    id: 'rerank',
    title: 'Reranking',
    intro: 'A cross-encoder reads each query and passage together and rescores them. It runs in this app through ONNX Runtime.',
    fields: [
      t('rerank.enabled', 'Enable reranking', 'Usually the biggest quality gain available. Expect around half a second per query with the default model and 40 candidates.'),
      { path: 'rerank.huggingFaceRepo', label: 'Model repository', help: 'A Hugging Face repository with ONNX weights and tokenizer.json. Xenova/ms-marco-MiniLM-L-6-v2 is fast and English-focused. Xenova/bge-reranker-base is larger and slower.', type: 'text' },
      { path: 'rerank.onnxFile', label: 'ONNX file', help: 'Path of the weights inside the repository. onnx/model_quantized.onnx is small and fast. onnx/model.onnx is full precision and about twice as slow.', type: 'text' },
      n('rerank.candidates', 'Candidates to rerank', 'How many fused results get rescored. More can improve quality, and time grows with this number.', 1, 1000),
      n('rerank.minScore', 'Minimum score', 'Drops results the reranker scores below this, from 0 to 1. Scores vary by model, so check real scores in the search results first.', 0, 1, 0.01),
      n('rerank.maxTokens', 'Max tokens per pair', 'Query plus passage are cut to this length. Most models top out at 512.', 8, 4096),
      n('rerank.batchSize', 'Batch size', 'Pairs scored at once.', 1, 256),
      n('rerank.threads', 'CPU threads', 'Threads used for inference.', 1, 64),
    ],
  },
  {
    id: 'fulltext',
    title: 'Full-text search',
    intro: 'How keyword queries are parsed and scored. Changes apply to the next query.',
    fields: [
      s('fullText.syntax', 'Query syntax', 'Simple accepts quotes, + and -, and never errors on punctuation. Lucene adds field:value, wildcards and AND/OR, but rejects invalid syntax.', [['SIMPLE', 'Simple'], ['LUCENE', 'Lucene']]),
      s('fullText.defaultOperator', 'Between terms', 'Any term is better for natural questions. All terms gives fewer, more exact matches.', [['OR', 'Any term (OR)'], ['AND', 'All terms (AND)']]),
      n('fullText.bm25K1', 'BM25 k1', 'How much repeating a term raises the score. Higher rewards repetition more.', 0, 10, 0.1),
      n('fullText.bm25B', 'BM25 b', 'How much long chunks are penalized. 0 ignores length, 1 fully normalizes for it.', 0, 1, 0.05),
      n('fullText.contentBoost', 'Content boost', 'Weight of matches in the text. 0 turns this field off.', 0, 100, 0.1),
      n('fullText.titleBoost', 'Title boost', 'Weight of matches in the document title.', 0, 100, 0.1),
      n('fullText.filenameBoost', 'Filename boost', 'Weight of matches in the filename.', 0, 100, 0.1),
      n('fullText.phraseBoost', 'Phrase boost', 'Extra weight when the query terms appear close together. 0 turns this off.', 0, 100, 0.1),
      n('fullText.phraseSlop', 'Phrase slop', 'How many words may separate the terms and still count as a phrase.', 0, 100),
      n('fullText.fuzzyMaxEdits', 'Typo tolerance', 'Character edits allowed when matching terms of 4 or more letters. 0 is off. Slower on large indexes.', 0, 2),
      n('fullText.snippetChars', 'Snippet length', 'Target length of each highlighted passage.', 50, 5000, 10, 'chars'),
      n('fullText.snippetPassages', 'Snippet passages', 'Highlighted passages per result.', 1, 10),
    ],
  },
  {
    id: 'generation',
    title: 'Answer generation',
    intro: 'The context sent to the model and how it writes the answer. Changes apply to the next question.',
    fields: [
      { path: 'generation.model', label: 'Model', help: 'An Ollama model that writes the answers. Larger models give noticeably better answers.', type: 'model' },
      n('retrieval.contextChunks', 'Passages in context', 'How many top results the model sees.', 1, 100),
      n('retrieval.contextMinRerankScore', 'Minimum rerank score', 'Leaves weak passages out of the prompt, which reduces noise. The top passage is always included, and search results aren\'t affected. Scores vary by model.', 0, 1, 0.001),
      n('retrieval.contextNeighbors', 'Neighbor chunks', 'Adds this many chunks on each side of a hit, for more surrounding context.', 0, 10),
      n('retrieval.maxContextChars', 'Context budget', 'Upper limit on passage text. Lower-ranked passages are dropped first. About 4 characters make a token.', 200, 2000000, 100, 'chars'),
      n('generation.numCtx', 'Context window', "Ollama's num_ctx, in tokens. It must fit the passages plus the answer, or Ollama cuts the prompt. Larger windows use more memory.", 512, 1048576, 512, 'tokens'),
      n('generation.numPredict', 'Max answer length', "Ollama's num_predict. -1 means no limit.", -1, 100000, 1, 'tokens'),
      n('generation.temperature', 'Temperature', 'Lower stays closer to the sources. 0 to 0.3 suits factual answers.', 0, 2, 0.05),
      n('generation.topP', 'Top P', 'Nucleus sampling cutoff.', 0, 1, 0.05),
      n('generation.topK', 'Top K', 'Samples from this many most likely tokens. 0 turns this off.', 0, 1000),
      n('generation.repeatPenalty', 'Repeat penalty', 'Above 1 discourages repetition.', 0, 2, 0.05),
      n('generation.seed', 'Seed', 'Set 0 or higher for repeatable answers, or -1 for random.', -1, 2147483647),
      { path: 'generation.systemPrompt', label: 'System prompt', help: 'Instructions for the model. Keep the citation rule, or the answer links stop working.', type: 'textarea' },
      { path: 'generation.userTemplate', label: 'Prompt template', help: 'Must contain {context} and {question}.', type: 'textarea' },
    ],
  },
  {
    id: 'embedding',
    title: 'Embedding & chunking',
    intro: 'These shape what gets stored, so changing them means reindexing everything.',
    reindex: true,
    fields: [
      { path: 'index.embeddingModel', label: 'Embedding model', help: 'An Ollama embedding model. nomic-embed-text is fast. bge-m3 and mxbai-embed-large are often better but slower. Up to 1024 dimensions.', type: 'model' },
      { path: 'index.documentPrefix', label: 'Document prefix', help: 'Text put before each chunk when embedding. Some models need this to work well. Filled in automatically for well-known models.', type: 'text' },
      { path: 'index.queryPrefix', label: 'Query prefix', help: 'Text put before each query when embedding.', type: 'text' },
      n('index.embedNumCtx', 'Embedding context', 'Token limit for each embedding. Longer chunks are cut, so keep this above chunk size divided by 4.', 128, 131072, 128, 'tokens'),
      s('index.chunkStrategy', 'Chunking strategy', 'Recursive splits on paragraphs and sentences and suits most text. Fixed cuts at exact lengths.', [['RECURSIVE', 'Paragraphs and sentences'], ['FIXED', 'Fixed length']]),
      n('index.chunkSize', 'Chunk size', 'Maximum chunk length. Smaller is more precise, larger carries more context.', 100, 20000, 50, 'chars'),
      n('index.chunkOverlap', 'Chunk overlap', 'Text shared by neighboring chunks, so ideas at a boundary aren\'t cut in half.', 0, 10000, 10, 'chars'),
      n('index.minChunkSize', 'Minimum chunk size', 'A shorter final chunk is merged into the one before it.', 0, 5000, 10, 'chars'),
      t('index.embedTitle', 'Include title in embeddings', 'Adds the document title and section heading to each embedded chunk, which helps when chunks don\'t name their subject.'),
    ],
  },
  {
    id: 'analysis',
    title: 'Text analysis',
    intro: 'How text is broken into searchable terms. Changing these means reindexing everything.',
    reindex: true,
    fields: [
      s('index.language', 'Language', 'Picks the stemming and stopword rules for keyword search.', [['english', 'English'], ['german', 'German'], ['french', 'French'], ['spanish', 'Spanish'], ['italian', 'Italian'], ['portuguese', 'Portuguese'], ['dutch', 'Dutch'], ['russian', 'Russian'], ['cjk', 'Chinese, Japanese, Korean'], ['standard', 'Language neutral']]),
      t('index.stemming', 'Stemming', 'Matches word forms, such as “running” with “run”. Turn it off for very exact matching.'),
      t('index.removeStopwords', 'Remove stopwords', 'Ignores words like “the” and “of”. This shrinks the index, but phrases that are only stopwords can\'t be found.'),
    ],
  },
  {
    id: 'vectorindex',
    title: 'Vector index',
    intro: 'HNSW graph settings and vector compression. Changing these means reindexing everything.',
    reindex: true,
    fields: [
      n('index.hnswM', 'Graph connections (M)', 'Links per vector. Higher improves recall but uses more memory and builds more slowly.', 4, 128),
      n('index.hnswEfConstruction', 'Build breadth', 'Search breadth while building the graph. Higher gives a better graph and a slower ingest.', 16, 1024, 10),
      s('index.quantization', 'Compression', 'Makes vector search use less memory for a small loss of recall. Original vectors stay on disk either way.', [['NONE', 'None'], ['INT7', '7-bit (4× smaller in memory)'], ['INT4', '4-bit (8× smaller in memory)']]),
    ],
  },
  {
    id: 'ingest',
    title: 'Ingestion',
    intro: 'Which files are read and how fast. Changes apply to the next scan.',
    fields: [
      { path: 'ingest.includeExtensions', label: 'File types', help: 'Extensions to index, separated by commas.', type: 'list' },
      { path: 'ingest.excludeGlobs', label: 'Exclude patterns', help: 'Glob patterns to skip, separated by commas, such as **/archive/**.', type: 'list' },
      t('ingest.skipHidden', 'Skip hidden files', 'Ignores files and folders whose names start with a dot.'),
      t('ingest.followSymlinks', 'Follow symbolic links', 'Also indexes the targets of symlinks.'),
      n('ingest.maxFileSizeMb', 'Largest file', 'Bigger files are skipped and listed in the run messages.', 1, 102400, 1, 'MB'),
      n('ingest.maxCharsPerFile', 'Most text per file', 'Text beyond this is left out and the file is marked Truncated.', 1000, 2147483647, 1000000, 'chars'),
      n('ingest.parseTimeoutSeconds', 'Parse timeout', 'A document that takes longer is marked Failed, so a malformed file can\'t stall the run.', 5, 3600, 5, 'sec'),
      n('ingest.fileWorkers', 'Parallel files', 'Files processed at once.', 1, 32),
      n('ingest.embedConcurrency', 'Parallel embedding requests', "Match this to Ollama's OLLAMA_NUM_PARALLEL for the best speed.", 1, 32),
      n('ingest.embedBatchSize', 'Embedding batch size', 'Chunks per request.', 1, 512),
      n('ingest.commitIntervalSeconds', 'Save interval', 'How often progress is saved. If the app stops, at most this much work is repeated.', 5, 3600, 5, 'sec'),
      n('ingest.ramBufferMb', 'Index write buffer', 'Memory used before writing to disk. Takes effect after a restart.', 16, 8192, 16, 'MB'),
    ],
  },
  {
    id: 'ollama',
    title: 'Ollama',
    intro: 'How this app connects to Ollama.',
    fields: [
      { path: 'ollama.baseUrl', label: 'URL', help: 'Keep this on localhost for everything to stay on this machine. Pointing it elsewhere sends your document text to that server.', type: 'text' },
      n('ollama.requestTimeoutSeconds', 'Request timeout', 'Allow for the time a large model takes to load.', 5, 3600, 5, 'sec'),
      { path: 'ollama.keepAlive', label: 'Keep models loaded', help: 'How long Ollama keeps a model in memory after use, like 10m or 1h.', type: 'text' },
    ],
  },
];

/** Prefixes that the model authors specify. Models not listed here are left as the user set them. */
export const EMBEDDING_PREFIXES: Record<string, [string, string]> = {
  'nomic-embed-text': ['search_document: ', 'search_query: '],
  'mxbai-embed-large': ['', 'Represent this sentence for searching relevant passages: '],
  'bge-m3': ['', ''],
  'bge-large': ['', ''],
  'all-minilm': ['', ''],
  'snowflake-arctic-embed': ['', 'Represent this sentence for searching relevant passages: '],
};
