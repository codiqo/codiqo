package io.codiqo.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.junit.jupiter.api.Test;

import com.google.common.base.Joiner;
import com.google.common.collect.Sets;

import io.codiqo.api.diff.CommentSyntax;
import io.codiqo.api.diff.IneffectiveLineFilter;
import io.codiqo.llm.UnifiedDiffLines.ChangeBlock;

class UnifiedDiffLinesTest {
    private static final IneffectiveLineFilter C_STYLE = new IneffectiveLineFilter(CommentSyntax.C_STYLE, IneffectiveLineFilter.IMPORT_PREFIX);

    // shape of a real regression: two hunks, old/new numbering drifting
    // apart because the new file is shorter than the old one
    private static final String TWO_HUNK_DIFF = Joiner.on(StringUtils.LF).join(
            "diff --git a/src/Foo.java b/src/Foo.java",
            "index 87bbd79..da3327e 100644",
            "--- a/src/Foo.java",
            "+++ b/src/Foo.java",
            "@@ -5,7 +5,6 @@",
            " import java.io.IOException;",
            "-import java.util.Arrays;",
            " import java.util.Map;",
            "-import org.springframework.kafka.test.EmbeddedKafkaZKBroker;",
            "+import org.springframework.kafka.test.EmbeddedKafkaKraftBroker;",
            " import java.util.Objects;",
            "@@ -280,8 +278,7 @@",
            "     if (context.containsBean(EmbeddedKafkaBroker.BEAN_NAME)) {",
            "-        Map<String, EmbeddedKafkaZKBroker> mzk = lookup();",
            "+        Map<String, EmbeddedKafkaKraftBroker> mzk = lookup();",
            "         if (MapUtils.isNotEmpty(mzk)) {",
            "-            if (Objects.nonNull(broker.getBrokerAddresses())) {",
            "-                BrokerServiceInfo ksi = old(broker);",
            "+            if (Objects.nonNull(broker.getBrokersAsString())) {",
            "             addUps(ksi);",
            "\\ No newline at end of file");

    @Test
    void parseTracksOldAndNewCountersAcrossHunks() {
        UnifiedDiffLines lines = UnifiedDiffLines.parse(TWO_HUNK_DIFF, C_STYLE);

        assertEquals(Sets.newTreeSet(Set.of(6, 8, 281, 283, 284)), lines.getDeletedLines(),
                "deleted lines carry old-file numbers");
        assertEquals(Sets.newTreeSet(Set.of(7, 279, 281)), lines.getAddedLines(),
                "added lines carry new-file numbers");
    }
    @Test
    void candidatesExcludeImportsBlanksAndComments() {
        UnifiedDiffLines lines = UnifiedDiffLines.parse(TWO_HUNK_DIFF, C_STYLE);

        assertEquals(Sets.newTreeSet(Set.of(281, 283, 284)), lines.getCandidateDeletedLines(),
                "all hunk-1 deletions are imports → filtered out of the candidate set");
        assertEquals(Sets.newTreeSet(Set.of(279, 281)), lines.getCandidateAddedLines(),
                "the hunk-1 addition is an import → filtered out of the candidate set");
    }
    @Test
    void blocksGroupContiguousCandidateRuns() {
        List<ChangeBlock> blocks = UnifiedDiffLines.parse(TWO_HUNK_DIFF, C_STYLE).getBlocks();

        assertEquals(2, blocks.size(), "import-only run produces no block; two code runs remain");
        assertEquals(List.of(281), blocks.get(0).getDeletedLines());
        assertEquals(List.of(279), blocks.get(0).getAddedLines());
        assertEquals(List.of(283, 284), blocks.get(1).getDeletedLines());
        assertEquals(List.of(281), blocks.get(1).getAddedLines());
    }
    @Test
    void noneProfileKeepsImportsAndComments() {
        UnifiedDiffLines lines = UnifiedDiffLines.parse(TWO_HUNK_DIFF, IneffectiveLineFilter.NONE);

        assertEquals(Sets.newTreeSet(Set.of(6, 8, 281, 283, 284)), lines.getCandidateDeletedLines(),
                "NONE filters only blanks; import/comment filtering lives in the C_STYLE/XML profiles");
        assertEquals(Sets.newTreeSet(Set.of(7, 279, 281)), lines.getCandidateAddedLines());
    }
    @Test
    void metadataAndMissingHunksProduceNoLines() {
        UnifiedDiffLines lines = UnifiedDiffLines.parse("just some text\n+not a real diff line", C_STYLE);

        assertTrue(lines.getAddedLines().isEmpty(), "lines before any hunk header are metadata");
        assertTrue(lines.getDeletedLines().isEmpty());
        assertTrue(lines.getBlocks().isEmpty());
    }
}
