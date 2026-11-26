package com.resolvedesk;

import com.resolvedesk.config.AppSettings;
import com.resolvedesk.config.SettingsService;
import com.resolvedesk.index.FileRecord;
import com.resolvedesk.index.LuceneIndex;
import com.resolvedesk.ingest.IngestService;
import com.resolvedesk.ingest.IngestStatus;
import com.resolvedesk.ollama.OllamaClient;
import com.resolvedesk.parse.DocumentParser;
import com.resolvedesk.rerank.CrossEncoderReranker;
import com.resolvedesk.rerank.RerankerModels;
import com.resolvedesk.search.SearchHit;
import com.resolvedesk.search.SearchRequest;
import com.resolvedesk.search.SearchResult;
import com.resolvedesk.search.SearchService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Runs real parsing, chunking, Lucene and search. Only the Ollama embedding call is faked. */
class PipelineTest {
    @TempDir Path temp;
    private Path docs;
    private SettingsService settings;
    private LuceneIndex index;
    private IngestService ingest;
    private SearchService search;
    private FakeOllama ollama;

    static class FakeOllama extends OllamaClient {
        final AtomicInteger embedded = new AtomicInteger();
        volatile RuntimeException failure;
        volatile int failAfterCalls = Integer.MAX_VALUE;
        final AtomicInteger calls = new AtomicInteger();
        int dims = 16;

        FakeOllama(SettingsService s) {
            super(s);
        }

        @Override
        public List<float[]> embed(String model, List<String> inputs, int numCtx) {
            if (calls.incrementAndGet() > failAfterCalls && failure != null) {
                throw failure;
            }
            embedded.addAndGet(inputs.size());
            List<float[]> out = new ArrayList<>();
            for (String text : inputs) {
                float[] v = new float[dims];
                // Bag-of-words hashing is enough to make similar text land nearby.
                for (String w : text.toLowerCase().split("\\W+")) {
                    v[Math.floorMod(w.hashCode(), dims)] += 1;
                }
                v[0] += 0.01f;
                out.add(v);
            }
            return out;
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        docs = Files.createDirectories(temp.resolve("docs"));
        settings = new SettingsService(temp.resolve("data").toString());
        AppSettings s = new AppSettings();
        s.sources = List.of(docs.toString());
        s.ingest.commitIntervalSeconds = 5;
        s.rerank.enabled = false;
        settings.update(s);
        open();
    }

    private void open() throws IOException {
        index = new LuceneIndex(settings);
        ollama = new FakeOllama(settings);
        ingest = new IngestService(settings, index, ollama, new DocumentParser());
        search = new SearchService(settings, index, ollama, new CrossEncoderReranker(new RerankerModels(settings)));
    }

    @AfterEach
    void tearDown() {
        index.close();
    }

    private IngestStatus runIngest(boolean retry) throws InterruptedException {
        ingest.start(retry);
        return await();
    }

    private IngestStatus await() throws InterruptedException {
        for (int i = 0; i < 600; i++) {
            IngestStatus st = ingest.status();
            if (st.state() == IngestStatus.State.DONE || st.state() == IngestStatus.State.FAILED || st.state() == IngestStatus.State.CANCELLED) {
                return st;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Ingest did not finish");
    }

    private SearchResult query(String q, AppSettings.RetrievalMode mode) {
        return search.search(new SearchRequest(q, mode, false, null, null, null));
    }

    private Path write(String name, String text) throws IOException {
        Path p = docs.resolve(name);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text);
        return p;
    }

    @Test
    void indexesAllFormatsAndFindsThemWithEveryMode() throws Exception {
        write("a.txt", "The zebra migration happens every spring across the plains.");
        write("b.html", "<html><body><h1>Pumpkins</h1><p>Pumpkin soup needs nutmeg.</p></body></html>");
        ParserTest.writePdf(docs.resolve("c.pdf"), "First page about volcanoes", "Second page about glaciers");

        IngestStatus st = runIngest(false);
        assertThat(st.state()).isEqualTo(IngestStatus.State.DONE);
        assertThat(st.filesDone()).isEqualTo(3);

        for (AppSettings.RetrievalMode mode : AppSettings.RetrievalMode.values()) {
            SearchResult r = query("zebra migration", mode);
            assertThat(r.hits()).as(mode.name()).isNotEmpty();
            assertThat(r.hits().get(0).filename()).as(mode.name()).isEqualTo("a.txt");
        }
        SearchHit pdfHit = query("glaciers", AppSettings.RetrievalMode.KEYWORD).hits().get(0);
        assertThat(pdfHit.filename()).isEqualTo("c.pdf");
        assertThat(pdfHit.snippet()).contains("<mark>");
        assertThat(index.stats().indexed()).isEqualTo(3);
    }

    @Test
    void secondScanOnlyTouchesWhatChanged() throws Exception {
        write("a.txt", "Alpha document text.");
        Path b = write("b.txt", "Beta document text.");
        Path c = write("c.txt", "Gamma document text.");
        runIngest(false);
        int after = ollama.embedded.get();

        IngestStatus again = runIngest(false);
        assertThat(again.filesToProcess()).isZero();
        // Only the dimension probe ran.
        assertThat(ollama.embedded.get()).isEqualTo(after + 1);

        Files.writeString(b, "Beta rewritten with kangaroo.");
        Files.setLastModifiedTime(b, FileTime.fromMillis(System.currentTimeMillis() + 5000));
        Files.delete(c);
        IngestStatus third = runIngest(false);
        assertThat(third.filesToProcess()).isEqualTo(1);
        assertThat(third.filesDeleted()).isEqualTo(1);
        assertThat(query("kangaroo", AppSettings.RetrievalMode.KEYWORD).hits()).hasSize(1);
        assertThat(query("gamma", AppSettings.RetrievalMode.KEYWORD).hits()).isEmpty();
        assertThat(query("beta rewritten", AppSettings.RetrievalMode.KEYWORD).hits().get(0).text()).contains("kangaroo");
        assertThat(index.stats().files()).isEqualTo(2);
    }

    @Test
    void unavailableSourceFolderKeepsItsIndexedFiles() throws Exception {
        write("a.txt", "Text on an external drive about walruses.");
        runIngest(false);
        Path moved = temp.resolve("unplugged");
        Files.move(docs, moved);

        IngestStatus st = runIngest(false);
        assertThat(st.filesDeleted()).isZero();
        assertThat(st.recentErrors()).anyMatch(e -> e.contains("folder not found"));
        assertThat(query("walruses", AppSettings.RetrievalMode.KEYWORD).hits()).hasSize(1);
    }

    @Test
    void removingASourceFolderRemovesItsFiles() throws Exception {
        write("a.txt", "Text about walruses.");
        runIngest(false);
        AppSettings s = settings.get();
        s.sources = List.of();
        settings.update(s);
        assertThat(runIngest(false).filesDeleted()).isEqualTo(1);
        assertThat(index.stats().files()).isZero();
    }

    @Test
    void ollamaGoingDownStopsTheJobWithoutMarkingFilesFailedAndAScanResumes() throws Exception {
        for (int i = 0; i < 30; i++) {
            write("f" + i + ".txt", "Document number " + i + " about marmots.");
        }
        settings.get().ingest.fileWorkers = 1;
        ollama.failure = new OllamaClient.UnavailableException("Cannot reach Ollama", null);
        ollama.failAfterCalls = 6;

        IngestStatus st = runIngest(false);
        assertThat(st.state()).isEqualTo(IngestStatus.State.FAILED);
        assertThat(st.message()).contains("Cannot reach Ollama");
        assertThat(st.filesFailed()).isZero();
        assertThat(index.stats().failed()).isZero();
        long indexed = index.stats().indexed();
        assertThat(indexed).isGreaterThan(0).isLessThan(30);

        ollama.failure = null;
        IngestStatus resumed = runIngest(false);
        assertThat(resumed.state()).isEqualTo(IngestStatus.State.DONE);
        assertThat(resumed.filesToProcess()).isEqualTo(30 - indexed);
        assertThat(index.stats().indexed()).isEqualTo(30);
    }

    @Test
    void repeatedEmbeddingErrorsAbortRatherThanFailTheWholeCorpus() throws Exception {
        for (int i = 0; i < 40; i++) {
            write("f" + i + ".txt", "Document number " + i + " about marmots.");
        }
        settings.get().ingest.fileWorkers = 1;
        ollama.failure = new OllamaClient.RequestException(500, "model runner crashed");
        ollama.failAfterCalls = 1;

        IngestStatus st = runIngest(false);
        assertThat(st.state()).isEqualTo(IngestStatus.State.FAILED);
        assertThat(st.message()).contains("repeated embedding failures");
        assertThat(st.filesFailed()).isLessThan(5);
    }

    @Test
    void corruptFileIsRecordedAndRetriedOnlyOnRequest() throws Exception {
        write("good.txt", "Good document about otters.");
        write("bad.pdf", "%PDF-1.7 not really a pdf");
        IngestStatus st = runIngest(false);
        assertThat(st.state()).isEqualTo(IngestStatus.State.DONE);
        assertThat(st.filesFailed()).isEqualTo(1);
        LuceneIndex.FilePage failed = index.listFiles(null, FileRecord.Status.FAILED, 0, 10);
        assertThat(failed.files()).hasSize(1);
        assertThat(failed.files().get(0).error()).isNotBlank();

        assertThat(runIngest(false).filesToProcess()).isZero();
        assertThat(runIngest(true).filesToProcess()).isEqualTo(1);
    }

    @Test
    void scannedPdfIsFlaggedEmpty() throws Exception {
        try (var doc = new org.apache.pdfbox.pdmodel.PDDocument()) {
            doc.addPage(new org.apache.pdfbox.pdmodel.PDPage());
            doc.save(docs.resolve("scan.pdf").toFile());
        }
        runIngest(false);
        assertThat(index.listFiles(null, FileRecord.Status.EMPTY, 0, 10).files()).hasSize(1);
    }

    @Test
    void changingIndexSettingsBlocksScanningUntilReindexed() throws Exception {
        write("a.txt", "Text about ibexes.");
        runIngest(false);

        AppSettings s = settings.get();
        s.index.chunkSize = 500;
        settings.update(s);
        assertThat(ingest.reindexRequired()).isTrue();
        assertThatThrownBy(() -> ingest.start(false)).isInstanceOf(IngestService.ConflictException.class);
        // Search keeps working against the existing index in the meantime.
        assertThat(query("ibexes", AppSettings.RetrievalMode.HYBRID).hits()).isNotEmpty();

        ingest.reindex();
        assertThat(await().state()).isEqualTo(IngestStatus.State.DONE);
        assertThat(ingest.reindexRequired()).isFalse();
        assertThat(index.activeSpec().chunkSize).isEqualTo(500);
        assertThat(query("ibexes", AppSettings.RetrievalMode.KEYWORD).hits()).hasSize(1);
    }

    @Test
    void reindexWithAMissingModelLeavesTheIndexIntact() throws Exception {
        write("a.txt", "Text about ibexes.");
        runIngest(false);
        ollama.failure = new OllamaClient.RequestException(404, "model not found");
        ollama.failAfterCalls = 0;
        ingest.reindex();
        IngestStatus st = await();
        assertThat(st.state()).isEqualTo(IngestStatus.State.FAILED);
        assertThat(st.message()).contains("ollama pull");
        assertThat(query("ibexes", AppSettings.RetrievalMode.KEYWORD).hits()).hasSize(1);
    }

    @Test
    void indexSurvivesARestartWithItsSpec() throws Exception {
        AppSettings s = settings.get();
        s.index.hnswM = 8;
        s.index.quantization = AppSettings.Quantization.INT7;
        settings.update(s);
        write("a.txt", "Persisted text about narwhals.");
        runIngest(false);
        index.close();

        open();
        assertThat(index.activeSpec().hnswM).isEqualTo(8);
        assertThat(index.dimensions()).isEqualTo(16);
        assertThat(ingest.reindexRequired()).isFalse();
        assertThat(query("narwhals", AppSettings.RetrievalMode.VECTOR).hits()).isNotEmpty();
    }

    @Test
    void snippetsEscapeHtmlFromDocuments() throws Exception {
        write("x.txt", "Dangerous <script>alert('xss')</script> <img src=x onerror=alert(1)> payload about lemurs.");
        runIngest(false);
        for (AppSettings.RetrievalMode mode : AppSettings.RetrievalMode.values()) {
            String snippet = query("lemurs", mode).hits().get(0).snippet();
            assertThat(snippet).as(mode.name()).doesNotContain("<script").doesNotContain("<img");
        }
        // A vector hit that matches no keyword falls back to the unhighlighted preview, which must be escaped too.
        String preview = query("completely unrelated phrase", AppSettings.RetrievalMode.VECTOR).hits().get(0).snippet();
        assertThat(preview).doesNotContain("<script").doesNotContain("<img").contains("&lt;script");
    }

    @Test
    void filtersRestrictAllRetrievers() throws Exception {
        write("one/a.txt", "Shared wording about tapirs.");
        write("two/b.md", "Shared wording about tapirs too.");
        runIngest(false);
        for (AppSettings.RetrievalMode mode : AppSettings.RetrievalMode.values()) {
            List<SearchHit> byExt = search.search(new SearchRequest("tapirs", mode, false, null, List.of("md"), null)).hits();
            assertThat(byExt).as(mode.name()).hasSize(1);
            assertThat(byExt.get(0).ext()).isEqualTo("md");
            List<SearchHit> byPath = search.search(new SearchRequest("tapirs", mode, false, null, null, docs.resolve("one").toString())).hits();
            assertThat(byPath).as(mode.name()).hasSize(1);
            assertThat(byPath.get(0).filename()).isEqualTo("a.txt");
        }
    }

    @Test
    void duplicateChunksAreCollapsedAndMmrRuns() throws Exception {
        write("a.txt", "Identical content about quokkas.");
        write("b.txt", "Identical content about quokkas.");
        write("c.txt", "Quokkas are different here entirely, with other words.");
        runIngest(false);
        assertThat(query("quokkas", AppSettings.RetrievalMode.KEYWORD).hits()).hasSize(2);

        AppSettings s = settings.get();
        s.retrieval.mmrEnabled = true;
        s.retrieval.topK = 1;
        settings.update(s);
        assertThat(query("quokkas", AppSettings.RetrievalMode.HYBRID).hits()).hasSize(1);
    }

    @Test
    void invalidLuceneSyntaxIsReportedAsABadRequest() throws Exception {
        write("a.txt", "Text.");
        runIngest(false);
        AppSettings s = settings.get();
        s.fullText.syntax = AppSettings.QuerySyntax.LUCENE;
        settings.update(s);
        assertThatThrownBy(() -> query("AND (((", AppSettings.RetrievalMode.KEYWORD)).isInstanceOf(IllegalArgumentException.class);
        // Natural-language punctuation never fails in the default syntax.
        s.fullText.syntax = AppSettings.QuerySyntax.SIMPLE;
        settings.update(s);
        assertThat(query("AND ((( what's \"this", AppSettings.RetrievalMode.KEYWORD)).isNotNull();
    }

    @Test
    void vectorFailureDegradesHybridToKeywordWithAWarning() throws Exception {
        write("a.txt", "Text about pangolins.");
        runIngest(false);
        ollama.failure = new OllamaClient.UnavailableException("Cannot reach Ollama", null);
        ollama.failAfterCalls = 0;
        SearchResult r = query("pangolins", AppSettings.RetrievalMode.HYBRID);
        assertThat(r.hits()).hasSize(1);
        assertThat(r.warnings()).anyMatch(w -> w.contains("keyword results only"));
    }

    @Test
    void settingsValidationRejectsNonsense() {
        AppSettings s = new AppSettings();
        s.index.chunkOverlap = s.index.chunkSize;
        assertThatThrownBy(() -> settings.update(s)).isInstanceOf(IllegalArgumentException.class);
        AppSettings t = new AppSettings();
        t.generation.userTemplate = "no placeholders";
        assertThatThrownBy(() -> settings.update(t)).isInstanceOf(IllegalArgumentException.class);
        AppSettings u = new AppSettings();
        u.rerank.onnxFile = "../../etc/passwd";
        assertThatThrownBy(() -> settings.update(u)).isInstanceOf(IllegalArgumentException.class);
    }
}
