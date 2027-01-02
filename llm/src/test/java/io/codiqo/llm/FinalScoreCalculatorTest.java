package io.codiqo.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.Pair;
import org.junit.jupiter.api.Test;

import com.google.common.base.Joiner;
import com.google.common.collect.Lists;
import com.google.common.collect.Sets;

import io.codiqo.api.RunArgs;
import io.codiqo.api.metrics.DriverScaler;
import io.codiqo.api.diff.CommentSyntax;
import io.codiqo.api.diff.IneffectiveLineFilter;
import io.codiqo.api.metrics.DriverScore;
import io.codiqo.lang.config.FileKinds;
import io.codiqo.llm.MovedLineDetector.MoveCandidate;
import io.codiqo.llm.VolumeScoreCalculator.CodeBlockEffort;
import io.codiqo.llm.VolumeScoreCalculator.FileEffort;
import io.codiqo.llm.VolumeScoreCalculator.PreComputedScores;
import io.codiqo.llm.schema.LlmScoringRequest;
import io.codiqo.llm.schema.LlmScoringRequest.BuildFailureInfo;
import io.codiqo.llm.schema.LlmScoringRequest.ChangeSummary;
import io.codiqo.llm.schema.LlmScoringRequest.FileChange;
import io.codiqo.llm.schema.LlmScoringRequest.Operation;
import io.codiqo.llm.schema.LlmScoringResponse;
import io.codiqo.llm.schema.LlmScoringResponse.CodeBlockCategory;
import io.codiqo.llm.schema.LlmScoringResponse.CodeBlockCategoryView;
import io.codiqo.llm.schema.LlmScoringResponse.FileDiffClassification;

class FinalScoreCalculatorTest {
    /** a lone line within one file or across the test boundary is no relocation; a run of them, or a move between two production files, is */
    @Test
    void aLoneLineInOneFileOrAcrossTestsIsNoRelocation() {
        FinalScoreCalculator calculator = new FinalScoreCalculator(new RunArgs(), NoopLog.INSTANCE);
        List<MoveCandidate> candidates = List.of(
                move("lone", "A.java", 10, "A.java", 50),
                move("run-1", "A.java", 100, "A.java", 200),
                move("run-2", "A.java", 101, "A.java", 201),
                move("test", "ATest.java", 5, "B.java", 9),
                move("prod", "B.java", 1, "C.java", 1));

        assertEquals(Set.of("run-1", "run-2", "prod"), calculator.relocations(candidates, Set.of("ATest.java")));
    }
    /** grouping and sorting only shortens the search: on a dense mixture it confirms what comparing every pair confirms */
    @Test
    void theGroupedSearchConfirmsWhatComparingEveryPairConfirms() {
        RunArgs args = new RunArgs();
        FinalScoreCalculator calculator = new FinalScoreCalculator(args, NoopLog.INSTANCE);
        List<String> files = List.of("A.java", "B.java", "ATest.java");
        Set<String> testFiles = Set.of("ATest.java");
        Random random = new Random(42);
        List<MoveCandidate> candidates = Lists.newArrayList();
        for (int index = 0; index < 2_000; index++) {
            candidates.add(move("m" + index, files.get(random.nextInt(files.size())), random.nextInt(300), files.get(random.nextInt(files.size())), random.nextInt(300)));
        }

        Set<String> expected = Sets.newHashSet();
        for (MoveCandidate candidate : candidates) {
            boolean lone = candidate.getFromFile().equals(candidate.getToFile()) || testFiles.contains(candidate.getFromFile()) != testFiles.contains(candidate.getToFile());
            boolean neighboured = candidates.stream().anyMatch(other -> other != candidate
                    && other.getFromFile().equals(candidate.getFromFile())
                    && other.getToFile().equals(candidate.getToFile())
                    && Math.abs(other.getFromLine() - candidate.getFromLine()) <= args.getMovedRunMaxGap()
                    && Math.abs(other.getToLine() - candidate.getToLine()) <= args.getMovedRunMaxGap());
            if (!lone || neighboured) {
                expected.add(candidate.getId());
            }
        }

        assertEquals(expected, calculator.relocations(candidates, testFiles));
    }
    @Test
    void theQualityMultiplierStaysWithinItsBounds() {
        RunArgs args = new RunArgs();
        FinalScoreCalculator calculator = new FinalScoreCalculator(args, NoopLog.INSTANCE);

        LlmScoringResponse penalised = new LlmScoringResponse();
        calculator.applyRules(penalised, baseScores(100.0).toBuilder().cpdRecommendedImpact(-5.0).build(), unmeasured(), noBugs());
        assertEquals(args.getQualityMultiplierMin(), penalised.getQualityMultiplier().getFinalMultiplier(), 0.001);

        LlmScoringResponse rewarded = new LlmScoringResponse();
        calculator.applyRules(rewarded, baseScores(100.0).toBuilder().cpdRecommendedImpact(5.0).build(), unmeasured(), noBugs());
        assertEquals(args.getQualityMultiplierMax(), rewarded.getQualityMultiplier().getFinalMultiplier(), 0.001);

        LlmScoringResponse failedBuild = new LlmScoringResponse();
        calculator.applyRules(failedBuild, baseScores(100.0).toBuilder().cpdRecommendedImpact(5.0).build(), degradedRequest(), noBugs());
        assertEquals(1.0, failedBuild.getQualityMultiplier().getFinalMultiplier(), 0.001, "a commit that failed the build never scores above its base effort");
    }
    @Test
    void aPenaltyCapOfTheWrongSignEarnsAFailedBuildNoBonus() {
        RunArgs args = new RunArgs();
        args.setArchitecturePenaltyCap(-0.15);
        FinalScoreCalculator calculator = new FinalScoreCalculator(args, NoopLog.INSTANCE);

        LlmScoringResponse built = new LlmScoringResponse();
        calculator.applyRules(built, baseScores(100.0), unmeasured(), noBugs());
        assertTrue(built.getQualityMultiplier().getFinalMultiplier() > 1.0, "the cap turns the penalty into a bonus");

        LlmScoringResponse failedBuild = new LlmScoringResponse();
        calculator.applyRules(failedBuild, baseScores(100.0), degradedRequest(), noBugs());
        assertEquals(1.0, failedBuild.getQualityMultiplier().getFinalMultiplier(), 0.001);
    }
    @Test
    void theArchitectureBonusFollowsTheImpactAndTheQualityFactor() {
        RunArgs args = new RunArgs();
        FinalScoreCalculator calculator = new FinalScoreCalculator(args, NoopLog.INSTANCE);
        LlmScoringRequest request = unmeasured();
        request.setCodeBlockChanges(List.of(LlmScoringRequest.CodeBlockChange.builder().file("Foo.java").signature("doStuff()").operation(Operation.MODIFY).build()));

        LlmScoringResponse judged = architectureImpact(7);
        calculator.applyRules(judged, baseScores(100.0), request, noBugs());
        double qualityFactor = judged.getArchitectureEffortBonus().getQualityFactor();
        assertTrue(qualityFactor > 0.0, "unmeasured coverage still earns a factor");
        assertEquals(7 * 100.0 * args.getArchitectureBonusFactor() * qualityFactor, judged.getArchitectureEffortBonus().getBonusPoints(), 0.05);
        assertEquals(Math.round(100.0 + judged.getArchitectureEffortBonus().getBonusPoints()), judged.getScore(), 0.001);

        LlmScoringResponse aboveTheScale = architectureImpact(50);
        calculator.applyRules(aboveTheScale, baseScores(100.0), request, noBugs());
        assertEquals(10, aboveTheScale.getArchitectureEffortBonus().getArchitectureImpactScore());

        LlmScoringResponse belowTheScale = architectureImpact(-3);
        calculator.applyRules(belowTheScale, baseScores(100.0), request, noBugs());
        assertEquals(0.0, belowTheScale.getArchitectureEffortBonus().getBonusPoints(), 0.001);
    }
    @Test
    void aConfigOnlyCommitEarnsNoArchitectureBonus() {
        LlmScoringRequest request = LlmScoringRequest.builder()
                .fileChanges(List.of(FileChange.builder().path("pom.xml").isConfig(true).build()))
                .codeBlockChanges(List.of())
                .build();
        LlmScoringResponse response = architectureImpact(7);

        new FinalScoreCalculator(new RunArgs(), NoopLog.INSTANCE).applyRules(response, baseScores(100.0), request, noBugs());

        assertEquals(0.0, response.getArchitectureEffortBonus().getBonusPoints(), 0.001,
                "a commit with no code blocks (pom-only) must not earn an architecture bonus");
        assertEquals(0, response.getArchitectureEffortBonus().getArchitectureImpactScore(),
                "stored impact score must match the zeroed bonus, not the review's 7");
    }
    /** calls of two tokens are too short for the move detector, which would otherwise take the respaced run as moved */
    @Test
    void linesWhoseOnlyChangeIsSpacingCostNothing() {
        LlmScoringRequest request = requestWithFileChangeAndDiff("Foo.java", 3, 3, hunk(10, 10, "-a( );", "-b( );", "-c( );", "+a();", "+b();", "+c();"));

        LlmScoringResponse.VolumeScore vs = volumeOf(scoresWithFileEffort("Foo.java", 100.0), request);

        assertEquals(0.0, vs.getBlockEffortSum(), 0.01);
        assertEquals(0.0, vs.getTotalVolumeScore(), 0.01);
        assertEquals(6, vs.getLinesChangedRaw());
        assertEquals(0, vs.getLinesChangedAdjusted());
        assertEquals(6, vs.getCosmeticLinesDropped());
        assertEquals(0, vs.getInPlaceLinesCollapsed());
    }
    @Test
    void aModifiedLineCostsOneLineNotTwo() {
        LlmScoringRequest request = requestWithFileChangeAndDiff("Foo.java", 4, 4, hunk(10, 10, "-a(1);", "-b(1);", "-c(1);", "-d(1);", "+a(2);", "+b(2);", "+c(2);", "+d(2);"));

        LlmScoringResponse.VolumeScore vs = volumeOf(scoresWithFileEffort("Foo.java", 100.0), request);

        assertEquals(50.0, vs.getBlockEffortSum(), 0.01, "4 pairs of 8 raw lines give the factor 0.5");
        assertEquals(8, vs.getLinesChangedRaw());
        assertEquals(4, vs.getLinesChangedAdjusted());
        assertEquals(0, vs.getCosmeticLinesDropped());
        assertEquals(4, vs.getInPlaceLinesCollapsed());
    }
    /** a version bump reads as one deleted and one added line: collapsed exactly once, and discounted as config */
    @Test
    void aConfigFilesModifiedLinesCollapseOnceAndStayDiscounted() {
        RunArgs args = new RunArgs();
        FileChange pom = FileChange.builder()
                .path("pom.xml").isConfig(true).linesJustificationRequired(true)
                .lineFilter(new IneffectiveLineFilter(CommentSyntax.XML, null)).linesAdded(4).linesDeleted(4)
                .diff(hunk(10, 10, "-<a>1</a>", "-<b>1</b>", "-<c>1</c>", "-<d>1</d>", "+<a>2</a>", "+<b>2</b>", "+<c>2</c>", "+<d>2</d>"))
                .build();
        LlmScoringRequest request = LlmScoringRequest.builder()
                .changeSummary(ChangeSummary.builder().totalFilesChanged(1).build())
                .codeBlockChanges(List.of())
                .fileChanges(List.of(pom))
                .projectTotalStatements(1000)
                .projectTotalMethods(100)
                .build();
        PreComputedScores preComputed = new VolumeScoreCalculator(args).calculate(request);

        LlmScoringResponse.VolumeScore vs = volumeOf(preComputed, request);

        assertEquals(4 * preComputed.getModifyMult() * args.getConfigFileScoreMultiplier(), vs.getBlockEffortSum(), 0.01,
                "4 pairs score as 4 logical lines, not 2");
        assertEquals(8, vs.getLinesChangedRaw());
        assertEquals(4, vs.getLinesChangedAdjusted());
        assertEquals(4, vs.getInPlaceLinesCollapsed());
    }
    @Test
    void addedLinesKeepTheirFullEffort() {
        LlmScoringRequest request = requestWithFileChangeAndDiff("Foo.java", 3, 0, hunk(10, 10, "+a(1);", "+b(1);", "+c(1);"));

        LlmScoringResponse.VolumeScore vs = volumeOf(scoresWithFileEffort("Foo.java", 100.0, Operation.NEW), request);

        assertEquals(100.0, vs.getBlockEffortSum(), 0.01);
        assertEquals(3, vs.getLinesChangedAdjusted());
        assertEquals(0, vs.getCosmeticLinesDropped());
        assertEquals(0, vs.getInPlaceLinesCollapsed());
    }
    /** one respaced line, one modified, one deleted alone and two added alone: 1 + 1 + 2 effective of 7 raw lines */
    @Test
    void everyKindOfLineCountsInTheFilesFactor() {
        LlmScoringRequest request = requestWithFileChangeAndDiff("Foo.java", 4, 3, Joiner.on(StringUtils.LF).join(
                hunk(10, 10, "-a( );", "-b(1);", "+a();", "+b(2);"),
                "@@ -30,3 +30,2 @@", " context", "-c(1);", " context2",
                "@@ -50,2 +49,4 @@", " context", "+d(1);", "+e(1);", " context2"));
        LlmScoringResponse response = labelled(routine("Foo.java", "doStuff()"));

        new FinalScoreCalculator(new RunArgs(), NoopLog.INSTANCE).applyRules(response, scoresWithFileEffort("Foo.java", 100.0), request, noBugs());

        LlmScoringResponse.VolumeScore vs = response.getEffortBreakdown().getVolumeScore();
        assertEquals(100.0 * 4 / 7, vs.getBlockEffortSum(), 0.01);
        assertEquals(7, vs.getLinesChangedRaw());
        assertEquals(4, vs.getLinesChangedAdjusted());
        assertEquals(2, vs.getCosmeticLinesDropped());
        assertEquals(1, vs.getInPlaceLinesCollapsed());

        FileDiffClassification entry = response.getEffortBreakdown().getDiffClassification().getPerFile().getFirst();
        assertEquals(2, entry.getCosmeticLines());
        assertEquals(1, entry.getPairsCollapsed());
        assertEquals(3, entry.getPureAddDeleteLines());
    }
    @Test
    void theFilesFactorAndTheMechanicalFallbackStack() {
        RunArgs args = new RunArgs();
        LlmScoringRequest request = requestWithFileChangeAndDiff("Foo.java", 1, 1, hunk(10, 10, "-a(1);", "+a(2);"));
        LlmScoringResponse response = new LlmScoringResponse();

        new FinalScoreCalculator(args, NoopLog.INSTANCE).applyRules(response, scoresWithFileEffort("Foo.java", 100.0), request, noBugs());

        assertEquals(100.0 * 0.5 * args.getCategoryMechanicalCoeff(), response.getEffortBreakdown().getVolumeScore().getBlockEffortSum(), 0.01);
    }
    @Test
    void aFileNotEligibleForClassificationIsLeftOut() {
        FileChange foo = fileChange("Foo.java", 1, 1, true);
        foo.setDiff(hunk(10, 10, "-a(1);", "+a(2);"));
        FileChange resource = fileChange("data.json", 1, 1, false);
        resource.setDiff(hunk(10, 10, "-1", "+2"));

        LlmScoringResponse.VolumeScore vs = volumeOf(scoresWithFileEffort("Foo.java", 100.0), requestWithFileChanges(foo, resource));

        assertEquals(50.0, vs.getBlockEffortSum(), 0.01);
        assertEquals(2, vs.getLinesChangedRaw());
    }
    /** git reports a file that became a symbolic link, or stopped being one, as deleted and added under one path */
    @Test
    void aPathThatComesTwiceIsScoredByItsLastEntry() {
        FileChange deleted = fileChange("Foo.java", 0, 2, true);
        deleted.setDiff(hunk(10, 10, "-a(1);", "-b(1);"));
        FileChange added = fileChange("Foo.java", 1, 0, true);
        added.setDiff(hunk(10, 10, "+../Bar.java"));

        LlmScoringResponse.VolumeScore vs = volumeOf(scoresWithFileEffort("Foo.java", 100.0), requestWithFileChanges(deleted, added));

        assertEquals(100.0, vs.getBlockEffortSum(), 0.01);
        assertEquals(1, vs.getLinesChangedRaw());
    }
    /** the lines that moved out are the deleted entry's, so the added entry is not discounted for them */
    @Test
    void aPathThatComesTwiceKeepsAMovedLineToTheEntryThatHasIt() {
        String moved = "registry.register(handler, priority, fallback);";
        FileChange deleted = fileChange("Foo.java", 0, 1, true);
        deleted.setDiff(hunk(10, 10, "-" + moved));
        FileChange added = fileChange("Foo.java", 1, 0, true);
        added.setDiff(hunk(10, 10, "+../Bar.java"));
        FileChange target = fileChange("Bar.java", 1, 0, true);
        target.setDiff(hunk(10, 10, "+" + moved));

        LlmScoringResponse.VolumeScore vs = volumeOf(scoresWithFileEffort("Foo.java", 100.0), requestWithFileChanges(target, deleted, added));

        assertEquals(100.0, vs.getBlockEffortSum(), 0.01);
        assertEquals(1, vs.getMovedLinesDiscounted(), "the line is moved where it arrived, and Foo.java's last entry has no moved line");
    }
    @Test
    void anEntryWithoutADiffDoesNotHideTheRespacedLinesOfItsPath() {
        FileChange respaced = fileChange("Foo.java", 1, 1, true);
        respaced.setDiff(hunk(57, 57, "-a( );", "+a();"));
        LlmScoringResponse response = new LlmScoringResponse();

        new FinalScoreCalculator(new RunArgs(), NoopLog.INSTANCE).applyRules(response, scoresWithBlockBody("Foo.java", 100.0, 2, 55, 67, 13), requestWithFileChanges(respaced, fileChange("Foo.java", 1, 1, true)), noBugs());

        assertEquals(0, blocksOf(response).getFirst().getEffectiveLinesChanged());
    }
    @Test
    void aPairCollapsesInTheBlockThatHoldsBothItsSides() {
        FinalScoreCalculator calculator = new FinalScoreCalculator(new RunArgs(), NoopLog.INSTANCE);

        LlmScoringResponse inside = new LlmScoringResponse();
        calculator.applyRules(inside, scoresWithBlockBody("Foo.java", 100.0, 2, 55, 67, 13), requestWithFileChangeAndDiff("Foo.java", 1, 1, hunk(57, 57, "-a(1);", "+a(2);")), noBugs());
        assertEquals(1, blocksOf(inside).getFirst().getEffectiveLinesChanged());

        LlmScoringResponse across = new LlmScoringResponse();
        calculator.applyRules(across, scoresWithBlockBody("Foo.java", 100.0, 2, 55, 67, 13), requestWithFileChangeAndDiff("Foo.java", 2, 2, hunk(53, 53, "-void a(int i) {", "-b(1);", "+void a(long i) {", "+b(2);")), noBugs());
        assertEquals(2, blocksOf(across).getFirst().getEffectiveLinesChanged(), "the deleted side is counted where the block's signature is, outside its body");
    }
    @Test
    void aPairBelowLinesAddedEarlierInTheFileStillCollapses() {
        LlmScoringResponse response = new LlmScoringResponse();

        new FinalScoreCalculator(new RunArgs(), NoopLog.INSTANCE).applyRules(response, scoresWithBlockBody("Foo.java", 100.0, 2, 55, 67, 13), requestWithFileChangeAndDiff("Foo.java", 1, 1, hunk(19, 57, "-a(1);", "+a(2);")), noBugs());

        assertEquals(1, blocksOf(response).getFirst().getEffectiveLinesChanged(), "old line 20 is where new line 58 was before the lines above it came in");
    }
    /** the unit around a nested one never counted the nested unit's annotation, whose line lies above the nested body */
    @Test
    void aPairOnANestedUnitsAnnotationDoesNotCollapseInTheUnitAroundIt() {
        CodeBlockEffort outer = blockEffort("Foo.java", "outer", 2, 5, 12, 8).toBuilder().deletedCallAnchors(Set.of(6)).build();
        CodeBlockEffort inner = blockEffort("Foo.java", "run", 0, 8, 10, 3);
        LlmScoringResponse response = new LlmScoringResponse();

        new FinalScoreCalculator(new RunArgs(), NoopLog.INSTANCE).applyRules(response, scoresWithBlocks("Foo.java", outer, inner), requestWithFileChangeAndDiff("Foo.java", 2, 2, Joiner.on(StringUtils.LF).join("--- a/File", "+++ b/File",
                "@@ -6 +6 @@", "-a(1);", "+a(2);", "@@ -7 +7 @@", "-@Old", "+@New")), noBugs());

        assertEquals(1, blocksOf(response).getFirst().getEffectiveLinesChanged(), "only the pair on line 6 was counted twice");
    }
    /**
     * Two calls wrapped into an anonymous class: every deleted line of the hunk is anchored at its first added line, so
     * only the added side tells that the second pair stands on the nested unit's annotation. The unit around it counted
     * the added lines 6 and 11 and both deleted ones.
     */
    @Test
    void aPairOnANestedUnitsAnnotationInTheSameHunkDoesNotCollapseInTheUnitAroundIt() {
        CodeBlockEffort outer = blockEffort("Foo.java", "outer", 4, 5, 12, 8).toBuilder().nestedRanges(List.of(new int[] { 7, 10 })).build();
        CodeBlockEffort inner = blockEffort("Foo.java", "run", 0, 8, 10, 3);
        LlmScoringResponse response = new LlmScoringResponse();

        new FinalScoreCalculator(new RunArgs(), NoopLog.INSTANCE).applyRules(response, scoresWithBlocks("Foo.java", outer, inner), requestWithFileChangeAndDiff("Foo.java", 6, 2, Joiner.on(StringUtils.LF).join("--- a/File", "+++ b/File",
                "@@ -6,2 +6,6 @@", "-a(1);", "-b(1);", "+exec(new Runnable() {", "+@Override", "+public void run() {", "+c(1);", "+}", "+});")), noBugs());

        assertEquals(3, blocksOf(response).getFirst().getEffectiveLinesChanged(), "only the pair on line 6 was counted twice");
    }
    @Test
    void aValueChangedOutsideTheUnitsPaysTheSameBesideAUnitRemovedFromItsFile() {
        String value = hunk(10, 10, "-export const LIMIT = 1;", "+export const LIMIT = 2;");
        String beside = Joiner.on(StringUtils.LF).join(value,
                "@@ -40,12 +40,2 @@", " context", "-function a() {", "-  b(1);", "-  c(2);", "-  d(3);", "-  e(4);", "-  f(5);", "-  g(6);", "-  h(7);", "-  i(8);", "-}", " context2");

        assertEquals(1.0, linesPaid(outsideUnits("limits.ts", 1, 1, value)), 0.001);
        assertEquals(1.0, linesPaid(outsideUnits("limits.ts", 1, 11, beside)), 0.001, "a removal is no value anyone wrote");
    }
    @Test
    void respacedLinesDoNotUseUpTheLimitForCodeOutsideTheUnits() {
        int respaced = new RunArgs().getLinesOutsideUnitsMax();
        List<String> lines = Lists.newArrayList("--- a/File", "+++ b/File");
        for (int i = 0; i < respaced; i++) {
            int line = 10 * i + 1;
            lines.addAll(List.of("@@ -" + line + ",3 +" + line + ",3 @@", " context", "-export const A" + i + " = f( " + i + ");", "+export const A" + i + " = f(" + i + ");", " context2"));
        }
        FileChange formatted = outsideUnits("formatted.ts", respaced, respaced, Joiner.on(StringUtils.LF).join(lines));
        FileChange changed = outsideUnits("limits.ts", 1, 1, hunk(10, 10, "-export const LIMIT = 1;", "+export const LIMIT = 2;"));

        assertEquals(1.0, linesPaid(formatted, changed), 0.001);
    }
    /** neighbouring re-spaced lines are confirmed as moved, which costs a fraction of a line and not nothing */
    @Test
    void movedLinesOutsideTheUnitsAreLimitedBeforeTheirDiscount() {
        RunArgs args = new RunArgs();
        int rows = 5 * args.getLinesOutsideUnitsMax();
        List<String> lines = Lists.newArrayList();
        for (int i = 0; i < rows; i++) {
            lines.add("-export const A" + i + " = f( " + i + ");");
        }
        for (int i = 0; i < rows; i++) {
            lines.add("+export const A" + i + " = f(" + i + ");");
        }

        assertEquals(args.getLinesOutsideUnitsMax() * args.getMovedLineCoefficient(), linesPaid(outsideUnits("table.ts", rows, rows, hunk(10, 10, lines.toArray(String[]::new)))), 0.001);
    }
    /**
     * Files of changed values, new constants, re-spaced lines, removals and runs of lines moved within the file: what a
     * commit earns never passes the limit, never falls when its author writes one line more, and never falls when a
     * formatter touches a file beside it.
     */
    @Test
    void moreWorkOutsideTheUnitsNeverEarnsLess() {
        Random random = new Random(7);
        double limit = new RunArgs().getLinesOutsideUnitsMax();
        /** each of the up to five files' effort is rounded to a hundredth before linesPaid takes the discount out again */
        double rounding = 5 * 0.01 / new RunArgs().getConfigFileScoreMultiplier();
        for (int i = 0; i < 300; i++) {
            List<FileChange> files = Lists.newArrayList();
            for (int file = 0; file <= random.nextInt(3); file++) {
                files.add(table("t" + file + ".ts", random.nextInt(60), random.nextInt(60), random.nextInt(60), random.nextInt(60), random.nextInt(2) * random.nextInt(200)));
            }
            double before = linesPaid(files.toArray(FileChange[]::new));
            assertTrue(before <= limit + rounding, "paid " + before);

            files.add(table("value.ts", 1, 0, 0, 0, 0));
            double value = linesPaid(files.toArray(FileChange[]::new));
            assertTrue(value >= before - rounding, "a changed value lowered " + before + " to " + value);

            files.add(table("formatted.ts", 0, 0, 1 + random.nextInt(100), 0, 1 + random.nextInt(200)));
            double formatted = linesPaid(files.toArray(FileChange[]::new));
            assertTrue(formatted >= value - rounding, "a formatter pass lowered " + value + " to " + formatted);
        }
    }
    /** every kind of change stands in hunks of its own, and only the re-spaced run is one block, which reads as moved */
    private static FileChange table(String file, int changed, int added, int respaced, int removed, int respacedRun) {
        List<String> lines = Lists.newArrayList("--- a/File", "+++ b/File");
        int line = 1;
        for (int i = 0; i < Math.max(Math.max(changed, added), Math.max(respaced, removed)); i++) {
            String name = "export const A" + i + " = f(";
            List<List<String>> hunks = Lists.newArrayList();
            if (i < changed) {
                hunks.add(List.of("-" + name + "1);", "+" + name + "2);"));
            }
            if (i < added) {
                hunks.add(List.of("+" + name + "3);"));
            }
            if (i < respaced) {
                hunks.add(List.of("-" + name + " 4);", "+" + name + "4);"));
            }
            if (i < removed) {
                hunks.add(List.of("-" + name + "5);"));
            }
            for (List<String> hunk : hunks) {
                lines.add("@@ -" + line + " +" + line + " @@");
                lines.add(" context");
                lines.addAll(hunk);
                lines.add(" context2");
                line += 10;
            }
        }
        lines.add("@@ -" + line + " +" + line + " @@");
        lines.add(" context");
        IntStream.range(0, respacedRun).forEach(i -> lines.add("-export const R" + i + " = f( " + i + ");"));
        IntStream.range(0, respacedRun).forEach(i -> lines.add("+export const R" + i + " = f(" + i + ");"));
        return outsideUnits(file, changed + added + respaced + respacedRun, changed + respaced + removed + respacedRun, Joiner.on(StringUtils.LF).join(lines));
    }
    @Test
    void aRemovalOutsideTheUnitsEarnsTheSameWhateverElseChangedInItsFile() {
        double alone = removalEffort(table("types.ts", 0, 0, 0, 100, 0));

        assertTrue(alone > 0);
        assertEquals(alone, removalEffort(table("types.ts", 0, 0, 10, 100, 0)), 0.011, "beside re-spaced lines");
        assertEquals(alone, removalEffort(table("types.ts", 10, 0, 0, 100, 0)), 0.011, "beside changed values");
        assertEquals(alone, removalEffort(table("types.ts", 0, 150, 0, 100, 0)), 0.011, "beside more new lines than were removed");
        assertEquals(alone, removalEffort(table("types.ts", 0, 0, 0, 100, 0), table("formatted.ts", 0, 0, 1000, 0, 0)), 0.011, "a formatter pass uses up nothing of the ceiling");
    }
    @Test
    void removalsOutsideTheUnitsShareOneCeiling() {
        double ceiling = removalEffort(table("a.ts", 0, 0, 0, 1000, 0));

        assertEquals(ceiling, removalEffort(table("a.ts", 1, 0, 0, 1000, 0)), 0.011);
        assertEquals(ceiling, removalEffort(table("a.ts", 0, 0, 0, 1000, 0), table("b.ts", 1, 0, 0, 1000, 0)), 0.011);
        assertEquals(ceiling, removalEffort(table("a.ts", 1, 0, 0, 1000, 0), table("b.ts", 1, 0, 0, 1000, 0)), 0.011);
    }
    @Test
    void aRemovalBesideAChangedValueIsPaidFromTheSameCeilingAsOneThatStandsAlone() {
        double apart = effort(table("a.ts", 0, 0, 0, 300, 0), table("b.ts", 0, 0, 0, 300, 0));
        double beside = effort(table("a.ts", 0, 0, 0, 300, 0), table("b.ts", 1, 0, 0, 300, 0));
        double testApart = effort(inTests(table("a.test.ts", 0, 0, 0, 300, 0)), table("b.ts", 0, 0, 0, 300, 0));
        double testBeside = effort(inTests(table("a.test.ts", 0, 0, 0, 300, 0)), table("b.ts", 1, 0, 0, 300, 0));

        assertTrue(beside >= apart, apart + " fell to " + beside);
        assertTrue(testBeside >= testApart, testApart + " fell to " + testBeside);
        assertEquals(removalEffort(table("b.ts", 0, 0, 0, 300, 0)) / removalEffort(table("b.ts", 0, 0, 0, 300, 0), table("c.ts", 0, 0, 0, 300, 0)),
                removalEffort(table("b.ts", 1, 0, 0, 300, 0)) / removalEffort(table("b.ts", 1, 0, 0, 300, 0), table("c.ts", 0, 0, 0, 300, 0)), 0.01);
    }
    @Test
    void linesMovedOutOfAFileLeaveTheCeilingToTheOthers() {
        String[] out = IntStream.range(0, 300).mapToObj(i -> "-export const M" + i + " = g(" + i + ");").toArray(String[]::new);
        String[] in = Arrays.stream(out).map(line -> "+" + line.substring(1)).toArray(String[]::new);
        FileChange half = outsideUnits("a.ts", 0, 600, Joiner.on(StringUtils.LF).join(hunk(10, 10, out), table("a.ts", 0, 0, 0, 300, 0).getDiff().replace("--- a/File\n+++ b/File\n", "")));
        FileChange target = outsideUnits("moved.ts", 300, 0, hunk(10, 10, in));

        double alone = removalEffort(half, target, table("c.ts", 0, 0, 0, 150, 0));
        double beside = removalEffort(half, target, table("c.ts", 1, 0, 0, 150, 0));

        assertTrue(beside >= alone, alone + " fell to " + beside);
    }
    /** an interface's members have too few words for the move detector, which leaves them as removed here and written there */
    @Test
    void shortLinesMovedToAnotherFileAreNoRemoval() {
        String[] out = IntStream.range(0, 150).mapToObj(i -> "-  field" + i + ": string;").toArray(String[]::new);
        String[] in = Arrays.stream(out).map(line -> "+" + line.substring(1)).toArray(String[]::new);
        FileChange target = outsideUnits("user.ts", 150, 0, hunk(10, 10, in));

        assertEquals(0.0, removalEffort(outsideUnits("types.ts", 0, 150, hunk(10, 10, out)), target), 0.001);
        assertEquals(0.0, removalEffort(outsideUnits("types.ts", 1, 150, Joiner.on(StringUtils.LF).join(hunk(10, 10, out), "@@ -900 +900 @@", " context", "+export type { User } from './user';", " context2")), target), 0.001);
        assertTrue(removalEffort(outsideUnits("types.ts", 0, 150, hunk(10, 10, out))) > 0, "gone for good");
    }
    /** each entry joined from four lines into one, in a block too long to compare word by word */
    @Test
    void aFormatterPassTooLongToCompareIsNoRemoval() {
        List<String> lines = Lists.newArrayList();
        IntStream.range(0, 1000).forEach(i -> lines.addAll(List.of("-  {", "-    id: " + i + ",", "-    name: 'n" + i + "',", "-  },")));
        IntStream.range(0, 1000).forEach(i -> lines.add("+  { id: " + i + ", name: 'n" + i + "' },"));

        assertEquals(0.0, removalEffort(outsideUnits("table.ts", 1000, 4000, hunk(10, 10, lines.toArray(String[]::new)))), 0.001);
    }
    @Test
    void aRemovalIsPaidInARenamedFileToo() {
        double alone = removalEffort(table("model.ts", 0, 0, 0, 100, 0));

        assertEquals(alone, removalEffort(renamed(table("model.ts", 0, 0, 1, 100, 0))), 0.011);
        assertEquals(alone, removalEffort(renamed(table("model.ts", 0, 0, 0, 100, 0))), 0.011);
    }
    @Test
    void moreWorkBesideARemovalNeverEarnsLess() {
        Random random = new Random(11);
        for (int i = 0; i < 60; i++) {
            int removed = 1 + random.nextInt(800);
            FileChange other = table("other.ts", random.nextInt(2), random.nextInt(60), random.nextInt(60), random.nextInt(800), 0);
            double alone = effort(table("types.ts", 0, 0, 0, removed, 0), other);
            double respaced = effort(table("types.ts", 0, 0, 1 + random.nextInt(200), removed, random.nextInt(2) * random.nextInt(200)), other);
            double changed = effort(table("types.ts", 1 + random.nextInt(60), random.nextInt(60), 0, removed, 0), other);

            assertTrue(respaced >= alone - 0.05, "re-spaced lines lowered " + alone + " to " + respaced);
            assertTrue(changed >= alone - 0.05, "changed values lowered " + alone + " to " + changed);
        }
    }
    @Test
    void aFileThatLostNoLineShowsNoRemoval() {
        assertEquals(1, blocksOf(scored(table("limits.ts", 3, 2, 4, 0, 0))).size());
    }
    /** a thousand re-spaced lines, ten apart so none reads as moved, beside one changed value */
    @Test
    void theFiguresBesideTheScoreCountTheLinesPaidFor() {
        LlmScoringResponse response = scored(table("formatted.ts", 0, 0, 1000, 0, 0), table("limits.ts", 1, 0, 0, 0, 0));

        assertEquals(1, response.getEffortBreakdown().getVolumeScore().getLinesModified());
        Map<String, Double> scaledLines = response.getEffortBreakdown().getFileEfforts().stream()
                .flatMap(file -> file.getCodeBlockEfforts().stream().map(block -> Pair.of(file.getFile(), block.getScaledLines())))
                .collect(Collectors.toMap(Pair::getLeft, Pair::getRight));
        assertEquals(Map.of("formatted.ts", 0.0, "limits.ts", 1.0), scaledLines);
    }
    @Test
    void aTableMovedToAnotherFileEarnsWhatItEarnsMovedWithinItsOwn() {
        int rows = 20;
        String[] removed = IntStream.range(0, rows).mapToObj(i -> "-export const ROW" + i + " = f(" + i + ", 'row');").toArray(String[]::new);
        String[] added = IntStream.range(0, rows).mapToObj(i -> "+export const ROW" + i + " = f(" + i + ", 'row');").toArray(String[]::new);
        String value = hunk(10, 10, "-export const LIMIT = 1;", "+export const LIMIT = 2;");
        String out = Joiner.on(StringUtils.LF).join("@@ -40 +40 @@", " context", (Object[]) removed);
        String in = Joiner.on(StringUtils.LF).join("@@ -90 +70 @@", " context", (Object[]) added);

        double moved = 1.0 + rows * new RunArgs().getMovedLineCoefficient();
        assertEquals(moved, linesPaid(outsideUnits("a.ts", 1 + rows, 1 + rows, Joiner.on(StringUtils.LF).join(value, out, in))), 0.04);
        assertEquals(moved, linesPaid(outsideUnits("a.ts", 1, 1 + rows, Joiner.on(StringUtils.LF).join(value, out)), outsideUnits("b.ts", rows, 0, hunk(10, 10, added))), 0.04);
    }
    /** a test file is paid at a fraction, so what the limit took from the constants for the fixture would be lost */
    @Test
    void movedLinesOfATestFileTakeNothingFromTheConstantsBesideThem() {
        int limit = new RunArgs().getLinesOutsideUnitsMax();
        FileChange constants = table("constants.ts", 0, limit, 0, 0, 0);
        FileChange fixture = table("fixture.ts", 0, 0, 0, 0, 8 * limit);
        fixture.setTest(true);

        assertEquals(limit, linesPaid(constants), 0.04);
        assertEquals(limit, linesPaid(constants, fixture), 0.04);
    }
    /** the few new lines are too many to compare with a table this long, and too few to hold it */
    @Test
    void aFewLinesWrittenInPlaceOfALongTableLeaveItARemoval() {
        String[] table = IntStream.range(0, 2_000).mapToObj(i -> "-  { id: " + i + ", name: 'n" + i + "' },").toArray(String[]::new);
        String[] written = IntStream.range(0, 30).mapToObj(i -> "+export const LOADER_" + i + " = load(" + i + ", { retry: true });").toArray(String[]::new);

        double alone = removalEffort(outsideUnits("table.ts", 0, table.length, hunk(10, 10, table)));
        double replaced = removalEffort(outsideUnits("table.ts", written.length, table.length, hunk(10, 10, ArrayUtils.addAll(table, written))));

        assertEquals(alone, replaced, alone * 0.05);
    }
    @Test
    void bracketsOfUnrelatedNewCodeDoNotTurnARemovalIntoAMove() {
        List<String> removed = Lists.newArrayList();
        List<String> written = Lists.newArrayList();
        for (int i = 0; i < 40; i++) {
            removed.addAll(List.of("-interface Old" + i + " {", "-  id: string;", "-}"));
            written.addAll(List.of("+function run" + i + "() {", "+  step" + i + "();", "+}"));
        }
        FileChange types = outsideUnits("types.ts", 0, removed.size(), hunk(10, 10, removed.toArray(String[]::new)));
        FileChange service = outsideUnits("service.ts", written.size(), 0, hunk(10, 10, written.toArray(String[]::new)));

        assertEquals(removalEffort(types), removalEffort(types, service), 0.001);
    }
    @Test
    void sortingTablesOfShortLinesIsNoRemoval() {
        List<String> lines = Lists.newArrayList();
        IntStream.range(0, 50).forEach(i -> lines.addAll(List.of("-  k" + i + ",", " context" + i, "+  k" + (49 - i) + ",", " more" + i)));
        String diff = hunk(10, 10, lines.toArray(String[]::new));

        assertEquals(0.0, removalEffort(outsideUnits("en.ts", 50, 50, diff), outsideUnits("de.ts", 50, 50, diff)), 0.001);
    }
    /** the brackets go with the lines they enclose, though the move detector confirms only some of these */
    @Test
    void nestedCodeMovedAndAdaptedIsNoRemoval() {
        List<String> out = Lists.newArrayList();
        List<String> in = Lists.newArrayList();
        for (int i = 0; i < 20; i++) {
            out.addAll(List.of("-  for (const item of props.list" + i + ") {", "-    if (item.ok" + i + " && props.id) {", "-      run(item);", "-    }", "-  }"));
            in.addAll(List.of("+  for (const item of channel.props.list" + i + ") {", "+    if (item.ok" + i + " && channel.props.id) {", "+      run(item);", "+    }", "+  }"));
        }

        assertEquals(0.0, removalEffort(outsideUnits("a.ts", 0, 100, hunk(10, 10, out.toArray(String[]::new))),
                outsideUnits("b.ts", 100, 0, hunk(10, 10, in.toArray(String[]::new)))), 0.001);
    }
    @Test
    void valuesChangedInOneFileAreNoMoveOfTheSameValuesRemovedFromAnother() {
        List<String> renumbered = Lists.newArrayList();
        IntStream.rangeClosed(1, 50).forEach(i -> renumbered.addAll(List.of("-  id: " + i + ",", "+  id: " + (i + 1) + ",", " context" + i)));
        FileChange legacy = outsideUnits("legacy.ts", 0, 50, hunk(10, 10, IntStream.rangeClosed(1, 50).mapToObj(i -> "-  id: " + i + ",").toArray(String[]::new)));

        assertEquals(removalEffort(legacy), removalEffort(legacy, outsideUnits("a.ts", 50, 50, hunk(10, 10, renumbered.toArray(String[]::new)))), 0.5);
    }
    /** the moved lines of the production file shrink its own pay, so a part of the ceiling stays free */
    @Test
    void aRemovalInATestFileIsPaidFromWhatTheOthersWerePaid() {
        String[] out = IntStream.range(0, 400).mapToObj(i -> "-export const M" + i + " = g(" + i + ");").toArray(String[]::new);
        String[] in = Arrays.stream(out).map(line -> "+" + line.substring(1)).toArray(String[]::new);
        FileChange half = outsideUnits("a.ts", 0, 800, Joiner.on(StringUtils.LF).join(hunk(10, 10, out), table("a.ts", 0, 0, 0, 400, 0).getDiff().replace("--- a/File\n+++ b/File\n", "")));
        FileChange target = outsideUnits("moved.ts", 400, 0, hunk(10, 10, in));

        assertTrue(removalEffort(half, target, inTests(table("b.test.ts", 1, 0, 0, 150, 0))) > removalEffort(half, target) + 1.0);
    }
    @Test
    void aLongTextInAnotherScriptIsARemovalToo() {
        String[] text = IntStream.range(0, 1_000).mapToObj(i -> "-  Перевірка рядка номер слово " + "текст ".repeat(6) + i).toArray(String[]::new);
        String[] written = IntStream.range(0, 30).mapToObj(i -> "+export const LOADER_" + i + " = load(" + i + ", { retry: true });").toArray(String[]::new);

        double alone = removalEffort(outsideUnits("content.ts", 0, text.length, hunk(10, 10, text)));

        assertEquals(alone, removalEffort(outsideUnits("content.ts", written.length, text.length, hunk(10, 10, ArrayUtils.addAll(text, written)))), alone * 0.05);
    }
    @Test
    void linesMovedOutOfOneFileTakeNothingFromARemovalInAnother() {
        String[] out = IntStream.range(0, 300).mapToObj(i -> "-export const M" + i + " = g(" + i + ");").toArray(String[]::new);
        String[] in = Arrays.stream(out).map(line -> "+" + line.substring(1)).toArray(String[]::new);
        FileChange removal = table("c.ts", 1, 0, 0, 150, 0);

        assertEquals(removalEffort(removal), removalEffort(removal, outsideUnits("a.ts", 0, out.length, hunk(10, 10, out)), outsideUnits("b.ts", in.length, 0, hunk(10, 10, in))), 0.011);
    }
    @Test
    void aValueChangedInOneFileLeavesTheRemovalInAnotherAsItWas() {
        String[] out = IntStream.range(0, 300).mapToObj(i -> "-    registry.register(handler" + i + ", priority);").toArray(String[]::new);
        String[] in = Arrays.stream(out).map(line -> "+" + line.substring(1)).toArray(String[]::new);
        String[] gone = IntStream.range(0, 300).mapToObj(i -> "-    legacy.stop(worker" + i + ", timeout);").toArray(String[]::new);
        FileChange half = outsideUnits("A.java", 0, 600, Joiner.on(StringUtils.LF).join(hunk(10, 10, out), "@@ -900,302 +600,2 @@", " context", Joiner.on(StringUtils.LF).join(gone), " context2"));
        FileChange target = outsideUnits("B.java", 300, 0, hunk(10, 10, in));

        double alone = removalEffort(half, target);

        assertTrue(alone > 0);
        assertEquals(alone, removalEffort(half, target, table("limits.ts", 1, 0, 0, 0, 0)), 0.011);
        assertEquals(alone, removalEffort(half, target, table("limits.ts", 1, 0, 0, 1, 0)), alone * 0.05);
    }
    /** test code is paid less, so what it takes from the ceiling must not be taken from production code */
    @Test
    void aRemovalBesideAChangeInATestFileTakesNothingFromProductionCode() {
        FileChange production = table("a.ts", 0, 0, 0, 450, 0);

        double before = effort(production, inTests(table("fixtures.test.ts", 1, 0, 0, 0, 0)));
        double after = effort(production, inTests(table("fixtures.test.ts", 1, 0, 0, 450, 0)));

        assertTrue(after >= before - 0.01, before + " fell to " + after);
    }
    @Test
    void codeOutsideTheUnitsIsPaidUpToTheLimit() {
        int limit = new RunArgs().getLinesOutsideUnitsMax();
        List<String> lines = Lists.newArrayList();
        for (int i = 0; i < 3 * limit; i++) {
            lines.add("+export const A" + i + " = " + i + ";");
        }

        assertEquals(limit, linesPaid(outsideUnits("table.ts", lines.size(), 0, hunk(10, 10, lines.toArray(String[]::new)))), 0.001);
    }
    @Test
    void aPairInsideANestedBlockCollapsesOnlyThere() {
        CodeBlockEffort outer = blockEffort("Foo.java", "outer", /*effLinesChanged*/ 1, /*bodyStart*/ 1, /*bodyEnd*/ 50, /*bodyCodeLines*/ 50);
        CodeBlockEffort inner = blockEffort("Foo.java", "createInstance", /*effLinesChanged*/ 2, /*bodyStart*/ 10, /*bodyEnd*/ 20, /*bodyCodeLines*/ 11);
        LlmScoringResponse response = new LlmScoringResponse();

        new FinalScoreCalculator(new RunArgs(), NoopLog.INSTANCE).applyRules(response, scoresWithBlocks("Foo.java", outer, inner), requestWithFileChangeAndDiff("Foo.java", 1, 1, hunk(14, 14, "-a(1);", "+a(2);")), noBugs());

        assertEquals(List.of(1, 1), blocksOf(response).stream().map(LlmScoringResponse.CodeBlockEffortView::getEffectiveLinesChanged).toList(),
                "the enclosing block keeps its count, and the innermost one goes from 2 to 1");
    }
    /** 2 moved lines, 1 deleted and 1 added alone: 4 moved sides × 0.25/2 + 2 = 2.5 effective of 6 raw lines */
    @Test
    void movedLinesCostTheirCoefficient() {
        LlmScoringRequest request = requestWithFileChangeAndDiff("Foo.java", 3, 3, Joiner.on(StringUtils.LF).join(MOVE_DIFF,
                "@@ -50,3 +50,2 @@", " context", "-a(1);", " context2",
                "@@ -70,2 +69,3 @@", " context", "+b(1);", " context2"));
        LlmScoringResponse response = labelled(routine("Foo.java", "doStuff()"));

        new FinalScoreCalculator(new RunArgs(), NoopLog.INSTANCE).applyRules(response, scoresWithFileEffort("Foo.java", 100.0), request, noBugs());

        LlmScoringResponse.VolumeScore vs = response.getEffortBreakdown().getVolumeScore();
        assertEquals(6, vs.getLinesChangedRaw());
        assertEquals(3, vs.getLinesChangedAdjusted());
        assertEquals(4, vs.getMovedLinesDiscounted());
        assertEquals(100.0 * 2.5 / 6, vs.getBlockEffortSum(), 0.1);

        FileDiffClassification entry = response.getEffortBreakdown().getDiffClassification().getPerFile().getFirst();
        assertEquals(List.of(11, 12), entry.getMovedDeleted());
        assertEquals(List.of(29, 30), entry.getMovedAdded());
        assertEquals(4, entry.getMovedLines());
        assertEquals(4, response.getEffortBreakdown().getDiffClassification().getMovedLines());
    }
    @Test
    void withMoveDetectionOffNoLineIsMoved() {
        RunArgs args = new RunArgs();
        args.setMoveDetectionEnabled(false);
        LlmScoringResponse response = labelled(routine("Foo.java", "doStuff()"));

        new FinalScoreCalculator(args, NoopLog.INSTANCE).applyRules(response, scoresWithFileEffort("Foo.java", 100.0), requestWithFileChangeAndDiff("Foo.java", 2, 2, MOVE_DIFF), noBugs());

        assertEquals(0, response.getEffortBreakdown().getVolumeScore().getMovedLinesDiscounted());
        assertEquals(100.0, response.getEffortBreakdown().getVolumeScore().getBlockEffortSum(), 0.001);
    }
    /** one line moved between two production files is 0.25 of a line, which must not read as an empty change */
    @Test
    void aMovedOnlyCommitReportsAtLeastOneLine() {
        FileChange from = fileChange("Bar.java", 0, 1, true);
        from.setDiff(hunk(10, 10, "-registry.register(handler, priority);"));
        FileChange to = fileChange("Foo.java", 1, 0, true);
        to.setDiff(hunk(30, 30, "+registry.register(handler, priority);"));

        LlmScoringResponse.VolumeScore vs = volumeOf(scoresWithFileEffort("Foo.java", 100.0), requestWithFileChanges(from, to));

        assertEquals(2, vs.getMovedLinesDiscounted());
        assertEquals(1, vs.getLinesChangedAdjusted());
    }
    private static LlmScoringResponse.VolumeScore volumeOf(PreComputedScores preComputed, LlmScoringRequest request) {
        LlmScoringResponse response = labelled(routine("Foo.java", "doStuff()"));
        new FinalScoreCalculator(new RunArgs(), NoopLog.INSTANCE).applyRules(response, preComputed, request, noBugs());
        return response.getEffortBreakdown().getVolumeScore();
    }
    private static List<LlmScoringResponse.CodeBlockEffortView> blocksOf(LlmScoringResponse response) {
        return response.getEffortBreakdown().getFileEfforts().getFirst().getCodeBlockEfforts();
    }
    private static FileChange outsideUnits(String file, int linesAdded, int linesDeleted, String diff) {
        FileChange toReturn = fileChange(file, linesAdded, linesDeleted, true);
        toReturn.setChangeType(LlmScoringRequest.FileChangeType.MODIFIED);
        toReturn.setLineFilter(FileKinds.of(file).orElseThrow().getLineFilter());
        toReturn.setDiff(diff);
        return toReturn;
    }
    /** how many lines the files' scored effort pays for, removals aside, the discount and the modify multiplier taken out */
    private static double linesPaid(FileChange... files) {
        return effort(Operation.MODIFY, files) / new RunArgs().getConfigFileScoreMultiplier();
    }
    private static FileChange inTests(FileChange file) {
        file.setTest(true);
        return file;
    }
    private static FileChange renamed(FileChange file) {
        file.setChangeType(LlmScoringRequest.FileChangeType.RENAMED);
        return file;
    }
    private static DriverScaler evenScaler() {
        return DriverScaler.of(IntStream.rangeClosed(1, 100).mapToObj(i -> new DriverScaler.Sample(i, i, i)).toList());
    }
    private static double removalEffort(FileChange... files) {
        return effort(Operation.DELETE, files);
    }
    private static double effort(FileChange... files) {
        return effort(Operation.MODIFY, files) + effort(Operation.DELETE, files);
    }
    private static double effort(Operation operation, FileChange... files) {
        return scored(files).getEffortBreakdown().getFileEfforts().stream()
                .flatMap(file -> file.getCodeBlockEfforts().stream())
                .filter(block -> operation.name().equalsIgnoreCase(block.getOperation()))
                .mapToDouble(LlmScoringResponse.CodeBlockEffortView::getEffort)
                .sum();
    }
    private static LlmScoringResponse scored(FileChange... files) {
        RunArgs args = new RunArgs();
        args.setModifyMultiplierBase(1.0);
        args.setModifyMultiplierScale(0.0);
        LlmScoringRequest request = LlmScoringRequest.builder()
                .changeSummary(ChangeSummary.builder().totalFilesChanged(files.length).build())
                .codeBlockChanges(List.of())
                .fileChanges(List.of(files))
                .projectTotalStatements(1000)
                .projectTotalMethods(100)
                .methodScalerProd(evenScaler())
                .methodScalerTest(evenScaler())
                .methodCapQuantileProd(20)
                .methodCapQuantileTest(20)
                .build();
        LlmScoringResponse response = new LlmScoringResponse();
        new FinalScoreCalculator(args, NoopLog.INSTANCE).applyRules(response, new VolumeScoreCalculator(args).calculate(request), request, noBugs());
        return response;
    }
    private static LlmScoringResponse architectureImpact(int score) {
        LlmScoringResponse toReturn = new LlmScoringResponse();
        toReturn.setQualityDimensions(LlmScoringResponse.QualityDimensions.builder().architectureImpact(dimension(score)).build());
        return toReturn;
    }
    /** one hunk whose first line is context, so its first changed lines are the ones after the given old and new line */
    private static String hunk(int oldLine, int newLine, String... changed) {
        return Joiner.on(StringUtils.LF).join("--- a/File", "+++ b/File", "@@ -" + oldLine + " +" + newLine + " @@", " context", Joiner.on(StringUtils.LF).join(changed), " context2");
    }
    @Test
    void perBlockCategoryWeightsEffortIndependentOfVolume() {
        RunArgs args = new RunArgs();

        double intricateScore = scoreWithCategory(args, CodeBlockCategory.INTRICATE);
        double mechanicalScore = scoreWithCategory(args, CodeBlockCategory.MECHANICAL);

        assertTrue(intricateScore > mechanicalScore,
                "an INTRICATE block must earn more effort than the same block labelled MECHANICAL");

        double expectedIntricate = Math.round(
                Math.pow(100.0 * args.getCategoryIntricateCoeff(), args.getVolumeExponent()));
        assertEquals(expectedIntricate, intricateScore, 0.001,
                "category coefficient multiplies per-block effort before the volume power-law");
    }
    private static double scoreWithCategory(RunArgs args, CodeBlockCategory category) {
        FinalScoreCalculator calculator = new FinalScoreCalculator(args, NoopLog.INSTANCE);
        LlmScoringResponse response = new LlmScoringResponse();
        response.setBlockCategories(List.of(CodeBlockCategoryView.builder()
                .file("Foo.java").signature("doStuff()").category(category).build()));

        calculator.applyRules(response, scoresWithFileEffort("Foo.java", 100.0), unmeasured(), noBugs());
        return response.getScore();
    }
    @Test
    void omittedNewBlockDefaultsToMechanical() {
        RunArgs args = new RunArgs();
        FinalScoreCalculator calculator = new FinalScoreCalculator(args, NoopLog.INSTANCE);

        // NEW block the LLM returned no category for at all
        LlmScoringResponse response = new LlmScoringResponse();
        calculator.applyRules(response, scoresWithFileEffort("Foo.java", 100.0, Operation.NEW), unmeasured(), noBugs());

        double expected = Math.round(Math.pow(100.0 * args.getCategoryMechanicalCoeff(), args.getVolumeExponent()));
        assertEquals(expected, response.getScore(), 0.001,
                "an uncategorized NEW block must fall back to the mechanical coefficient, not neutral 1.0");
    }
    @Test
    void explicitCategoryOverridesOmittedNewDefault() {
        RunArgs args = new RunArgs();
        FinalScoreCalculator calculator = new FinalScoreCalculator(args, NoopLog.INSTANCE);

        LlmScoringResponse response = new LlmScoringResponse();
        response.setBlockCategories(List.of(CodeBlockCategoryView.builder()
                .file("Foo.java").signature("doStuff()").category(CodeBlockCategory.SUBSTANTIVE).build()));
        calculator.applyRules(response, scoresWithFileEffort("Foo.java", 100.0, Operation.NEW), unmeasured(), noBugs());

        double expected = Math.round(Math.pow(100.0 * args.getCategorySubstantiveCoeff(), args.getVolumeExponent()));
        assertEquals(expected, response.getScore(), 0.001,
                "an explicit SUBSTANTIVE label must win over the omitted-NEW mechanical default");
    }
    @Test
    void omittedModifyBlockAlsoDefaultsToMechanical() {
        RunArgs args = new RunArgs();
        FinalScoreCalculator calculator = new FinalScoreCalculator(args, NoopLog.INSTANCE);

        /**
         * omission tracks how many blocks the model was asked to label, not what the block contains, so
         * MODIFY cannot keep the neutral 1.0 it used to: that coupled the score to the model's verbosity
         */
        LlmScoringResponse response = new LlmScoringResponse();
        calculator.applyRules(response, scoresWithFileEffort("Foo.java", 100.0, Operation.MODIFY), unmeasured(), noBugs());

        double expected = Math.round(Math.pow(100.0 * args.getCategoryMechanicalCoeff(), args.getVolumeExponent()));
        assertEquals(expected, response.getScore(), 0.001,
                "an uncategorized MODIFY block falls back to the empirical prior, not neutral 1.0");
    }
    @Test
    void explicitRoutineOnModifyOverridesTheMechanicalFallback() {
        RunArgs args = new RunArgs();
        FinalScoreCalculator calculator = new FinalScoreCalculator(args, NoopLog.INSTANCE);

        LlmScoringResponse response = new LlmScoringResponse();
        response.setBlockCategories(List.of(CodeBlockCategoryView.builder()
                .file("Foo.java").signature("doStuff()").category(CodeBlockCategory.ROUTINE).build()));
        calculator.applyRules(response, scoresWithFileEffort("Foo.java", 100.0, Operation.MODIFY), unmeasured(), noBugs());

        double expected = Math.round(Math.pow(100.0 * args.getCategoryRoutineCoeff(), args.getVolumeExponent()));
        assertEquals(expected, response.getScore(), 0.001,
                "an explicit judgement always wins over the fallback, including when it is the neutral one");
    }
    @Test
    void degradedModeFloorsUncategorizedModifyBlocksToo() {
        RunArgs args = new RunArgs();
        FinalScoreCalculator calculator = new FinalScoreCalculator(args, NoopLog.INSTANCE);

        LlmScoringResponse response = new LlmScoringResponse();
        calculator.applyRules(response, scoresWithFileEffort("Foo.java", 100.0, Operation.MODIFY), degradedRequest(), noBugs());

        double expected = Math.round(Math.pow(100.0 * args.getCategoryMechanicalCoeff(), args.getVolumeExponent()));
        assertEquals(expected, response.getScore(), 0.001,
                "a build failure must never buy the neutral 1.0 a built commit would have floored to 0.7");
    }
    @Test
    void deletionBlockIsChargedAsMechanical() {
        RunArgs args = new RunArgs();
        FinalScoreCalculator calculator = new FinalScoreCalculator(args, NoopLog.INSTANCE);

        // a deletion block is never offered to the LLM, so it can only ever be uncategorized
        LlmScoringResponse response = new LlmScoringResponse();
        calculator.applyRules(response, scoresWithDeletionBlock("Gone.java", 100.0), unmeasured(), noBugs());

        double expected = Math.round(Math.pow(100.0 * args.getCategoryMechanicalCoeff(), args.getVolumeExponent()));
        assertEquals(expected, response.getScore(), 0.001,
                "removing code is mechanical work and must carry the mechanical coefficient, not neutral 1.0");
    }
    @Test
    void degradedModeStillChargesDeletionBlocksAsMechanical() {
        RunArgs args = new RunArgs();
        FinalScoreCalculator calculator = new FinalScoreCalculator(args, NoopLog.INSTANCE);

        // unlike the NEW floor, there is no parsed/unparsed asymmetry to protect: no deletion is ever categorized
        LlmScoringResponse response = new LlmScoringResponse();
        calculator.applyRules(response, scoresWithDeletionBlock("Gone.java", 100.0), degradedRequest(), noBugs());

        double expected = Math.round(Math.pow(100.0 * args.getCategoryMechanicalCoeff(), args.getVolumeExponent()));
        assertEquals(expected, response.getScore(), 0.001,
                "the deletion coefficient applies in degraded mode too");
    }
    @Test
    void degradedModeFloorsUncategorizedNewBlocksToo() {
        RunArgs args = new RunArgs();
        FinalScoreCalculator calculator = new FinalScoreCalculator(args, NoopLog.INSTANCE);

        LlmScoringResponse response = new LlmScoringResponse();
        calculator.applyRules(response, scoresWithFileEffort("Foo.java", 100.0, Operation.NEW), degradedRequest(), noBugs());

        double expected = Math.round(Math.pow(100.0 * args.getCategoryMechanicalCoeff(), args.getVolumeExponent()));
        assertEquals(expected, response.getScore(), 0.001,
                "degraded scoring is meant to be conservative, so a NEW block cannot escape the floor either");
    }
    @Test
    void degradedUnparsedSourceFileIsFlooredLikeAParsedBlock() {
        RunArgs args = new RunArgs();
        FinalScoreCalculator calculator = new FinalScoreCalculator(args, NoopLog.INSTANCE);

        /**
         * the synthetic block a degraded run creates for a file the index could not parse carries no
         * signature, so it could never be labelled. flooring it alongside the parsed blocks is what keeps
         * the floor from inverting scoring between parsed and unparsed files inside one commit
         */
        LlmScoringResponse response = new LlmScoringResponse();
        calculator.applyRules(response, scoresWithUnparsedSourceFile("Unparsed.java", 100.0), degradedRequest(), noBugs());

        double expected = Math.round(Math.pow(100.0 * args.getCategoryMechanicalCoeff(), args.getVolumeExponent()));
        assertEquals(expected, response.getScore(), 0.001,
                "an unparsed source file is the least understood work in the commit, so it cannot stay neutral");
    }
    @Test
    void aRespacedLineLeavesTheBlockWhereItWasCountedEvenBelowAddedLines() {
        RunArgs args = new RunArgs();
        FinalScoreCalculator calculator = new FinalScoreCalculator(args, NoopLog.INSTANCE);
        PreComputedScores preComputed = scoresWithBlockBody("Foo.java", 100.0, 2, 55, 67, 13);
        LlmScoringRequest request = requestWithFileChangeAndDiff("Foo.java", 1, 1, Joiner.on(StringUtils.LF).join(
                "--- a/Foo.java",
                "+++ b/Foo.java",
                "@@ -30,3 +60,3 @@",
                " context",
                "-return  process(a,b);",
                "+return process(a, b);",
                " context2"));
        LlmScoringResponse response = labelled(routine("Foo.java", "doStuff()"));

        calculator.applyRules(response, preComputed, request, noBugs());

        LlmScoringResponse.CodeBlockEffortView block = response.getEffortBreakdown().getFileEfforts().get(0).getCodeBlockEfforts().get(0);
        assertEquals(0, block.getEffectiveLinesChanged(),
                "both sides of a cosmetic line leave the block, the deleted one placed by its new-file anchor 61, not its old-file 31");
    }
    @Test
    void aRespacedLineInANewNestedUnitLeavesTheEnclosingUnitAlone() {
        RunArgs args = new RunArgs();
        FinalScoreCalculator calculator = new FinalScoreCalculator(args, NoopLog.INSTANCE);
        CodeBlockEffort outer = blockEffort("Foo.java", "outer", Operation.MODIFY, 3, 55, 67, 13);
        CodeBlockEffort run = blockEffort("Foo.java", "run", Operation.NEW, 0, 59, 63, 5);
        LlmScoringRequest request = requestWithFileChangeAndDiff("Foo.java", 1, 1, Joiner.on(StringUtils.LF).join(
                "--- a/Foo.java",
                "+++ b/Foo.java",
                "@@ -30,3 +60,3 @@",
                " context",
                "-return  process(a,b);",
                "+return process(a, b);",
                " context2"));
        LlmScoringResponse response = labelled(routine("Foo.java", "doStuff()"));

        calculator.applyRules(response, scoresWithBlocks("Foo.java", outer, run), request, noBugs());

        List<LlmScoringResponse.CodeBlockEffortView> blocks = response.getEffortBreakdown().getFileEfforts().get(0).getCodeBlockEfforts();
        assertEquals(3, blocks.get(0).getEffectiveLinesChanged(), "the deleted side is anchored in NEW run(), whose lines outer never counted");
        assertEquals(0.3, blocks.get(0).getChangeRatio(), "outer's ratio is unchanged with its counted lines");
        assertEquals(0, blocks.get(1).getEffectiveLinesChanged(), "the added side lies in the NEW run(), which counted none, and outer never counted it");
    }
    @Test
    void applyRulesConfirmsARelocatedRunAndComputesTheMultiplier() {
        String moveDiff = Joiner.on(StringUtils.LF).join(
                "--- a/Foo.java",
                "+++ b/Foo.java",
                "@@ -10,4 +10,2 @@",
                " context",
                "-registry.register(handler, priority);",
                "-registry.start(handler, timeout);",
                " context2",
                "@@ -30,2 +28,4 @@",
                " context3",
                "+registry.register(handler, priority);",
                "+registry.start(handler, timeout);",
                " context4");
        RunArgs args = new RunArgs();
        FinalScoreCalculator calculator = new FinalScoreCalculator(args, NoopLog.INSTANCE);
        LlmScoringRequest request = requestWithFileChangeAndDiff("Foo.java", 2, 2, moveDiff);
        request.setCoverage(LlmScoringRequest.CoverageInfo.builder().changedLineCoverage(95.0).build());
        LlmScoringResponse response = new LlmScoringResponse();

        calculator.applyRules(response, scoresWithFileEffort("Foo.java", 100.0), request, noBugs());

        assertEquals(List.of("M1", "M2"), response.getEffortBreakdown().getDiffClassification().getConfirmedMoveIds());
        assertEquals(4, response.getEffortBreakdown().getVolumeScore().getMovedLinesDiscounted());
        assertEquals(1.0 + args.getCoverageExcellentBonus(), response.getQualityMultiplier().getFinalMultiplier(), 1e-9);
        assertNotNull(response.getRiskAssessment(), "the risk formula still runs");
    }
    /** a lone line that reappears in the same file is a repeated fragment, not a relocated body */
    @Test
    void applyRulesLeavesALoneSameFileMatchUnconfirmed() {
        String moveDiff = Joiner.on(StringUtils.LF).join(
                "--- a/Foo.java",
                "+++ b/Foo.java",
                "@@ -10,3 +10,1 @@",
                " context",
                "-registry.register(handler, priority);",
                " context2",
                "@@ -30,1 +28,3 @@",
                " context3",
                "+registry.register(handler, priority);",
                " context4");
        FinalScoreCalculator calculator = new FinalScoreCalculator(new RunArgs(), NoopLog.INSTANCE);
        LlmScoringResponse response = new LlmScoringResponse();

        calculator.applyRules(response, scoresWithFileEffort("Foo.java", 100.0), requestWithFileChangeAndDiff("Foo.java", 1, 1, moveDiff), noBugs());

        assertTrue(response.getEffortBreakdown().getDiffClassification().getConfirmedMoveIds().isEmpty());
        assertEquals(0, response.getEffortBreakdown().getVolumeScore().getMovedLinesDiscounted());
    }
    /** a lone line deleted from a test and added to production code repeats it by chance; between two production files it moved */
    @Test
    void applyRulesConfirmsALoneCrossFileMatchOnlyOnOneSideOfTheTests() {
        FileChange from = fileChange("FooTest.java", 0, 1, true);
        from.setDiff(Joiner.on(StringUtils.LF).join("--- a/FooTest.java", "+++ b/FooTest.java", "@@ -10,3 +10,2 @@", " context", "-registry.register(handler, priority);", " context2"));
        FileChange to = fileChange("Foo.java", 1, 0, true);
        to.setDiff(Joiner.on(StringUtils.LF).join("--- a/Foo.java", "+++ b/Foo.java", "@@ -30,2 +30,3 @@", " context3", "+registry.register(handler, priority);", " context4"));
        FinalScoreCalculator calculator = new FinalScoreCalculator(new RunArgs(), NoopLog.INSTANCE);

        from.setTest(true);
        LlmScoringResponse acrossTests = new LlmScoringResponse();
        calculator.applyRules(acrossTests, scoresWithFileEffort("Foo.java", 100.0), requestWithFileChanges(from, to), noBugs());
        assertTrue(acrossTests.getEffortBreakdown().getDiffClassification().getConfirmedMoveIds().isEmpty(), "test line repeated in production code");

        from.setTest(false);
        LlmScoringResponse betweenProduction = new LlmScoringResponse();
        calculator.applyRules(betweenProduction, scoresWithFileEffort("Foo.java", 100.0), requestWithFileChanges(from, to), noBugs());
        assertEquals(List.of("M1"), betweenProduction.getEffortBreakdown().getDiffClassification().getConfirmedMoveIds());
    }
    @Test
    void movedInvocationsDiscountBillingAndDestinationBlocks() {
        RunArgs args = new RunArgs();
        FinalScoreCalculator calculator = new FinalScoreCalculator(args, NoopLog.INSTANCE);
        // deleted line anchors at new-file 11 (inside "billed"), re-added at 29 and 30 (inside "destination")
        CodeBlockEffort billed = invocationBlock("Foo.java", "billed", Operation.MODIFY, /*billedInvocations*/ 4,
                /*scaledLines*/ 6.0, /*scaledInvocations*/ 8.0, /*bodyStart*/ 1, /*bodyEnd*/ 20, /*bodyCodeLines*/ 20);
        CodeBlockEffort destination = invocationBlock("Foo.java", "destination", Operation.MODIFY, 2,
                6.0, 4.0, 25, 35, 11);
        PreComputedScores preComputed = scoresWithBlocks("Foo.java", billed, destination);
        LlmScoringRequest request = requestWithFileChangeAndDiff("Foo.java", 2, 2, MOVE_DIFF);
        LlmScoringResponse response = new LlmScoringResponse();
        // explicit ROUTINE on both blocks isolates the moved-invocation discount from the mechanical fallback
        response.setBlockCategories(List.of(routine("Foo.java", "billed()"), routine("Foo.java", "destination()")));

        calculator.applyRules(response, preComputed, request, noBugs());

        /**
         * fileFactor = 4 moved lines × 0.25/2 / 4 raw = 0.125. Each component carries its driver weight,
         * so the factor is exactly the driver recomputed without the moved share over the driver.
         * billed: driver (6 + 0.5×8)/1.5 = 6.667; the moved line's 1 call scales by invFactor 8/4 = 2,
         * so factor (6 + 0.5×8 − 0.5×2×0.875)/(6 + 0.5×8) = 0.9125. destination: driver
         * (6 + 0.5×4)/1.5 = 5.333, factor (8 − 0.875)/8 = 0.890625.
         * sum = 6.667×0.125×0.9125 + 5.333×0.125×0.890625 = 1.354167, stored rounded to two decimals
         * (RunArgs.SCORE_PRECISION), hence the half-step tolerance; an unweighted factor would give 1.279.
         */
        LlmScoringResponse.VolumeScore vs = response.getEffortBreakdown().getVolumeScore();
        assertEquals(1.354167, vs.getBlockEffortSum(), 0.005,
                "moved-out anchor discounts the billing block, moved-in addition discounts the destination");
    }
    /**
     * A moved-out line's calls come back from exactly the blocks that were billed them. Its anchor, new-file 11, is the
     * annotation line of a nested block whose body starts at 12: the nested block was billed (its location starts at the
     * annotation) and its enclosing block was not, so the nested block takes the discount, 6.667 × 0.125 × 0.9125 = 0.76,
     * and the enclosing one keeps its whole driver, 6.667 × 0.125 = 0.83.
     */
    @Test
    void aMovedOutLineIsTakenBackFromTheBlockItWasBilledTo() {
        FinalScoreCalculator calculator = new FinalScoreCalculator(new RunArgs(), NoopLog.INSTANCE);
        CodeBlockEffort outer = invocationBlock("Foo.java", "outer", Operation.MODIFY, 4, 6.0, 8.0, 1, 22, 20).toBuilder()
                .deletedCallAnchors(Set.of()).build();
        CodeBlockEffort nested = invocationBlock("Foo.java", "run", Operation.MODIFY, 4, 6.0, 8.0, 12, 20, 9).toBuilder()
                .deletedCallAnchors(Set.of(11)).build();
        CodeBlockEffort destination = invocationBlock("Foo.java", "destination", Operation.MODIFY, 2, 6.0, 4.0, 25, 35, 11);
        LlmScoringResponse response = new LlmScoringResponse();
        response.setBlockCategories(List.of(routine("Foo.java", "outer()"), routine("Foo.java", "run()"), routine("Foo.java", "destination()")));

        calculator.applyRules(response, scoresWithBlocks("Foo.java", outer, nested, destination), requestWithFileChangeAndDiff("Foo.java", 2, 2, MOVE_DIFF), noBugs());

        List<LlmScoringResponse.CodeBlockEffortView> blocks = response.getEffortBreakdown().getFileEfforts().iterator().next().getCodeBlockEfforts();
        assertEquals(0.83, blocks.get(0).getEffort(), 0.005, "outer was not billed the line's calls");
        assertEquals(0.76, blocks.get(1).getEffort(), 0.005, "the nested block was");
    }
    @Test
    void aMovedOutLineBilledToTwoAdjacentBlocksIsTakenBackFromBoth() {
        FinalScoreCalculator calculator = new FinalScoreCalculator(new RunArgs(), NoopLog.INSTANCE);
        CodeBlockEffort first = invocationBlock("Foo.java", "first", Operation.MODIFY, 4, 6.0, 8.0, 1, 10, 10).toBuilder()
                .deletedCallAnchors(Set.of(11)).build();
        CodeBlockEffort second = invocationBlock("Foo.java", "second", Operation.MODIFY, 4, 6.0, 8.0, 11, 20, 10).toBuilder()
                .deletedCallAnchors(Set.of(11)).build();
        CodeBlockEffort destination = invocationBlock("Foo.java", "destination", Operation.MODIFY, 2, 6.0, 4.0, 25, 35, 11);
        LlmScoringResponse response = new LlmScoringResponse();
        response.setBlockCategories(List.of(routine("Foo.java", "first()"), routine("Foo.java", "second()"), routine("Foo.java", "destination()")));

        calculator.applyRules(response, scoresWithBlocks("Foo.java", first, second, destination), requestWithFileChangeAndDiff("Foo.java", 2, 2, MOVE_DIFF), noBugs());

        List<LlmScoringResponse.CodeBlockEffortView> blocks = response.getEffortBreakdown().getFileEfforts().iterator().next().getCodeBlockEfforts();
        assertEquals(0.76, blocks.get(0).getEffort(), 0.005, "the client billed the line between them to both");
        assertEquals(0.76, blocks.get(1).getEffort(), 0.005);
    }
    @Test
    void movedInAdditionDiscountsNewDestinationBlock() {
        RunArgs args = new RunArgs();
        FinalScoreCalculator calculator = new FinalScoreCalculator(args, NoopLog.INSTANCE);
        CodeBlockEffort billed = invocationBlock("Foo.java", "billed", Operation.MODIFY, 4, 6.0, 8.0, 1, 20, 20);
        /** a NEW destination is billed via directInvocationCount, and its driver is (lines + ncss + 0.5 × inv)/2.5 */
        CodeBlockEffort destination = invocationBlock("Foo.java", "destination", Operation.NEW, 2, 6.0, 4.0, 25, 35, 11);
        PreComputedScores preComputed = scoresWithBlocks("Foo.java", billed, destination);
        LlmScoringRequest request = requestWithFileChangeAndDiff("Foo.java", 2, 2, MOVE_DIFF);
        LlmScoringResponse response = new LlmScoringResponse();
        // explicit ROUTINE on both blocks isolates the moved-invocation discount from the mechanical fallback
        response.setBlockCategories(List.of(routine("Foo.java", "billed()"), routine("Foo.java", "destination()")));

        calculator.applyRules(response, preComputed, request, noBugs());

        /**
         * destination driver = (6 + 0.5×4)/2.5 = 3.2; its factor is the same 0.890625 as in the MODIFY
         * case — the operation-specific denominator cancels out of the factor.
         * sum = 6.667×0.125×0.9125 + 3.2×0.125×0.890625 = 1.116667, stored rounded to two decimals;
         * an unweighted factor would give 1.059.
         */
        LlmScoringResponse.VolumeScore vs = response.getEffortBreakdown().getVolumeScore();
        assertEquals(1.116667, vs.getBlockEffortSum(), 0.005);
    }
    /**
     * The moved calls are counted with the call shape of the file's kind. The same commit as
     * movedInvocationsDiscountBillingAndDestinationBlocks, in a file of a kind with no call shape, keeps both blocks'
     * drivers whole and only the uniform file factor applies.
     */
    @Test
    void aKindWithoutACallShapeDiscountsNoMovedCalls() {
        RunArgs args = new RunArgs();
        FinalScoreCalculator calculator = new FinalScoreCalculator(args, NoopLog.INSTANCE);
        CodeBlockEffort billed = invocationBlock("main.go", "billed", Operation.MODIFY, 4, 6.0, 8.0, 1, 20, 20);
        CodeBlockEffort destination = invocationBlock("main.go", "destination", Operation.MODIFY, 2, 6.0, 4.0, 25, 35, 11);
        PreComputedScores preComputed = scoresWithBlocks("main.go", billed, destination);
        LlmScoringRequest request = requestWithFileChangeAndDiff("main.go", 2, 2, MOVE_DIFF);
        LlmScoringResponse response = new LlmScoringResponse();
        response.setBlockCategories(List.of(routine("main.go", "billed()"), routine("main.go", "destination()")));

        calculator.applyRules(response, preComputed, request, noBugs());

        LlmScoringResponse.VolumeScore vs = response.getEffortBreakdown().getVolumeScore();
        assertEquals((20.0 / 3.0 + 16.0 / 3.0) * 0.125, vs.getBlockEffortSum(), 0.005);
    }
    @Test
    void movedLinesOutsideBlockSpansKeepUniformFileFactorOnly() {
        RunArgs args = new RunArgs();
        FinalScoreCalculator calculator = new FinalScoreCalculator(args, NoopLog.INSTANCE);
        // neither the deleted anchor (11) nor an added line (29, 30) falls inside a block body
        CodeBlockEffort first = invocationBlock("Foo.java", "first", Operation.MODIFY, 4, 6.0, 8.0, 100, 120, 21);
        CodeBlockEffort second = invocationBlock("Foo.java", "second", Operation.MODIFY, 2, 6.0, 4.0, 200, 210, 11);
        PreComputedScores preComputed = scoresWithBlocks("Foo.java", first, second);
        LlmScoringRequest request = requestWithFileChangeAndDiff("Foo.java", 2, 2, MOVE_DIFF);
        LlmScoringResponse response = new LlmScoringResponse();
        response.setBlockCategories(List.of(routine("Foo.java", "first()"), routine("Foo.java", "second()")));

        calculator.applyRules(response, preComputed, request, noBugs());

        LlmScoringResponse.VolumeScore vs = response.getEffortBreakdown().getVolumeScore();
        assertEquals((20.0 / 3.0 + 16.0 / 3.0) * 0.125, vs.getBlockEffortSum(), 0.001,
                "unassigned moved lines fall back to the uniform per-file treatment — no per-block factor");
    }

    /** a commit that built, with no coverage and no findings: its quality multiplier is 1.0 */
    private static LlmScoringRequest unmeasured() {
        return LlmScoringRequest.builder().build();
    }
    private static LlmScoringResponse.Bugs noBugs() {
        return LlmScoringResponse.Bugs.builder().build();
    }
    private static LlmScoringResponse labelled(CodeBlockCategoryView... labels) {
        LlmScoringResponse toReturn = new LlmScoringResponse();
        toReturn.setBlockCategories(List.of(labels));
        return toReturn;
    }
    private static LlmScoringRequest degradedRequest() {
        return LlmScoringRequest.builder()
                .fileChanges(List.of(FileChange.builder().path("Foo.java").diff("dummy").build()))
                .codeBlockChanges(List.of())
                .buildFailure(BuildFailureInfo.builder()
                        .reason("[ERROR] COMPILATION ERROR")
                        .category("BUILD_FAILURE")
                        .build())
                .build();
    }
    @Test
    void riskScoreFollowsTheFormulaIncludingTheLibraryModifierTheLlmLeftOut() {
        LlmScoringResponse response = new LlmScoringResponse();
        response.setQualityDimensions(LlmScoringResponse.QualityDimensions.builder()
                .architectureImpact(dimension(8))
                .concurrencyRisk(dimension(7))
                .observability(dimension(3))
                .testingCoverage(dimension(10))
                .build());
        response.setBlastRadiusAnalysis(LlmScoringResponse.BlastRadiusAnalysis.builder().moduleType(LlmScoringResponse.ModuleType.CORE_LIBRARY).build());
        response.setRiskAssessment(LlmScoringResponse.RiskAssessment.builder().riskScore(61).riskLevel(LlmScoringResponse.RiskLevel.HIGH).build());

        new FinalScoreCalculator(new RunArgs(), NoopLog.INSTANCE).applyRules(response, baseScores(100.0), unmeasured(), noBugs());

        // 8 × 7 + one extra high dimension × 5 + library × 10; testingCoverage is not a risk axis
        assertEquals(71, response.getRiskAssessment().getRiskScore());
        assertEquals(LlmScoringResponse.RiskLevel.HIGH, response.getRiskAssessment().getRiskLevel());
    }
    @Test
    void riskScoreIsCappedAndMapsToCritical() {
        LlmScoringResponse response = new LlmScoringResponse();
        response.setQualityDimensions(LlmScoringResponse.QualityDimensions.builder()
                .architectureImpact(dimension(10))
                .securitySensitivity(dimension(9))
                .dataIntegrity(dimension(8))
                .build());
        response.setBlastRadiusAnalysis(LlmScoringResponse.BlastRadiusAnalysis.builder()
                .moduleType(LlmScoringResponse.ModuleType.SHARED_UTILITY)
                .signatureChanges(LlmScoringResponse.SignatureChanges.builder().hasBreakingChanges(true).build())
                .build());

        new FinalScoreCalculator(new RunArgs(), NoopLog.INSTANCE).applyRules(response, baseScores(100.0), unmeasured(), noBugs());

        assertEquals(100, response.getRiskAssessment().getRiskScore(), "70 + 2 × 5 + 10 + 10 = 100, the cap");
        assertEquals(LlmScoringResponse.RiskLevel.CRITICAL, response.getRiskAssessment().getRiskLevel());
    }
    @Test
    void riskScoreWithoutDimensionsIsLow() {
        LlmScoringResponse response = new LlmScoringResponse();
        response.setRiskAssessment(LlmScoringResponse.RiskAssessment.builder().riskScore(40).riskLevel(LlmScoringResponse.RiskLevel.MODERATE).build());

        new FinalScoreCalculator(new RunArgs(), NoopLog.INSTANCE).applyRules(response, baseScores(100.0), unmeasured(), noBugs());

        assertEquals(0, response.getRiskAssessment().getRiskScore());
        assertEquals(LlmScoringResponse.RiskLevel.LOW, response.getRiskAssessment().getRiskLevel());
    }
    @Test
    void changeClassificationFollowsTheFinalScoreBands() {
        RunArgs args = new RunArgs();

        LlmScoringResponse large = new LlmScoringResponse();
        large.setChangeClassification(LlmScoringResponse.ChangeClassification.HUGE);
        new FinalScoreCalculator(args, NoopLog.INSTANCE).applyRules(large, baseScores(100.0), unmeasured(), noBugs());
        assertEquals(LlmScoringResponse.ChangeClassification.LARGE, large.getChangeClassification(), "100 is at least the large floor (90) and below huge (150)");

        LlmScoringResponse trivial = new LlmScoringResponse();
        new FinalScoreCalculator(args, NoopLog.INSTANCE).applyRules(trivial, baseScores(10.0), unmeasured(), noBugs());
        assertEquals(LlmScoringResponse.ChangeClassification.TRIVIAL, trivial.getChangeClassification(), "10 is below the small floor (20)");
    }
    private static LlmScoringResponse.DimensionScore dimension(int score) {
        return LlmScoringResponse.DimensionScore.builder().score(score).build();
    }
    private static PreComputedScores baseScores(double volumeAndBaseEffort) {
        return PreComputedScores.builder()
                .volumeScore(volumeAndBaseEffort)
                .baseEffort(volumeAndBaseEffort)
                .build();
    }
    static PreComputedScores scoresWithFileEffort(String file, double blockEffort) {
        return scoresWithFileEffort(file, blockEffort, Operation.MODIFY);
    }
    private static PreComputedScores scoresWithFileEffort(String file, double blockEffort, Operation operation) {
        return scoresWithBlock(file, blockEffort, operation,
                /*effLinesChanged*/ 6, /*bodyStart*/ 1, /*bodyEnd*/ 20, /*bodyCodeLines*/ 20);
    }
    private static PreComputedScores scoresWithBlockBody(String file, double blockEffort,
            int effLinesChanged, int bodyStart, int bodyEnd, int bodyCodeLines) {
        return scoresWithBlock(file, blockEffort, Operation.MODIFY, effLinesChanged, bodyStart, bodyEnd, bodyCodeLines);
    }
    private static PreComputedScores scoresWithBlock(String file, double blockEffort, Operation operation,
            int effLinesChanged, int bodyStart, int bodyEnd, int bodyCodeLines) {
        CodeBlockEffort cbe = new CodeBlockEffort(file, "doStuff", "doStuff()",
                operation,
                /*ncss*/ 10, /*invocations*/ 5, /*effInvocsChanged*/ 0,
                /*nonCommentCodeLines*/ 20, /*commentLines*/ 0, effLinesChanged,
                /*changeRatio*/ 0.3, /*scaledLines*/ 6.0, /*scaledNcss*/ 0.0, /*scaledInvocations*/ 0.0,
                /*driverScore*/ blockEffort, /*cappedStatements*/ (int) blockEffort,
                /*effort*/ blockEffort, /*bucketBaseline*/ 1000.0, /*isTest*/ false,
                /*deviationNcss*/ 0.0, /*deviationInvocations*/ 0.0, /*ratioOutlier*/ false,
                /*effortShare*/ 1.0, /*globalCapDriver*/ false,
                bodyStart, bodyEnd, bodyCodeLines, /*isConfig*/ false, /*isOutsideUnits*/ false, /**deletedCallAnchors*/ bodyAnchors(bodyStart, bodyEnd), /*nestedRanges*/ List.of());
        FileEffort fileEffort = new FileEffort(file, blockEffort, false, List.of(cbe), 0, 0, 0.0, 0.0, false);

        double volumeExponent = 1.0;
        double filesScopeMultiplier = 1.0;
        double volumeScore = Math.pow(blockEffort, volumeExponent) * filesScopeMultiplier;
        return PreComputedScores.builder()
                .blockEffortSum(blockEffort)
                .totalEffortRaw(blockEffort)
                .totalBaseline(1000.0)
                .globalCap(10000.0)
                .filesScopeMultiplier(filesScopeMultiplier)
                .volumeScore(volumeScore)
                .baseEffort(volumeScore)
                .codeBlockEfforts(Lists.newArrayList(List.of(cbe)))
                .fileEfforts(Lists.newArrayList(List.of(fileEffort)))
                .build();
    }
    /**
     * mirrors the synthetic block calculateDeletionOnlyFileEfforts emits: no signature (nothing the LLM
     * could name), operation DELETE, and bucketBaseline 0 so it stays out of the global-cap budget
     */
    private static PreComputedScores scoresWithUnparsedSourceFile(String file, double blockEffort) {
        CodeBlockEffort cbe = new CodeBlockEffort(file, file, null,
                Operation.NEW,
                /*ncss*/ 0, /*invocations*/ 0, /*effInvocsChanged*/ 0,
                /*nonCommentCodeLines*/ 0, /*commentLines*/ 0, /*effLinesChanged*/ (int) blockEffort,
                /*changeRatio*/ 0.0, /*scaledLines*/ blockEffort, /*scaledNcss*/ 0.0, /*scaledInvocations*/ 0.0,
                /*driverScore*/ blockEffort, /*cappedStatements*/ (int) blockEffort,
                /*effort*/ blockEffort, /*bucketBaseline*/ 0.0, /*isTest*/ false,
                /*deviationNcss*/ 0.0, /*deviationInvocations*/ 0.0, /*ratioOutlier*/ false,
                /*effortShare*/ 1.0, /*globalCapDriver*/ false,
                0, 0, 0, /*isConfig*/ false, /*isOutsideUnits*/ false, /**deletedCallAnchors*/ Set.of(), /*nestedRanges*/ List.of());
        FileEffort fileEffort = new FileEffort(file, blockEffort, false, List.of(cbe), 0, 0, 0.0, 0.0, false);

        return PreComputedScores.builder()
                .blockEffortSum(blockEffort)
                .totalEffortRaw(blockEffort)
                .totalBaseline(1000.0)
                .globalCap(10000.0)
                .filesScopeMultiplier(1.0)
                .volumeScore(blockEffort)
                .baseEffort(blockEffort)
                .codeBlockEfforts(Lists.newArrayList(List.of(cbe)))
                .fileEfforts(Lists.newArrayList(List.of(fileEffort)))
                .build();
    }
    private static PreComputedScores scoresWithDeletionBlock(String file, double blockEffort) {
        CodeBlockEffort cbe = new CodeBlockEffort(file, file, null,
                Operation.DELETE,
                /*ncss*/ 0, /*invocations*/ 0, /*effInvocsChanged*/ 0,
                /*nonCommentCodeLines*/ 0, /*commentLines*/ 0, /*effLinesChanged*/ (int) blockEffort,
                /*changeRatio*/ 0.0, /*scaledLines*/ 0.0, /*scaledNcss*/ 0.0, /*scaledInvocations*/ 0.0,
                /*driverScore*/ blockEffort, /*cappedStatements*/ (int) blockEffort,
                /*effort*/ blockEffort, /*bucketBaseline*/ 0.0, /*isTest*/ false,
                /*deviationNcss*/ 0.0, /*deviationInvocations*/ 0.0, /*ratioOutlier*/ false,
                /*effortShare*/ 1.0, /*globalCapDriver*/ false,
                0, 0, 0, /*isConfig*/ false, /*isOutsideUnits*/ false, /**deletedCallAnchors*/ Set.of(), /*nestedRanges*/ List.of());
        FileEffort fileEffort = new FileEffort(file, blockEffort, false, List.of(cbe), 0, 0, 0.0, 0.0, false);

        return PreComputedScores.builder()
                .blockEffortSum(blockEffort)
                .totalEffortRaw(blockEffort)
                .totalBaseline(1000.0)
                .globalCap(10000.0)
                .filesScopeMultiplier(1.0)
                .volumeScore(blockEffort)
                .baseEffort(blockEffort)
                .codeBlockEfforts(Lists.newArrayList(List.of(cbe)))
                .fileEfforts(Lists.newArrayList(List.of(fileEffort)))
                .build();
    }
    private static PreComputedScores scoresWithBlocks(String file, CodeBlockEffort... blocks) {
        double total = 0.0;
        for (CodeBlockEffort block : blocks) {
            total += block.getEffort();
        }
        FileEffort fileEffort = new FileEffort(file, total, false, List.of(blocks), 0, 0, 0.0, 0.0, false);

        return PreComputedScores.builder()
                .blockEffortSum(total)
                .totalEffortRaw(total)
                .totalBaseline(1000.0)
                .globalCap(10000.0)
                .filesScopeMultiplier(1.0)
                .volumeScore(total)
                .baseEffort(total)
                .codeBlockEfforts(Lists.newArrayList(List.of(blocks)))
                .fileEfforts(Lists.newArrayList(List.of(fileEffort)))
                .build();
    }
    /**
     * A block billed {@code billedInvocations} calls. A MODIFY block with a body is billed the deleted lines anchored
     * from its body start to one line past its end, as a unit whose location is its body would be under
     * NestedBlockRanges.billsDeletion with no unit nested in it; a test with nested blocks, or one that needs a block
     * billed other anchors, sets them itself.
     */
    private static CodeBlockEffort invocationBlock(String file, String name, Operation operation, int billedInvocations,
            double scaledLines, double scaledInvocations, int bodyStart, int bodyEnd, int bodyCodeLines) {
        double divisor = operation == Operation.MODIFY
                ? DriverScore.WEIGHT_LINES + DriverScore.WEIGHT_INVOCATIONS
                : DriverScore.TOTAL_WEIGHT;
        double driver = (DriverScore.WEIGHT_LINES * scaledLines + DriverScore.WEIGHT_INVOCATIONS * scaledInvocations) / divisor;
        return new CodeBlockEffort(file, name, name + "()", operation,
                /*ncss*/ 0, /*directInvocationCount*/ operation == Operation.NEW ? billedInvocations : 5,
                /*effInvocsChanged*/ operation == Operation.MODIFY ? billedInvocations : 0,
                /*nonCommentCodeLines*/ 20, /*commentLines*/ 0, /*effLinesChanged*/ 2,
                /*changeRatio*/ 0.3, scaledLines, /*scaledNcss*/ 0.0, scaledInvocations,
                driver, (int) driver, /*effort*/ driver, /*bucketBaseline*/ 1000.0, /*isTest*/ false,
                /*deviationNcss*/ 0.0, /*deviationInvocations*/ 0.0, /*ratioOutlier*/ false,
                /*effortShare*/ 0.5, /*globalCapDriver*/ false,
                bodyStart, bodyEnd, bodyCodeLines, /*isConfig*/ false, /*isOutsideUnits*/ false,
                /**deletedCallAnchors*/ BooleanUtils.and(new boolean[] { operation == Operation.MODIFY, bodyStart > 0 })
                        ? bodyAnchors(bodyStart, bodyEnd)
                        : Set.of(), /*nestedRanges*/ List.of());
    }
    /** the anchors of a unit whose location is its body: from its first line to one past its last */
    private static Set<Integer> bodyAnchors(int bodyStart, int bodyEnd) {
        return IntStream.rangeClosed(bodyStart, bodyEnd + 1).boxed().collect(Collectors.toSet());
    }
    private static CodeBlockEffort blockEffort(String file, String name, int effLinesChanged, int bodyStart, int bodyEnd, int bodyCodeLines) {
        return blockEffort(file, name, Operation.MODIFY, effLinesChanged, bodyStart, bodyEnd, bodyCodeLines);
    }
    private static CodeBlockEffort blockEffort(String file, String name, Operation operation, int effLinesChanged, int bodyStart, int bodyEnd, int bodyCodeLines) {
        return new CodeBlockEffort(file, name, name + "()",
                operation,
                /*ncss*/ 10, /*invocations*/ 5, /*effInvocsChanged*/ 0,
                /*nonCommentCodeLines*/ 20, /*commentLines*/ 0, effLinesChanged,
                /*changeRatio*/ 0.3, /*scaledLines*/ 6.0, /*scaledNcss*/ 0.0, /*scaledInvocations*/ 0.0,
                /*driverScore*/ 50.0, /*cappedStatements*/ 50,
                /*effort*/ 50.0, /*bucketBaseline*/ 1000.0, /*isTest*/ false,
                /*deviationNcss*/ 0.0, /*deviationInvocations*/ 0.0, /*ratioOutlier*/ false,
                /*effortShare*/ 0.5, /*globalCapDriver*/ false,
                bodyStart, bodyEnd, bodyCodeLines, /*isConfig*/ false, /*isOutsideUnits*/ false, /**deletedCallAnchors*/ bodyAnchors(bodyStart, bodyEnd), /*nestedRanges*/ List.of());
    }
    /**
     * Two lines moved together within one file, since a lone line within a file is no relocation: deleted at old 11 and 12
     * (both anchored at new 11) and added at new 29 and 30. Only the first holds a call.
     */
    private static final String MOVE_DIFF = Joiner.on(StringUtils.LF).join(
            "--- a/Foo.java",
            "+++ b/Foo.java",
            "@@ -10,4 +10,2 @@",
            " context",
            "-registry.register(handler, priority);",
            "-int attempts = maxAttempts + offset;",
            " context2",
            "@@ -31,2 +28,4 @@",
            " context3",
            "+registry.register(handler, priority);",
            "+int attempts = maxAttempts + offset;",
            " context4");

    private static LlmScoringRequest requestWithFileChangeAndDiff(String file, int linesAdded, int linesDeleted, String diff) {
        FileChange fc = fileChange(file, linesAdded, linesDeleted, /*linesJustificationRequired*/ true);
        fc.setDiff(diff);
        return requestWithFileChanges(fc);
    }
    private static LlmScoringRequest requestWithFileChanges(FileChange... fileChanges) {
        return LlmScoringRequest.builder().fileChanges(Lists.newArrayList(List.of(fileChanges))).build();
    }
    private static FileChange fileChange(String file, int linesAdded, int linesDeleted, boolean linesJustificationRequired) {
        return FileChange.builder()
                .path(file)
                .linesAdded(linesAdded)
                .linesDeleted(linesDeleted)
                .linesJustificationRequired(linesJustificationRequired)
                .build();
    }
    /**
     * Pins ROUTINE on the standard block so these tests measure the per-file / per-block factor they are
     * about and nothing else. Without it every expectation here would silently carry the uncategorized
     * fallback coefficient as well, and would have to be restated whenever that default moved. Tests that
     * care about the category set their own afterwards, which replaces this.
     */
    private static CodeBlockCategoryView routine(String file, String signature) {
        return CodeBlockCategoryView.builder().file(file).signature(signature).category(CodeBlockCategory.ROUTINE).build();
    }
    private static MoveCandidate move(String id, String fromFile, int fromLine, String toFile, int toLine) {
        return new MoveCandidate(id, fromFile, fromLine, toFile, toLine, 1.0, "return value;");
    }
}
