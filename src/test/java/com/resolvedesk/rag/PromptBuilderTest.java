package com.resolvedesk.rag;

import com.resolvedesk.index.ChunkRecord;
import com.resolvedesk.search.SearchHit;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PromptBuilderTest {
    private static SearchHit hit(int rank, String text, Float rerank) {
        return new SearchHit(rank, "id" + rank, "/d/f" + rank + ".pdf", "f" + rank + ".pdf", "pdf", null, null, 0, 2, 3, text, text, 1, null, null, null, null, 1, rerank);
    }

    private static ChunkRecord chunk(int index, int start, int end, String text) {
        return new ChunkRecord(index, "id", "/d/f", "f", "txt", null, null, index, 0, 0, start, end, text, "h" + index);
    }

    @Test
    void substitutionIsSinglePassSoDocumentsCannotInjectPlaceholders() {
        String out = PromptBuilder.fill("{context}|{question}", "doc says {question} and $1", "real?");
        assertThat(out).isEqualTo("doc says {question} and $1|real?");
    }

    @Test
    void passageNumbersMatchHitRanksAndLabelsShowPageRanges() {
        PromptBuilder.Context c = PromptBuilder.buildContext(List.of(hit(1, "alpha", null), hit(2, "beta", null)), 5, 0, 10000, 0, h -> List.of());
        assertThat(c.text()).contains("[1] Source: f1.pdf, pages 2-3\nalpha").contains("[2] Source: f2.pdf");
        assertThat(c.ranks()).containsExactly(1, 2);
    }

    @Test
    void weakPassagesAreDroppedButTheTopHitIsAlwaysKept() {
        List<SearchHit> hits = List.of(hit(1, "a", 0.00001f), hit(2, "b", 0.5f), hit(3, "c", 0.00001f), hit(4, "d", 0.2f));
        assertThat(PromptBuilder.buildContext(hits, 5, 0, 10000, 0.001, h -> List.of()).ranks()).containsExactly(1, 2, 4);
    }

    @Test
    void passagesWithoutARerankScoreAreKept() {
        List<SearchHit> hits = List.of(hit(1, "a", null), hit(2, "b", null));
        assertThat(PromptBuilder.buildContext(hits, 5, 0, 10000, 0.5, h -> List.of()).ranks()).containsExactly(1, 2);
    }

    @Test
    void budgetDropsLowerRanksAndAlwaysKeepsSomethingOfTheTopPassage() {
        PromptBuilder.Context c = PromptBuilder.buildContext(List.of(hit(1, "a".repeat(500), null), hit(2, "b", null)), 5, 0, 200, 0, h -> List.of());
        assertThat(c.ranks()).containsExactly(1);
        assertThat(c.trimmed()).isTrue();
        assertThat(c.text().length()).isLessThanOrEqualTo(200);
    }

    @Test
    void chunkLimitIsRespected() {
        List<SearchHit> hits = List.of(hit(1, "a", null), hit(2, "b", null), hit(3, "c", null));
        assertThat(PromptBuilder.buildContext(hits, 2, 0, 10000, 0, h -> List.of()).ranks()).containsExactly(1, 2);
    }

    @Test
    void mergingNeighborsRemovesOverlapAndMarksGaps() {
        assertThat(PromptBuilder.mergeNeighbors(List.of(chunk(0, 0, 10, "0123456789"), chunk(1, 7, 14, "789ABCD")), "x")).isEqualTo("0123456789ABCD");
        assertThat(PromptBuilder.mergeNeighbors(List.of(chunk(0, 0, 5, "01234"), chunk(1, 9, 12, "9AB")), "x")).isEqualTo("01234\n\n9AB");
        assertThat(PromptBuilder.mergeNeighbors(List.of(), "fallback")).isEqualTo("fallback");
    }
}
