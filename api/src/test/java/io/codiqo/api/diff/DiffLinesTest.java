package io.codiqo.api.diff;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.junit.jupiter.api.Test;

import com.google.common.base.Joiner;
import com.google.common.collect.Sets;

import io.codiqo.api.diff.DiffLines.ChangeBlock;

class DiffLinesTest {
    private static final IneffectiveLineFilter C_STYLE = new IneffectiveLineFilter(CommentSyntax.C_STYLE, IneffectiveLineFilter.IMPORT_PREFIX);

    // shape of a real regression: two hunks, old/new numbering drifting
    // apart because the new file is shorter than the old one
    private static final String TWO_HUNK_DIFF = Joiner.on(StringUtils.LF).join(
            "diff --git a/src/Foo.java b/src/Foo.java",
            "index 87bbd79..da3327e 100644",
            "--- a/src/Foo.java",
            "+++ b/src/Foo.java",
            "@@ -5,5 +5,4 @@",
            " import java.io.IOException;",
            "-import java.util.Arrays;",
            " import java.util.Map;",
            "-import org.springframework.kafka.test.EmbeddedKafkaZKBroker;",
            "+import org.springframework.kafka.test.EmbeddedKafkaKraftBroker;",
            " import java.util.Objects;",
            "@@ -280,6 +278,5 @@",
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
        DiffLines lines = DiffLines.read(TWO_HUNK_DIFF, C_STYLE);

        assertEquals(Sets.newTreeSet(Set.of(6, 8, 281, 283, 284)), lines.getDeletedLines(),
                "deleted lines carry old-file numbers");
        assertEquals(Sets.newTreeSet(Set.of(7, 279, 281)), lines.getAddedLines(),
                "added lines carry new-file numbers");
    }
    @Test
    void effectiveLinesExcludeImportsBlanksAndComments() {
        DiffLines lines = DiffLines.read(TWO_HUNK_DIFF, C_STYLE);

        assertEquals(Sets.newTreeSet(Set.of(281, 283, 284)), lines.getEffectiveDeleted().keySet(),
                "all hunk-1 deletions are imports → filtered out of the effective set");
        assertEquals(Sets.newTreeSet(Set.of(279, 281)), lines.getEffectiveAdded().keySet(),
                "the hunk-1 addition is an import → filtered out of the effective set");
    }
    @Test
    void blocksGroupContiguousCandidateRuns() {
        List<ChangeBlock> blocks = DiffLines.read(TWO_HUNK_DIFF, C_STYLE).getBlocks();

        assertEquals(2, blocks.size(), "import-only run produces no block; two code runs remain");
        assertEquals(List.of(281), blocks.get(0).getDeletedLines());
        assertEquals(List.of(279), blocks.get(0).getAddedLines());
        assertEquals(List.of(283, 284), blocks.get(1).getDeletedLines());
        assertEquals(List.of(281), blocks.get(1).getAddedLines());
    }
    @Test
    void noneProfileKeepsImportsAndComments() {
        DiffLines lines = DiffLines.read(TWO_HUNK_DIFF, IneffectiveLineFilter.NONE);

        assertEquals(Sets.newTreeSet(Set.of(6, 8, 281, 283, 284)), lines.getEffectiveDeleted().keySet(),
                "NONE filters only blanks; import/comment filtering lives in the C_STYLE/XML profiles");
        assertEquals(Sets.newTreeSet(Set.of(7, 279, 281)), lines.getEffectiveAdded().keySet());
    }
    /** a unit's own lines keep an added import, which the file's effective lines leave out */
    @Test
    void anAddedImportCountsForAUnitAndNotForItsFile() {
        DiffLines lines = DiffLines.read(TWO_HUNK_DIFF, C_STYLE);

        assertEquals(Set.of(7, 279, 281), lines.getUnitAddedLines());
        assertEquals(Set.of(279, 281), lines.getEffectiveAdded().keySet());
    }
    @Test
    void aDeletedLineIsAnchoredToTheNextLineOfTheNewFile() {
        DiffLines lines = DiffLines.read(TWO_HUNK_DIFF, C_STYLE);

        assertEquals(Map.of(281, 279, 283, 281, 284, 281), lines.getDeletedAnchors());
        assertEquals(Map.of(
                279, List.of("Map<String, EmbeddedKafkaZKBroker> mzk = lookup();"),
                281, List.of("if (Objects.nonNull(broker.getBrokerAddresses())) {", "BrokerServiceInfo ksi = old(broker);")), lines.effectiveDeletedByAnchor());
    }
    /** git writes the marker between the halves of one change when only the old file lacks its last newline */
    @Test
    void aMissingNewlineMarkerDoesNotSplitABlock() {
        DiffLines lines = DiffLines.read(Joiner.on(StringUtils.LF).join(
                "diff --git a/A.java b/A.java",
                "--- a/A.java",
                "+++ b/A.java",
                "@@ -1 +1 @@",
                "-int a;",
                "\\ No newline at end of file",
                "+int b;",
                StringUtils.EMPTY), C_STYLE);

        assertEquals(List.of(new ChangeBlock(List.of(1), List.of(1))), lines.getBlocks());
    }
    @Test
    void aBlankContextLineWithoutItsSpaceIsStillALineOfBothFiles() {
        DiffLines lines = DiffLines.read(Joiner.on(StringUtils.LF).join(
                "diff --git a/Foo.java b/Foo.java",
                "--- a/Foo.java",
                "+++ b/Foo.java",
                "@@ -1,5 +1,5 @@",
                " a();",
                "-b();",
                "+c();",
                StringUtils.EMPTY,
                "-d();",
                "+e();",
                " f();",
                StringUtils.EMPTY), C_STYLE);

        assertEquals(List.of(new ChangeBlock(List.of(2), List.of(2)), new ChangeBlock(List.of(4), List.of(4))), lines.getBlocks());
    }
    @Test
    void aDiffWhoseHunkIsCutShortIsRefused() {
        String cut = StringUtils.substringBefore(TWO_HUNK_DIFF, "-import org.springframework") + "diff --git a/B.java b/B.java\n";

        assertThrows(IllegalArgumentException.class, () -> DiffLines.read(cut, C_STYLE));
    }
    @Test
    void metadataAndMissingHunksProduceNoLines() {
        DiffLines lines = DiffLines.read("just some text\n+not a real diff line", C_STYLE);

        assertTrue(lines.getAddedLines().isEmpty(), "lines before any hunk header are metadata");
        assertTrue(lines.getDeletedLines().isEmpty());
        assertTrue(lines.getBlocks().isEmpty());
    }
}
