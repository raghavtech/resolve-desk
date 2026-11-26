package com.resolvedesk;

import com.resolvedesk.chunk.Chunk;
import com.resolvedesk.chunk.Chunker;
import com.resolvedesk.config.AppSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ChunkerTest {
    private static AppSettings.IndexSpec spec(AppSettings.ChunkStrategy strategy, int size, int overlap, int min) {
        AppSettings.IndexSpec s = new AppSettings.IndexSpec();
        s.chunkStrategy = strategy;
        s.chunkSize = size;
        s.chunkOverlap = overlap;
        s.minChunkSize = min;
        return s;
    }

    private static String sentences(int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            sb.append("This is sentence number ").append(i).append(" of the document. ");
            if (i % 7 == 6) {
                sb.append("\n\n");
            }
        }
        return sb.toString();
    }

    @ParameterizedTest
    @EnumSource(AppSettings.ChunkStrategy.class)
    void chunksAreExactSubstringsWithinTheSizeLimit(AppSettings.ChunkStrategy strategy) {
        String text = sentences(500);
        List<Chunk> chunks = Chunker.chunk(text, spec(strategy, 400, 60, 0));
        assertThat(chunks).hasSizeGreaterThan(10);
        for (Chunk c : chunks) {
            assertThat(c.text()).isEqualTo(text.substring(c.start(), c.end()));
            assertThat(c.text().length()).isLessThanOrEqualTo(400);
            assertThat(c.text()).isNotBlank();
        }
    }

    @ParameterizedTest
    @EnumSource(AppSettings.ChunkStrategy.class)
    void noTextIsLost(AppSettings.ChunkStrategy strategy) {
        String text = sentences(300);
        List<Chunk> chunks = Chunker.chunk(text, spec(strategy, 300, 50, 0));
        for (int i = 1; i < chunks.size(); i++) {
            String gap = text.substring(Math.min(chunks.get(i - 1).end(), chunks.get(i).start()), chunks.get(i).start());
            assertThat(gap).isBlank();
        }
        assertThat(text.substring(chunks.get(chunks.size() - 1).end())).isBlank();
    }

    @Test
    void consecutiveChunksOverlap() {
        List<Chunk> chunks = Chunker.chunk(sentences(200), spec(AppSettings.ChunkStrategy.RECURSIVE, 300, 100, 0));
        long overlapping = 0;
        for (int i = 1; i < chunks.size(); i++) {
            assertThat(chunks.get(i).start()).isGreaterThan(chunks.get(i - 1).start());
            if (chunks.get(i).start() < chunks.get(i - 1).end()) {
                overlapping++;
            }
        }
        assertThat(overlapping).isGreaterThan(chunks.size() / 2L);
    }

    @Test
    void textWithNoBreaksStillTerminatesAndRespectsTheLimit() {
        List<Chunk> chunks = Chunker.chunk("x".repeat(10_000), spec(AppSettings.ChunkStrategy.RECURSIVE, 500, 100, 0));
        assertThat(chunks).isNotEmpty().allSatisfy(c -> assertThat(c.text().length()).isLessThanOrEqualTo(500));
    }

    @Test
    void neverSplitsASurrogatePair() {
        String text = "😀".repeat(2000);
        for (AppSettings.ChunkStrategy strategy : AppSettings.ChunkStrategy.values()) {
            for (Chunk c : Chunker.chunk(text, spec(strategy, 101, 10, 0))) {
                assertThat(Character.isLowSurrogate(c.text().charAt(0))).isFalse();
                assertThat(Character.isHighSurrogate(c.text().charAt(c.text().length() - 1))).isFalse();
            }
        }
    }

    @Test
    void shortTailIsMergedIntoThePreviousChunk() {
        String text = "A".repeat(90) + ". " + "B".repeat(90) + ". Tiny end.";
        List<Chunk> chunks = Chunker.chunk(text, spec(AppSettings.ChunkStrategy.RECURSIVE, 100, 0, 30));
        assertThat(chunks.get(chunks.size() - 1).text()).endsWith("Tiny end.");
        assertThat(chunks.get(chunks.size() - 1).text()).contains("BBB");
    }

    @Test
    void blankInputGivesNoChunks() {
        assertThat(Chunker.chunk("  \n\n ", new AppSettings.IndexSpec())).isEmpty();
        assertThat(Chunker.chunk(null, new AppSettings.IndexSpec())).isEmpty();
    }
}
