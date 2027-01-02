package io.codiqo.llm;

import static java.util.function.Predicate.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.commons.math3.util.Precision;
import org.junit.jupiter.api.Test;

import com.google.common.collect.Lists;

import io.codiqo.api.RunArgs;
import io.codiqo.api.metrics.DriverScaler;
import io.codiqo.llm.VolumeScoreCalculator.CodeBlockEffort;
import io.codiqo.llm.VolumeScoreCalculator.CpdPreComputed;
import io.codiqo.llm.VolumeScoreCalculator.PreComputedScores;
import io.codiqo.llm.VolumeScoreCalculator.StaticAnalysisCategory;
import io.codiqo.llm.VolumeScoreCalculator.StaticAnalysisPreComputed;
import io.codiqo.llm.schema.LlmScoringRequest;
import io.codiqo.llm.schema.LlmScoringRequest.ChangeSummary;
import io.codiqo.llm.schema.LlmScoringRequest.CodeBlockChange;
import io.codiqo.llm.schema.LlmScoringRequest.DiagnosticInfo;
import io.codiqo.llm.schema.LlmScoringRequest.FileChange;
import io.codiqo.llm.schema.LlmScoringRequest.Operation;
import io.codiqo.llm.schema.LlmScoringResponse.DiffClassification;
import io.codiqo.llm.schema.LlmScoringResponse.FileDiffClassification;

class VolumeScoreCalculatorTest {
    private static final double ADD_MULT = 1.0;
    private static final double MODIFY_MULT = 1.0;
    private static final double TEST_MULT = 0.4;
    private static final double NO_CLAMP = 1.0;

    @Test
    void prodMethodBlockBucketBaselineUsesProdQuantile() {
        DriverScaler scaler = uniformScaler(1, 100);
        CodeBlockChange prodBlock = newMethodBlock(80, 80, 80, /*isTest*/ false);

        List<CodeBlockEffort> efforts = VolumeScoreCalculator.calculateCodeBlockEfforts(
                List.of(prodBlock),
                scaler, scaler, scaler, scaler,
                /*methodCapQProd*/ 10, /*methodCapQTest*/ 100,
                /*ctorCapQProd*/ 0, /*ctorCapQTest*/ 0,
                ADD_MULT, MODIFY_MULT, TEST_MULT, NO_CLAMP, false);

        assertEquals(1, efforts.size());
        assertEquals(10.0, efforts.get(0).getBucketBaseline(), 0.01,
                "prod block must contribute prod quantile (10) × addMult (1.0) × testWeight (1.0) to the baseline budget");
    }
    /**
     * The scorer takes a moved-out line's calls back from the blocks whose effort carries its anchor, so an effort that
     * dropped the anchors its request block recorded would silently take no moved call back from any block. The places of
     * the nested units, which keep a changed line of theirs out of this block's view, travel the same way.
     */
    @Test
    void aBlockEffortCarriesTheDeletionAnchorsItWasBilledAndTheUnitsNestedInIt() {
        DriverScaler scaler = uniformScaler(1, 100);
        CodeBlockChange block = newModifyBlock(20, 20, 4);
        block.setDeletedCallAnchors(Set.of(11, 40));
        block.setNestedRanges(List.of(new int[] { 20, 30 }));

        List<CodeBlockEffort> efforts = VolumeScoreCalculator.calculateCodeBlockEfforts(
                List.of(block),
                scaler, scaler, scaler, scaler,
                /**methodCapQProd*/ 10, /**methodCapQTest*/ 100,
                /**ctorCapQProd*/ 0, /**ctorCapQTest*/ 0,
                ADD_MULT, MODIFY_MULT, TEST_MULT, NO_CLAMP, false);

        assertEquals(Set.of(11, 40), efforts.iterator().next().getDeletedCallAnchors());
        assertEquals(block.getNestedRanges(), efforts.iterator().next().getNestedRanges());
    }
    @Test
    void testMethodBlockBucketBaselineUsesTestQuantileAndTestWeight() {
        DriverScaler scaler = uniformScaler(1, 100);
        CodeBlockChange testBlock = newMethodBlock(80, 80, 80, /*isTest*/ true);

        List<CodeBlockEffort> efforts = VolumeScoreCalculator.calculateCodeBlockEfforts(
                List.of(testBlock),
                scaler, scaler, scaler, scaler,
                /*methodCapQProd*/ 10, /*methodCapQTest*/ 20,
                /*ctorCapQProd*/ 0, /*ctorCapQTest*/ 0,
                ADD_MULT, MODIFY_MULT, TEST_MULT, NO_CLAMP, false);

        assertEquals(20 * TEST_MULT, efforts.get(0).getBucketBaseline(), 0.01,
                "test block must contribute test quantile (20) × addMult × testCodeScoreMultiplier (0.4) to the baseline budget");
    }
    @Test
    void prodAndTestBlocksInSameCommitGetDifferentBaselines() {
        DriverScaler scaler = uniformScaler(1, 100);
        CodeBlockChange prodBlock = newMethodBlock(80, 80, 80, false);
        CodeBlockChange testBlock = newMethodBlock(80, 80, 80, true);

        List<CodeBlockEffort> efforts = VolumeScoreCalculator.calculateCodeBlockEfforts(
                List.of(prodBlock, testBlock),
                scaler, scaler, scaler, scaler,
                10, 20, 0, 0,
                ADD_MULT, MODIFY_MULT, TEST_MULT, NO_CLAMP, false);

        CodeBlockEffort prodEffort = efforts.stream().filter(not(CodeBlockEffort::isTest)).findFirst().orElseThrow();
        CodeBlockEffort testEffort = efforts.stream().filter(CodeBlockEffort::isTest).findFirst().orElseThrow();

        assertEquals(10.0, prodEffort.getBucketBaseline(), 0.01);
        assertEquals(20 * TEST_MULT, testEffort.getBucketBaseline(), 0.01);
        assertNotEquals(prodEffort.getBucketBaseline(), testEffort.getBucketBaseline(),
                "split bucket baselines must produce different values for prod vs test blocks with identical metrics");
    }
    @Test
    void constructorBlockBucketBaselineUsesConstructorQuantile() {
        DriverScaler scaler = uniformScaler(1, 100);
        CodeBlockChange prodCtor = CodeBlockChange.builder()
                .operation(Operation.NEW)
                .name("<init>")
                .file("Foo.java")
                .nonCommentCodeLines(40)
                .bodyCodeLines(40)
                .nonCommentCodeStatements(40)
                .directInvocationCount(40)
                .totalLinesChanged(40)
                .isConstructor(true)
                .isTest(false)
                .build();

        List<CodeBlockEffort> efforts = VolumeScoreCalculator.calculateCodeBlockEfforts(
                List.of(prodCtor),
                scaler, scaler, scaler, scaler,
                /*methodCapQProd*/ 100, /*methodCapQTest*/ 100,
                /*ctorCapQProd*/ 5, /*ctorCapQTest*/ 100,
                ADD_MULT, MODIFY_MULT, TEST_MULT, NO_CLAMP, false);

        assertEquals(5.0, efforts.get(0).getBucketBaseline(), 0.01,
                "ctor block must use ctor/prod quantile (5), not method/prod (100)");
    }
    @Test
    void emptyTestPopulationFallsBackToProdQuantileForTestBlocks() {
        DriverScaler scaler = uniformScaler(1, 100);
        CodeBlockChange testBlock = newMethodBlock(80, 80, 80, /*isTest*/ true);

        List<CodeBlockEffort> efforts = VolumeScoreCalculator.calculateCodeBlockEfforts(
                List.of(testBlock),
                scaler, scaler, scaler, scaler,
                /*methodCapQProd*/ 10, /*methodCapQTest*/ 0,
                /*ctorCapQProd*/ 0, /*ctorCapQTest*/ 0,
                ADD_MULT, MODIFY_MULT, TEST_MULT, NO_CLAMP, false);

        assertEquals(10 * TEST_MULT, efforts.get(0).getBucketBaseline(), 0.01,
                "with no test samples, test block must fall back to prod quantile (10) × testWeight (0.4)");
    }
    @Test
    void perBlockDriverScoreIsNotIndividuallyClipped() {
        DriverScaler scaler = uniformScaler(1, 100);
        CodeBlockChange prodBlock = newMethodBlock(80, 80, 80, false);

        List<CodeBlockEffort> efforts = VolumeScoreCalculator.calculateCodeBlockEfforts(
                List.of(prodBlock),
                scaler, scaler, scaler, scaler,
                /*tiny prod quantile to "cap" if the per-block cap were still in effect*/ 5, 0, 0, 0,
                ADD_MULT, MODIFY_MULT, TEST_MULT, NO_CLAMP, false);

        CodeBlockEffort effort = efforts.get(0);
        assertEquals((int) Math.round(effort.getDriverScore()), effort.getCappedStatements(),
                "cappedStatements must equal the rounded raw driver score regardless of bucket quantile (no per-block clip)");
        assertTrue(effort.getDriverScore() > 5,
                "driverScore must be free to exceed the bucket quantile when per-block cap is removed");
    }
    @Test
    void emptyScalerNewBlockFallsBackToRawLineCount() {
        CodeBlockChange newBlock = newMethodBlock(40, 40, 40, /*isTest*/ false);

        List<CodeBlockEffort> efforts = VolumeScoreCalculator.calculateCodeBlockEfforts(
                List.of(newBlock),
                DriverScaler.EMPTY, DriverScaler.EMPTY, DriverScaler.EMPTY, DriverScaler.EMPTY,
                0, 0, 0, 0,
                ADD_MULT, MODIFY_MULT, TEST_MULT, NO_CLAMP, true);

        CodeBlockEffort effort = efforts.get(0);
        assertEquals(40.0, effort.getDriverScore(), 0.001,
                "with no driver scaler (degraded build failure) a NEW block prices to its body line count, not zero");
        assertEquals(40.0 * ADD_MULT, effort.getEffort(), 0.001,
                "degraded NEW block effort = bodyCodeLines × addMult × testWeight");
    }
    @Test
    void emptyScalerModifyBlockFallsBackToChangedLineCount() {
        CodeBlockChange modifyBlock = CodeBlockChange.builder()
                .operation(Operation.MODIFY)
                .name("tweak").file("Foo.java")
                .nonCommentCodeLines(40)
                .bodyCodeLines(40)
                .nonCommentCodeStatements(30)
                .totalLinesChanged(12)
                .isConstructor(false).isTest(false).build();

        List<CodeBlockEffort> efforts = VolumeScoreCalculator.calculateCodeBlockEfforts(
                List.of(modifyBlock),
                DriverScaler.EMPTY, DriverScaler.EMPTY, DriverScaler.EMPTY, DriverScaler.EMPTY,
                0, 0, 0, 0,
                ADD_MULT, MODIFY_MULT, TEST_MULT, NO_CLAMP, true);

        CodeBlockEffort effort = efforts.get(0);
        assertEquals(12.0, effort.getDriverScore(), 0.001,
                "with no driver scaler a MODIFY block prices to min(totalLinesChanged, bodyCodeLines), not zero");
        assertEquals(12.0 * MODIFY_MULT, effort.getEffort(), 0.001,
                "degraded MODIFY block effort = changed lines × modifyMult × testWeight");
    }
    @Test
    void emptyScalerModifyOnlyCommitEarnsPositiveBaseEffort() {
        CodeBlockChange modifyBlock = CodeBlockChange.builder()
                .operation(Operation.MODIFY)
                .name("tweak").file("Foo.java")
                .nonCommentCodeLines(40)
                .bodyCodeLines(40)
                .nonCommentCodeStatements(30)
                .totalLinesChanged(12)
                .isConstructor(false).isTest(false).build();

        LlmScoringRequest request = LlmScoringRequest.builder()
                .changeSummary(ChangeSummary.builder().totalFilesChanged(1).build())
                .codeBlockChanges(List.of(modifyBlock))
                .buildFailure(LlmScoringRequest.BuildFailureInfo.builder().reason("COMPILATION ERROR").category("build_failure").build())
                .methodScalerProd(DriverScaler.EMPTY).methodScalerTest(DriverScaler.EMPTY)
                .constructorScalerProd(DriverScaler.EMPTY).constructorScalerTest(DriverScaler.EMPTY)
                .build();

        PreComputedScores scores = new VolumeScoreCalculator(new RunArgs()).calculate(sized(request, 0));

        assertTrue(scores.getBlockEffortSum() > 0.0,
                "a modify-only commit under degraded scoring must no longer collapse to zero block effort");
        assertTrue(scores.getBaseEffort() > 0.0,
                "degraded modify-only commit must earn positive base effort (regression guard for the zero-credit bug)");
    }
    @Test
    void degradedDiffOnlyModifiedSourceFilePricesByLineCount() {
        FileChange modified = FileChange.builder().path("Service.java")
                .changeType(LlmScoringRequest.FileChangeType.MODIFIED)
                .isConfig(false).language("java").linesAdded(30).linesDeleted(10).build();

        List<CodeBlockEffort> efforts = VolumeScoreCalculator.calculateDegradedSourceFileEfforts(
                List.of(modified), Set.of(), ADD_MULT, MODIFY_MULT, TEST_MULT);

        CodeBlockEffort effort = efforts.get(0);
        assertEquals(40.0, effort.getDriverScore(), 0.001, "driverScore = linesAdded + linesDeleted");
        assertEquals(40.0 * MODIFY_MULT, effort.getEffort(), 0.001, "modified source effort = rawLines × modifyMult, no config discount");
        assertEquals(Operation.MODIFY, effort.getOperation());
        assertFalse(effort.isConfig(), "a source-file fallback block is real code, not config");
    }
    @Test
    void degradedDiffOnlyNewSourceFileUsesAddMultiplierAndNewOperation() {
        FileChange added = FileChange.builder().path("New.java")
                .changeType(LlmScoringRequest.FileChangeType.ADDED)
                .isConfig(false).language("java").linesAdded(25).linesDeleted(0).build();

        List<CodeBlockEffort> efforts = VolumeScoreCalculator.calculateDegradedSourceFileEfforts(
                List.of(added), Set.of(), ADD_MULT, MODIFY_MULT, TEST_MULT);

        CodeBlockEffort effort = efforts.get(0);
        assertEquals(25.0 * ADD_MULT, effort.getEffort(), 0.001, "a new source file is priced with the add multiplier");
        assertEquals(Operation.NEW, effort.getOperation());
    }
    @Test
    void degradedDiffOnlyTestSourceFileGetsTestDiscount() {
        FileChange testFile = FileChange.builder().path("ServiceTest.java")
                .changeType(LlmScoringRequest.FileChangeType.MODIFIED)
                .isConfig(false).isTest(true).language("java").linesAdded(20).linesDeleted(0).build();

        List<CodeBlockEffort> efforts = VolumeScoreCalculator.calculateDegradedSourceFileEfforts(
                List.of(testFile), Set.of(), ADD_MULT, MODIFY_MULT, TEST_MULT);

        assertEquals(20.0 * MODIFY_MULT * TEST_MULT, efforts.get(0).getEffort(), 0.001,
                "test source file fallback effort is discounted by the test multiplier");
    }
    @Test
    void degradedDiffOnlyIgnoresNonSourceAndPureDeletionFiles() {
        FileChange docs = FileChange.builder().path("README.md")
                .changeType(LlmScoringRequest.FileChangeType.MODIFIED)
                .isConfig(false).language("markdown").linesAdded(50).linesDeleted(0).build();
        FileChange pureDeletion = FileChange.builder().path("Old.java")
                .changeType(LlmScoringRequest.FileChangeType.MODIFIED)
                .isConfig(false).language("java").linesAdded(0).linesDeleted(30).build();

        List<CodeBlockEffort> efforts = VolumeScoreCalculator.calculateDegradedSourceFileEfforts(
                List.of(docs, pureDeletion), Set.of(), ADD_MULT, MODIFY_MULT, TEST_MULT);

        assertTrue(efforts.isEmpty(),
                "non-structured files earn nothing and pure deletions are left to the deletion-reward path");
    }
    @Test
    void degradedDiffOnlyCommitWithNoCodeBlocksEarnsPositiveBaseEffort() {
        FileChange java = FileChange.builder().path("Service.java")
                .changeType(LlmScoringRequest.FileChangeType.MODIFIED)
                .isConfig(false).language("java").linesAdded(30).linesDeleted(10).build();

        PreComputedScores scores = new VolumeScoreCalculator(neutralMultiplierArgs())
                .calculate(sized(degradedDiffOnlyRequest(1, List.of(java)), 0));

        assertEquals(40.0, scores.getBlockEffortSum(), 0.001,
                "diff-only degraded source file must earn line-count effort instead of collapsing to zero");
        assertTrue(scores.getBaseEffort() > 0.0,
                "regression guard for degraded commits scoring zero when the source index falls back to diff-only");
    }
    @Test
    void sourceFileFallbackIsSuppressedWithoutBuildFailure() {
        FileChange java = FileChange.builder().path("Service.java")
                .changeType(LlmScoringRequest.FileChangeType.MODIFIED)
                .isConfig(false).language("java").linesAdded(30).linesDeleted(10).build();
        LlmScoringRequest normal = LlmScoringRequest.builder()
                .changeSummary(ChangeSummary.builder().totalFilesChanged(1).build())
                .codeBlockChanges(List.of())
                .fileChanges(List.of(java))
                .methodScalerProd(DriverScaler.EMPTY).methodScalerTest(DriverScaler.EMPTY)
                .constructorScalerProd(DriverScaler.EMPTY).constructorScalerTest(DriverScaler.EMPTY)
                .build();

        PreComputedScores scores = new VolumeScoreCalculator(neutralMultiplierArgs())
                .calculate(sized(normal, 0));

        assertEquals(0.0, scores.getBlockEffortSum(), 0.001,
                "the source-file fallback must not change normal (non-degraded) scoring");
    }
    @Test
    void degradedFallbackPricesUnparsedFilesButNotFilesThatYieldedBlocks() {
        FileChange parsed = FileChange.builder().path("Foo.java")
                .changeType(LlmScoringRequest.FileChangeType.MODIFIED)
                .isConfig(false).language("java").linesAdded(30).linesDeleted(10).build();
        FileChange unparsed = FileChange.builder().path("Bar.java")
                .changeType(LlmScoringRequest.FileChangeType.MODIFIED)
                .isConfig(false).language("java").linesAdded(20).linesDeleted(0).build();
        LlmScoringRequest partial = LlmScoringRequest.builder()
                .changeSummary(ChangeSummary.builder().totalFilesChanged(2).build())
                .codeBlockChanges(List.of(newMethodBlock(40, 40, 40, false)))
                .fileChanges(List.of(parsed, unparsed))
                .buildFailure(LlmScoringRequest.BuildFailureInfo.builder().reason("COMPILATION ERROR").category("build_failure").build())
                .methodScalerProd(DriverScaler.EMPTY).methodScalerTest(DriverScaler.EMPTY)
                .constructorScalerProd(DriverScaler.EMPTY).constructorScalerTest(DriverScaler.EMPTY)
                .build();

        PreComputedScores scores = new VolumeScoreCalculator(neutralMultiplierArgs())
                .calculate(sized(partial, 0));

        long fooBlocks = scores.getCodeBlockEfforts().stream().filter(e -> e.getFile().equals("Foo.java")).count();
        long barBlocks = scores.getCodeBlockEfforts().stream().filter(e -> e.getFile().equals("Bar.java")).count();
        assertEquals(1L, fooBlocks,
                "a file that produced a code block must not also get a file-level fallback block (no double count)");
        assertEquals(1L, barBlocks,
                "a degraded file the source index failed to parse must still earn a line-count fallback block");
    }
    @Test
    void degradedPureDeletionCommitEarnsPositiveBaseEffortViaDeletionPath() {
        FileChange deletion = FileChange.builder().path("Gone.java")
                .changeType(LlmScoringRequest.FileChangeType.MODIFIED)
                .isConfig(false).language("java").linesJustificationRequired(true)
                .linesAdded(0).linesDeleted(60).build();

        PreComputedScores scores = new VolumeScoreCalculator(neutralMultiplierArgs())
                .calculate(sized(degradedDiffOnlyRequest(1, List.of(deletion)), 0));

        assertTrue(scores.getBlockEffortSum() > 0.0,
                "a degraded commit that only deletes lines must earn the fractional deletion reward, not collapse to zero");
    }
    @Test
    void degradedConfigAndSourceFilesAreEachPricedOnce() {
        FileChange pom = FileChange.builder().path("pom.xml")
                .changeType(LlmScoringRequest.FileChangeType.MODIFIED)
                .isConfig(true).linesAdded(10).linesDeleted(4).build();
        FileChange java = FileChange.builder().path("Service.java")
                .changeType(LlmScoringRequest.FileChangeType.MODIFIED)
                .isConfig(false).language("java").linesAdded(30).linesDeleted(10).build();

        PreComputedScores scores = new VolumeScoreCalculator(neutralMultiplierArgs())
                .calculate(sized(degradedDiffOnlyRequest(2, List.of(pom, java)), 0));

        CodeBlockEffort pomEffort = scores.getCodeBlockEfforts().stream()
                .filter(e -> e.getFile().equals("pom.xml")).findFirst().orElseThrow();
        CodeBlockEffort javaEffort = scores.getCodeBlockEfforts().stream()
                .filter(e -> e.getFile().equals("Service.java")).findFirst().orElseThrow();

        assertEquals(1L, scores.getCodeBlockEfforts().stream().filter(e -> e.getFile().equals("Service.java")).count(),
                "the source file is priced once by the degraded fallback, never also as config");
        assertTrue(pomEffort.isConfig(), "the pom stays config-classified");
        assertFalse(javaEffort.isConfig(), "the source file counts as real code, not config");
        assertTrue(javaEffort.getEffort() > pomEffort.getEffort(),
                "code earns full line weight while config keeps its discount");
    }
    @Test
    void emptyScalerBlockScoresZeroOutsideDegradedMode() {
        CodeBlockChange newBlock = newMethodBlock(40, 40, 40, false);

        List<CodeBlockEffort> efforts = VolumeScoreCalculator.calculateCodeBlockEfforts(
                List.of(newBlock),
                DriverScaler.EMPTY, DriverScaler.EMPTY, DriverScaler.EMPTY, DriverScaler.EMPTY,
                0, 0, 0, 0,
                ADD_MULT, MODIFY_MULT, TEST_MULT, NO_CLAMP, /*degraded*/ false);

        assertEquals(0.0, efforts.get(0).getDriverScore(), 0.001,
                "outside degraded mode an empty scaler keeps the statistical model's zero, not a line-count fallback");
    }
    private static LlmScoringRequest degradedDiffOnlyRequest(int filesChanged, List<FileChange> files) {
        return LlmScoringRequest.builder()
                .changeSummary(ChangeSummary.builder().totalFilesChanged(filesChanged).build())
                .codeBlockChanges(List.of())
                .fileChanges(files)
                .buildFailure(LlmScoringRequest.BuildFailureInfo.builder().reason("COMPILATION ERROR").category("build_failure").build())
                .methodScalerProd(DriverScaler.EMPTY).methodScalerTest(DriverScaler.EMPTY)
                .constructorScalerProd(DriverScaler.EMPTY).constructorScalerTest(DriverScaler.EMPTY)
                .build();
    }
    @Test
    void globalCapClipsTotalEffortWhenSumExceedsBudget() {
        RunArgs args = neutralMultiplierArgs();
        DriverScaler scaler = uniformScaler(1, 100);
        // Neutral args (addMult = modifyMult = 1.0) so the math is exact:
        //   bucketQuantile = 5, one prod NEW block → totalBaseline = 5 × 1.0 × 1.0 = 5
        //   globalCap = 5 × 2.5 = 12.5
        //   driver score for an 80/80/80 block ≫ 12.5, so the cap binds.
        PreComputedScores scores = calculateWithQuantiles(args, scaler, newMethodBlock(80, 80, 80, false),
                /*projectStatements*/ 1000, /*filesChanged*/ 1, 5, 0, 0, 0);

        assertTrue(scores.isGlobalCapApplied(), "cap must bind when totalEffortRaw > globalCap");
        assertEquals(12.5, scores.getGlobalCap(), 0.01);
        assertEquals(scores.getGlobalCap(), scores.getBlockEffortSum(), 0.01,
                "blockEffortSum must equal globalCap when the cap binds");
        assertTrue(scores.getTotalEffortRaw() > scores.getGlobalCap(),
                "totalEffortRaw must record the un-clipped sum even when the cap binds");
    }
    @Test
    void globalCapDoesNotClipWhenTotalIsBelowBudget() {
        RunArgs args = neutralMultiplierArgs();
        DriverScaler scaler = uniformScaler(1, 100);
        // bucketQuantile = 100 → per-block baseline = 100, globalCap = 250 (well above any 80/80/80 driver score).
        PreComputedScores scores = calculateWithQuantiles(args, scaler, newMethodBlock(80, 80, 80, false),
                1000, 1, 100, 0, 0, 0);

        assertFalse(scores.isGlobalCapApplied(), "cap must not bind when totalEffortRaw ≤ globalCap");
        assertEquals(scores.getTotalEffortRaw(), scores.getBlockEffortSum(), 0.01,
                "blockEffortSum must equal totalEffortRaw when the cap does not bind");
    }
    @Test
    void zeroQuantilesAcrossAllBucketsLeaveSumUncapped() {
        RunArgs args = neutralMultiplierArgs();
        DriverScaler scaler = uniformScaler(1, 100);
        PreComputedScores scores = calculateWithQuantiles(args, scaler, newMethodBlock(80, 80, 80, false),
                1000, 1, 0, 0, 0, 0);

        assertFalse(scores.isGlobalCapApplied(), "with all bucket quantiles zero, totalBaseline=0 → cap is inactive");
        assertEquals(scores.getTotalEffortRaw(), scores.getBlockEffortSum(), 0.01);
    }
    @Test
    void dryRunFlagDefaultsToOffSoEnforcedBehaviorIsPreserved() {
        RunArgs args = new RunArgs();
        assertFalse(args.isDriverScoreCapDryRun(),
                "default must keep the cap enforced — dry-run is opt-in, never the default");
    }
    @Test
    void dryRunSkipsClippingButKeepsGlobalCapAppliedFlag() {
        RunArgs args = neutralMultiplierArgs();
        args.setDriverScoreCapDryRun(true);
        DriverScaler scaler = uniformScaler(1, 100);
        // Same shape as globalCapClipsTotalEffortWhenSumExceedsBudget — bucketQuantile=5 → globalCap=12.5,
        // but driverScore for 80/80/80 ≫ 12.5, so the cap WOULD bind under enforcement.
        PreComputedScores scores = calculateWithQuantiles(args, scaler, newMethodBlock(80, 80, 80, false),
                /*projectStatements*/ 1000, /*filesChanged*/ 1, 5, 0, 0, 0);

        assertTrue(scores.isGlobalCapApplied(),
                "globalCapApplied must still reflect 'cap would clip' under dry-run — abuse signals depend on it");
        assertTrue(scores.isGlobalCapDryRun(), "globalCapDryRun must mirror the args flag onto the scoring output");
        assertEquals(scores.getTotalEffortRaw(), scores.getBlockEffortSum(), 0.01,
                "blockEffortSum must equal totalEffortRaw under dry-run — cap is audited, not enforced");
        assertTrue(scores.getTotalEffortRaw() > scores.getGlobalCap(),
                "sanity check: totalEffortRaw must exceed globalCap or the cap test isn't actually meaningful");
    }
    @Test
    void dryRunDoesNotChangeOutputWhenCapWouldNotBind() {
        RunArgs args = neutralMultiplierArgs();
        args.setDriverScoreCapDryRun(true);
        DriverScaler scaler = uniformScaler(1, 100);
        // Generous quantile so the cap would never bind regardless of dry-run.
        PreComputedScores scores = calculateWithQuantiles(args, scaler, newMethodBlock(80, 80, 80, false),
                1000, 1, 100, 0, 0, 0);

        assertFalse(scores.isGlobalCapApplied(),
                "dry-run is irrelevant when the cap would not bind anyway");
        assertTrue(scores.isGlobalCapDryRun(), "globalCapDryRun mirrors the args flag whether the cap would bind or not");
        assertEquals(scores.getTotalEffortRaw(), scores.getBlockEffortSum(), 0.01);
    }
    @Test
    void dryRunStillFiresGlobalCapDriverAbuseSignal() {
        RunArgs args = neutralMultiplierArgs();
        args.setDriverScoreCapDryRun(true);
        DriverScaler scaler = uniformScaler(1, 100);
        CodeBlockChange giant = newMethodBlock(200, 200, 200, false);
        CodeBlockChange tiny = newMethodBlock(5, 5, 5, false);

        LlmScoringRequest request = LlmScoringRequest.builder()
                .changeSummary(ChangeSummary.builder().totalFilesChanged(1).build())
                .codeBlockChanges(List.of(giant, tiny))
                .methodScalerProd(scaler).methodScalerTest(scaler)
                .constructorScalerProd(scaler).constructorScalerTest(scaler)
                .build();
        PreComputedScores scores = new VolumeScoreCalculator(args).calculate(sized(request, 5));

        assertTrue(scores.isGlobalCapApplied(), "the cap would bind on the giant block");
        assertTrue(scores.isGlobalCapDryRun(), "dry-run mirrored onto the score");
        assertEquals(scores.getTotalEffortRaw(), scores.getBlockEffortSum(), 0.01,
                "dry-run leaves blockEffortSum untouched — the volume score is uncapped");
        CodeBlockEffort dominant = scores.getCodeBlockEfforts().stream()
                .max((a, b) -> Double.compare(a.getEffort(), b.getEffort())).orElseThrow();
        assertTrue(dominant.isGlobalCapDriver(),
                "globalCapDriver must still flag the dominant block under dry-run — that is the abuse signal we want in the DB");
    }
    @Test
    void enforcedCapClipsBlockEffortSumExactlyAtGlobalCap() {
        RunArgs args = neutralMultiplierArgs();
        // dry-run defaults to false — same as globalCapClipsTotalEffortWhenSumExceedsBudget but asserting strictly
        DriverScaler scaler = uniformScaler(1, 100);
        PreComputedScores scores = calculateWithQuantiles(args, scaler, newMethodBlock(80, 80, 80, false),
                1000, 1, 5, 0, 0, 0);

        assertFalse(scores.isGlobalCapDryRun(), "default is enforced mode");
        assertTrue(scores.isGlobalCapApplied());
        assertEquals(scores.getGlobalCap(), scores.getBlockEffortSum(), 0.01,
                "enforced mode must clip blockEffortSum to globalCap — anything else is a regression of the cap");
    }
    private static RunArgs neutralMultiplierArgs() {
        RunArgs args = new RunArgs();
        args.setAddMultiplierBase(1.0);
        args.setAddMultiplierScale(0.0);
        args.setModifyMultiplierBase(1.0);
        args.setModifyMultiplierScale(0.0);
        args.setModifyMultiplierCap(0.0);
        return args;
    }

    private static DriverScaler uniformScaler(int min, int max) {
        List<DriverScaler.Sample> samples = Lists.newArrayList();
        for (int i = min; i <= max; i++) {
            samples.add(new DriverScaler.Sample(i, i, i));
        }
        return DriverScaler.of(samples);
    }
    private static CodeBlockChange newMethodBlock(int lines, int ncss, int invocations, boolean isTest) {
        return CodeBlockChange.builder()
                .operation(Operation.NEW)
                .name("doWork")
                .file("Foo.java")
                .nonCommentCodeLines(lines)
                .bodyCodeLines(lines)
                .nonCommentCodeStatements(ncss)
                .directInvocationCount(invocations)
                .totalLinesChanged(lines)
                .isConstructor(false)
                .isTest(isTest)
                .build();
    }

    @Test
    void testBlockEffortIsMultipliedByTestCodeScoreMultiplier() {
        RunArgs args = new RunArgs();
        DriverScaler scaler = uniformScaler(1, 100);
        CodeBlockChange prod = newMethodBlock(50, 50, 50, false);
        CodeBlockChange test = newMethodBlock(50, 50, 50, true);

        List<CodeBlockEffort> efforts = VolumeScoreCalculator.calculateCodeBlockEfforts(
                List.of(prod, test),
                scaler, scaler, scaler, scaler,
                0, 0, 0, 0,
                1.0, 1.0, args.getTestCodeScoreMultiplier(), args.getDriverFactorMaxDeviation(), false);

        double prodEffort = efforts.stream().filter(not(CodeBlockEffort::isTest)).findFirst().orElseThrow().getEffort();
        double testEffort = efforts.stream().filter(CodeBlockEffort::isTest).findFirst().orElseThrow().getEffort();

        assertEquals(prodEffort * args.getTestCodeScoreMultiplier(), testEffort, 0.01,
                "test block effort must equal prod effort × testCodeScoreMultiplier");
    }
    @Test
    void configFileEffortIsDiscountedByConfigFileScoreMultiplier() {
        RunArgs args = neutralMultiplierArgs();
        FileChange pom = FileChange.builder().path("pom.xml").isConfig(true).linesAdded(10).linesDeleted(4).build();

        PreComputedScores scores = calculateConfigOnly(args, pom);

        CodeBlockEffort config = scores.getCodeBlockEfforts().stream()
                .filter(CodeBlockEffort::isConfig).findFirst().orElseThrow();
        assertEquals(14.0, config.getDriverScore(), 0.001, "driverScore = linesAdded + linesDeleted (the diff factor collapses pairs)");
        assertEquals(14.0 * args.getConfigFileScoreMultiplier(), config.getEffort(), 0.001,
                "config effort = rawLines × modifyMult × configFileScoreMultiplier");
    }
    @Test
    void aFileChangedOnlyOutsideItsUnitsIsPricedByItsLines() {
        RunArgs args = neutralMultiplierArgs();

        double effort = calculateConfigOnly(args, FileChange.builder().path("theme.ts").linesAdded(1).linesDeleted(1).build()).getTotalEffortRaw();
        double java = calculateConfigOnly(args, FileChange.builder().path("Theme.java").linesAdded(1).linesDeleted(1).build()).getTotalEffortRaw();
        double table = calculateConfigOnly(args, FileChange.builder().path("table.ts").linesAdded(5000).linesDeleted(0).build()).getTotalEffortRaw();

        double removal = calculateConfigOnly(args, FileChange.builder().path("rules.ts").linesAdded(1).linesDeleted(40).build()).getTotalEffortRaw();

        assertEquals(2 * args.getConfigFileScoreMultiplier(), effort, 0.001);
        assertEquals(effort, removal, 0.001, "a unit removed beside a changed value is not a value written");
        assertEquals(0.0, java, 0.001, "a Java constant lies in its class, so a file without a scored unit stays free");
        assertEquals(args.getLinesOutsideUnitsMax() * args.getConfigFileScoreMultiplier(), table, 0.001, "a generated table is paid up to the bound");
    }
    @Test
    void configFileBucketBaselineDoesNotLoosenGlobalCap() {
        RunArgs args = neutralMultiplierArgs();
        DriverScaler scaler = uniformScaler(1, 100);
        CodeBlockChange code = newMethodBlock(50, 50, 50, false);

        LlmScoringRequest withoutConfig = codeRequest(scaler, code, /*files*/ 1, null);
        LlmScoringRequest withConfig = codeRequest(scaler, code, /*files*/ 2,
                FileChange.builder().path("pom.xml").isConfig(true).linesAdded(500).linesDeleted(0).build());

        PreComputedScores a = new VolumeScoreCalculator(args).calculate(sized(withoutConfig, 5));
        PreComputedScores b = new VolumeScoreCalculator(args).calculate(sized(withConfig, 5));

        assertEquals(a.getTotalBaseline(), b.getTotalBaseline(), 0.001,
                "a huge config edit must not inflate the global-cap baseline");
        assertEquals(a.getGlobalCap(), b.getGlobalCap(), 0.001);
    }
    @Test
    void configFileDriverScoreExcludedFromEffectiveStatements() {
        RunArgs args = neutralMultiplierArgs();
        FileChange pom = FileChange.builder().path("pom.xml").isConfig(true).linesAdded(40).linesDeleted(0).build();

        PreComputedScores scores = calculateConfigOnly(args, pom);

        assertEquals(0, scores.getTotalEffectiveStatements(),
                "config lines are not statements and must not inflate effective statements");
    }
    @Test
    void defaultDeleteRewardWeightIsPointTwo() {
        assertEquals(0.2, new RunArgs().getDeleteRewardWeight(), 0.0,
                "deletion-only files are rewarded at 20% of an equivalent modify by default");
    }
    @Test
    void deletionOnlyFileEarnsConfiguredFractionOfEquivalentModify() {
        DriverScaler scaler = uniformScaler(1, 100);
        double weight = 0.2;

        double deleteEffort = VolumeScoreCalculator.calculateDeletionOnlyFileEfforts(
                List.of(deletionOnlyFile(40, false)), Set.of(), scaler, scaler, MODIFY_MULT, TEST_MULT, weight, false, 0, 0, 0.0)
                .get(0).getEffort();
        double modifyEffort = VolumeScoreCalculator.calculateCodeBlockEfforts(
                List.of(newModifyBlock(40, 40, 0)), scaler, scaler, scaler, scaler,
                0, 0, 0, 0, ADD_MULT, MODIFY_MULT, TEST_MULT, NO_CLAMP, false)
                .get(0).getEffort();

        assertEquals(weight * modifyEffort, deleteEffort, 0.001,
                "a deletion-only file must earn exactly deleteRewardWeight × the same-size true_modify effort (≤ 20%)");
        assertTrue(deleteEffort < modifyEffort, "a removal must always score below the equivalent in-place modification");
    }
    @Test
    void defaultDeleteRewardCeilingIsTenQuantileUnits() {
        assertEquals(10.0, new RunArgs().getDeleteRewardMaxQuantileUnits(), 0.0,
                "a commit's total deletion reward is capped at ten p95-sized method removals by default");
    }
    @Test
    void massDeletionIsClampedToTheQuantileCeiling() {
        DriverScaler scaler = uniformScaler(1, 100);
        int quantile = 20;
        double maxUnits = 10.0;

        /**
         * 40 files × 60 deleted lines each. Every file is individually unremarkable, so the per-block
         * global cap would never bind — this is exactly the shape the absolute ceiling exists to bound.
         */
        List<FileChange> sweep = Lists.newArrayList();
        for (int i = 0; i < 40; i++) {
            sweep.add(FileChange.builder().path("Gone" + i + ".java")
                    .changeType(LlmScoringRequest.FileChangeType.MODIFIED).isConfig(false)
                    .linesJustificationRequired(true).linesAdded(0).linesDeleted(60).build());
        }

        double clamped = VolumeScoreCalculator.calculateDeletionOnlyFileEfforts(
                sweep, Set.of(), scaler, scaler, MODIFY_MULT, TEST_MULT, 0.2, false, quantile, quantile, maxUnits)
                .stream().mapToDouble(CodeBlockEffort::getEffort).sum();
        double unclamped = VolumeScoreCalculator.calculateDeletionOnlyFileEfforts(
                sweep, Set.of(), scaler, scaler, MODIFY_MULT, TEST_MULT, 0.2, false, quantile, quantile, 0.0)
                .stream().mapToDouble(CodeBlockEffort::getEffort).sum();

        assertEquals(maxUnits * quantile * MODIFY_MULT * 0.2, clamped, 0.001,
                "total deletion effort must land exactly on maxQuantileUnits × quantile × modifyMult × weight");
        assertTrue(clamped < unclamped, "the ceiling must actually reduce a mass deletion's reward");
    }
    @Test
    void modestDeletionIsUntouchedByTheCeiling() {
        DriverScaler scaler = uniformScaler(1, 100);

        double clamped = VolumeScoreCalculator.calculateDeletionOnlyFileEfforts(
                List.of(deletionOnlyFile(40, false)), Set.of(), scaler, scaler, MODIFY_MULT, TEST_MULT, 0.2, false, 20, 20, 10.0)
                .get(0).getEffort();
        double unclamped = VolumeScoreCalculator.calculateDeletionOnlyFileEfforts(
                List.of(deletionOnlyFile(40, false)), Set.of(), scaler, scaler, MODIFY_MULT, TEST_MULT, 0.2, false, 0, 0, 0.0)
                .get(0).getEffort();

        assertEquals(unclamped, clamped, 0.001,
                "an everyday removal sits far below the ceiling and must score identically to the uncapped path");
    }
    /**
     * the ceiling counts p95-sized method removals, and a test file's effort is priced on the test scaler —
     * clipping it against the production quantile scored dead-test removal below identical dead-production
     * removal in any project whose test methods are the larger of the two, for a reason the model states
     * nowhere
     */
    @Test
    void testOnlySweepIsClippedAgainstTheTestQuantile() {
        DriverScaler scaler = uniformScaler(1, 100);
        List<FileChange> sweep = Lists.newArrayList();
        for (int i = 0; i < 40; i++) {
            sweep.add(deletionOnlyFile(60, true));
        }

        double blended = deletionEffortSum(sweep, scaler, 5, 40);
        double testQuantileOnly = deletionEffortSum(sweep, scaler, 0, 40);
        double productionQuantileOnly = deletionEffortSum(sweep, scaler, 5, 0);

        assertEquals(testQuantileOnly, blended, 0.001,
                "a sweep deleting only test code must be clipped against the test quantile whether or not the project also has a production one");
        assertTrue(blended > productionQuantileOnly,
                "the smaller production quantile must not bound a removal that contains no production code");
    }
    private static double deletionEffortSum(List<FileChange> sweep, DriverScaler scaler, int quantileProd, int quantileTest) {
        return VolumeScoreCalculator.calculateDeletionOnlyFileEfforts(
                sweep, Set.of(), scaler, scaler, MODIFY_MULT, TEST_MULT, 0.2, false, quantileProd, quantileTest, 10.0)
                .stream().mapToDouble(CodeBlockEffort::getEffort).sum();
    }
    @Test
    void deletionCeilingIsInertWithoutABucketQuantile() {
        DriverScaler scaler = uniformScaler(1, 100);

        double withoutQuantile = VolumeScoreCalculator.calculateDeletionOnlyFileEfforts(
                List.of(deletionOnlyFile(4000, false)), Set.of(), scaler, scaler, MODIFY_MULT, TEST_MULT, 0.2, false, 0, 0, 10.0)
                .get(0).getEffort();
        double uncapped = VolumeScoreCalculator.calculateDeletionOnlyFileEfforts(
                List.of(deletionOnlyFile(4000, false)), Set.of(), scaler, scaler, MODIFY_MULT, TEST_MULT, 0.2, false, 0, 0, 0.0)
                .get(0).getEffort();

        assertEquals(uncapped, withoutQuantile, 0.001,
                "an empty bucket population yields no ceiling — the reward must pass through rather than collapse to zero");
    }
    @Test
    void deletionRewardProducesNothingWhenWeightZero() {
        DriverScaler scaler = uniformScaler(1, 100);
        assertTrue(VolumeScoreCalculator.calculateDeletionOnlyFileEfforts(
                List.of(deletionOnlyFile(40, false)), Set.of(), scaler, scaler, MODIFY_MULT, TEST_MULT, 0.0, false, 0, 0, 0.0).isEmpty(),
                "weight 0 disables the deletion reward");
    }
    @Test
    void fileWithAnyAddedLineIsNotDeletionOnly() {
        DriverScaler scaler = uniformScaler(1, 100);
        FileChange mixed = FileChange.builder().path("Foo.java")
                .changeType(LlmScoringRequest.FileChangeType.MODIFIED).isConfig(false)
                .linesJustificationRequired(true).linesAdded(3).linesDeleted(20).build();

        assertTrue(VolumeScoreCalculator.calculateDeletionOnlyFileEfforts(
                List.of(mixed), Set.of(), scaler, scaler, MODIFY_MULT, TEST_MULT, 0.2, false, 0, 0, 0.0).isEmpty(),
                "a file with any added line keeps existing behavior — no separate deletion reward");
    }
    @Test
    void configAndWholeFileDeletionsAreExcluded() {
        DriverScaler scaler = uniformScaler(1, 100);
        FileChange config = FileChange.builder().path("pom.xml")
                .changeType(LlmScoringRequest.FileChangeType.MODIFIED).isConfig(true)
                .linesJustificationRequired(false).linesAdded(0).linesDeleted(20).build();
        FileChange removed = FileChange.builder().path("Gone.java")
                .changeType(LlmScoringRequest.FileChangeType.DELETED).isConfig(false)
                .linesJustificationRequired(true).linesAdded(0).linesDeleted(200).build();

        assertTrue(VolumeScoreCalculator.calculateDeletionOnlyFileEfforts(
                List.of(config, removed), Set.of(), scaler, scaler, MODIFY_MULT, TEST_MULT, 0.2, false, 0, 0, 0.0).isEmpty(),
                "config deletions are line-count scored elsewhere; whole-file removals are excluded");
    }
    @Test
    void deletionOnlyFileWithAScoredBlockIsNotRewardedAgain() {
        DriverScaler scaler = uniformScaler(1, 100);

        assertTrue(VolumeScoreCalculator.calculateDeletionOnlyFileEfforts(
                List.of(deletionOnlyFile(40, false)), Set.of("Foo.java"), scaler, scaler, MODIFY_MULT, TEST_MULT, 0.2, false, 0, 0, 0.0).isEmpty(),
                "a deletion-only file that already produced a scored code block must not be credited a second time");
    }
    @Test
    void deletionOnlyFileFlowsIntoBaseEffortViaCalculate() {
        DriverScaler scaler = uniformScaler(1, 100);
        LlmScoringRequest request = LlmScoringRequest.builder()
                .changeSummary(ChangeSummary.builder().totalFilesChanged(1).build())
                .codeBlockChanges(List.of())
                .fileChanges(List.of(deletionOnlyFile(40, false)))
                .methodScalerProd(scaler).methodScalerTest(scaler)
                .constructorScalerProd(scaler).constructorScalerTest(scaler)
                .build();

        RunArgs off = new RunArgs();
        off.setDeleteRewardWeight(0.0);
        RunArgs on = new RunArgs();
        PreComputedScores offScores = new VolumeScoreCalculator(off).calculate(sized(request, 0));
        PreComputedScores onScores = new VolumeScoreCalculator(on).calculate(sized(request, 0));

        assertEquals(0.0, offScores.getBaseEffort(), 0.001,
                "with the reward disabled a deletion-only commit still scores zero base effort");
        assertTrue(onScores.getBaseEffort() > 0.0,
                "the default reward gives a deletion-only commit positive base effort");
    }
    @Test
    void movedOutDeletionsEarnNothingWhileGenuineRemovalsKeepTheReward() {
        RunArgs args = new RunArgs();
        DriverScaler scaler = uniformScaler(1, 100);
        LlmScoringRequest request = LlmScoringRequest.builder()
                .changeSummary(ChangeSummary.builder().totalFilesChanged(1).build())
                .codeBlockChanges(List.of())
                .fileChanges(List.of(deletionOnlyFile(40, false)))
                .methodScalerProd(scaler).methodScalerTest(scaler)
                .constructorScalerProd(scaler).constructorScalerTest(scaler)
                .build();
        PreComputedScores pre = new VolumeScoreCalculator(args).calculate(sized(request, 0));

        PreComputedScores allMovedOut = new VolumeScoreCalculator(args)
                .recompute(pre, prices(args, FileDiffClassification.builder().file("Foo.java").movedDeleted(List.of(1, 2)).build()), Map.of(), Map.of());
        PreComputedScores genuineRemoval = new VolumeScoreCalculator(args)
                .recompute(pre, prices(args, FileDiffClassification.builder().file("Foo.java").pureDelete(List.of(1, 2)).build()), Map.of(), Map.of());

        assertEquals(0.0, allMovedOut.getBaseEffort(), 0.001,
                "a file whose deletions are all moved-out (deletion factor 0) earns no deletion reward — the move is scored on the added side");
        assertTrue(genuineRemoval.getBaseEffort() > 0.0,
                "a genuine removal (deletion factor 1.0) keeps the full deletion reward");
    }
    private static LinePrices prices(RunArgs args, FileDiffClassification... files) {
        return new LinePrices(DiffClassification.builder().perFile(List.of(files)).build(), args.getMovedLineCoefficient());
    }
    private static FileChange deletionOnlyFile(int deletedLines, boolean isTest) {
        return FileChange.builder()
                .path("Foo.java")
                .changeType(LlmScoringRequest.FileChangeType.MODIFIED)
                .isConfig(false)
                .isTest(isTest)
                .linesJustificationRequired(true)
                .linesAdded(0)
                .linesDeleted(deletedLines)
                .build();
    }
    @Test
    void lineSplitSumsScaledLinesByOperationIncludingConfig() {
        RunArgs args = neutralMultiplierArgs();
        DriverScaler scaler = uniformScaler(1, 100);
        CodeBlockChange added = newMethodBlock(50, 50, 50, false);
        CodeBlockChange modified = CodeBlockChange.builder()
                .operation(Operation.MODIFY)
                .name("tweak")
                .file("Bar.java")
                .nonCommentCodeLines(40)
                .bodyCodeLines(40)
                .nonCommentCodeStatements(30)
                .totalLinesChanged(12)
                .isConstructor(false)
                .isTest(false)
                .build();
        FileChange pom = FileChange.builder().path("pom.xml").isConfig(true).linesAdded(500).linesDeleted(0).build();

        LlmScoringRequest request = LlmScoringRequest.builder()
                .changeSummary(ChangeSummary.builder().totalFilesChanged(3).build())
                .codeBlockChanges(List.of(added, modified))
                .fileChanges(List.of(pom))
                .methodScalerProd(scaler).methodScalerTest(scaler)
                .constructorScalerProd(scaler).constructorScalerTest(scaler)
                .build();
        PreComputedScores scores = new VolumeScoreCalculator(args).calculate(sized(request, 5));

        assertEquals(50, scores.getLinesNew(), "NEW block bills its full body lines");
        assertEquals(512, scores.getLinesModified(),
                "MODIFY block bills its capped changed lines plus the pom's 500 config lines");

        PreComputedScores recomputed = new VolumeScoreCalculator(args).recompute(scores, prices(args), Map.of(), Map.of());
        assertEquals(50, recomputed.getLinesNew(), "recompute with neutral factors preserves linesNew");
        assertEquals(512, recomputed.getLinesModified(), "recompute with neutral factors preserves linesModified");
    }
    @Test
    void configOnlyCommitReportsItsLinesAsModified() {
        RunArgs args = new RunArgs();
        FileChange pom = FileChange.builder().path("pom.xml").isConfig(true).linesAdded(6).linesDeleted(4).build();

        PreComputedScores scores = calculateConfigOnly(args, pom);

        assertEquals(0, scores.getLinesNew(), "config blocks are always MODIFY");
        assertEquals(10, scores.getLinesModified(), "added + deleted config lines, so line metrics see the commit");
        assertEquals(0, scores.getTotalEffectiveStatements(), "config still stays out of effective statements");
    }
    private static PreComputedScores calculateConfigOnly(RunArgs args, FileChange config) {
        LlmScoringRequest request = LlmScoringRequest.builder()
                .changeSummary(ChangeSummary.builder().totalFilesChanged(1).build())
                .codeBlockChanges(List.of())
                .fileChanges(List.of(config))
                .build();
        return new VolumeScoreCalculator(args).calculate(sized(request, 0));
    }
    private static LlmScoringRequest codeRequest(DriverScaler scaler, CodeBlockChange block, int filesChanged, FileChange config) {
        return LlmScoringRequest.builder()
                .changeSummary(ChangeSummary.builder().totalFilesChanged(filesChanged).build())
                .codeBlockChanges(List.of(block))
                .fileChanges(config == null ? List.of() : List.of(config))
                .methodScalerProd(scaler).methodScalerTest(scaler)
                .constructorScalerProd(scaler).constructorScalerTest(scaler)
                .build();
    }
    @Test
    void sizeFactorPushesModifyMultiplierUpAsProjectGrows() {
        RunArgs args = new RunArgs();
        DriverScaler scaler = uniformScaler(1, 100);
        CodeBlockChange block = newModifyBlock(50, 50, 50);

        PreComputedScores tinyProject = calculateWith(args, scaler, block, /*projectStatements*/ 100);
        PreComputedScores hugeProject = calculateWith(args, scaler, block, /*projectStatements*/ 10_000_000);

        assertTrue(hugeProject.getModifyMult() > tinyProject.getModifyMult(),
                "a larger project should produce a larger modifyMult via sizeFactor");
        double cap = 1.0 + args.getModifyMultiplierCap();
        assertTrue(hugeProject.getModifyMult() <= cap + 0.01,
                "modifyMult must never exceed 1 + modifyMultiplierCap regardless of project size");
    }
    @Test
    void sizeFactorPushesAddMultiplierDownAsProjectGrows() {
        RunArgs args = new RunArgs();
        DriverScaler scaler = uniformScaler(1, 100);
        CodeBlockChange block = newMethodBlock(50, 50, 50, false);

        PreComputedScores tinyProject = calculateWith(args, scaler, block, /*projectStatements*/ 100);
        PreComputedScores hugeProject = calculateWith(args, scaler, block, /*projectStatements*/ 10_000_000);

        double tinyAddMult = tinyProject.getAddMult();
        double hugeAddMult = hugeProject.getAddMult();

        assertTrue(tinyAddMult > hugeAddMult,
                "smaller projects should produce a larger addMult — add effort is dampened by size");
        double ceiling = args.getAddMultiplierBase() + args.getAddMultiplierScale();
        assertTrue(tinyAddMult <= ceiling + 0.01,
                "addMult must never exceed addMultiplierBase + addMultiplierScale (the small-project limit)");
        assertTrue(hugeAddMult > args.getAddMultiplierBase(),
                "addMult approaches addMultiplierBase from above as the project grows");
        assertTrue(hugeAddMult < 1.0,
                "default addMultiplierBase below 1.0 discounts new code in large projects");
    }
    @Test
    void filesScopeMultiplierIsOneForSingleFile() {
        RunArgs args = new RunArgs();
        DriverScaler scaler = uniformScaler(1, 100);

        PreComputedScores scores = calculateWith(args, scaler, newMethodBlock(10, 10, 10, false), 1000, /*filesChanged*/ 1);

        assertEquals(1.0, scores.getFilesScopeMultiplier(), 0.001,
                "a single-file commit must not receive any files-scope bonus");
    }
    @Test
    void filesScopeMultiplierIsCappedAtFilesScopeMaxBonus() {
        RunArgs args = new RunArgs();
        DriverScaler scaler = uniformScaler(1, 100);

        PreComputedScores scores = calculateWith(args, scaler, newMethodBlock(10, 10, 10, false), 1000, /*filesChanged*/ 1024);

        double ceiling = 1.0 + args.getFilesScopeMaxBonus();
        assertTrue(scores.getFilesScopeMultiplier() <= ceiling + 0.001,
                "a many-files commit must not exceed 1 + filesScopeMaxBonus regardless of how many files");
        assertTrue(scores.getFilesScopeMultiplier() > 1.0,
                "multi-file commits still receive a positive (if bounded) bonus");
    }
    @Test
    void filesScopeMultiplierGrowsWithMoreFiles() {
        RunArgs args = new RunArgs();
        DriverScaler scaler = uniformScaler(1, 100);

        PreComputedScores twoFiles = calculateWith(args, scaler, newMethodBlock(10, 10, 10, false), 1000, 2);
        PreComputedScores eightFiles = calculateWith(args, scaler, newMethodBlock(10, 10, 10, false), 1000, 8);

        assertTrue(eightFiles.getFilesScopeMultiplier() > twoFiles.getFilesScopeMultiplier(),
                "more files should produce a larger (but bounded) files-scope multiplier");
    }
    @Test
    void volumeExponentDampensLargerBlockEffortSums() {
        RunArgs args = new RunArgs();
        assertTrue(args.getVolumeExponent() < 1.0,
                "the default volumeExponent should be < 1.0 so large commits are sub-linearly dampened");

        DriverScaler scaler = uniformScaler(1, 100);
        PreComputedScores scores = calculateWith(args, scaler, newMethodBlock(80, 80, 80, false), 1000);

        double expectedVolume = Math.pow(scores.getBlockEffortSum(), args.getVolumeExponent())
                * scores.getFilesScopeMultiplier();
        assertEquals(expectedVolume, scores.getVolumeScore(), 0.1,
                "volumeScore must equal blockEffortSum^volumeExponent × filesScopeMultiplier");
    }
    @Test
    void baseEffortEqualsVolumeScoreAfterComplexityGroupDeletion() {
        RunArgs args = new RunArgs();
        DriverScaler scaler = uniformScaler(1, 100);

        PreComputedScores scores = calculateWith(args, scaler, newMethodBlock(50, 50, 50, false), 1000);

        assertEquals(scores.getVolumeScore(), scores.getBaseEffort(), 0.001,
                "with the complexity-multiplier group removed, baseEffort == volumeScore pre-LLM. "
                        + "FinalScoreCalculator later re-weights per-block efforts by the LLM's difficulty categories.");
    }

    @Test
    void blockMatchingBucketMedianHasZeroDeviationAndNoOutlierFlag() {
        DriverScaler scaler = uniformScaler(1, 100);
        CodeBlockChange block = newMethodBlock(50, 50, 50, false);

        List<CodeBlockEffort> efforts = VolumeScoreCalculator.calculateCodeBlockEfforts(
                List.of(block), scaler, scaler, scaler, scaler,
                0, 0, 0, 0, ADD_MULT, MODIFY_MULT, TEST_MULT, 0.25, false);

        CodeBlockEffort cbe = efforts.get(0);
        assertEquals(0.0, cbe.getBlockRatioDeviationNcss(), 0.001,
                "block S/L matches bucket ncss.p50/lines.p50 → zero deviation");
        assertEquals(0.0, cbe.getBlockRatioDeviationInvocations(), 0.001);
        assertFalse(cbe.isBlockRatioOutlier());
    }
    @Test
    void blockRatioOutlierFiresWhenDeviationExceedsThreshold() {
        DriverScaler scaler = uniformScaler(1, 100);
        CodeBlockChange ncssDense = newMethodBlock(10, 15, 10, false);

        List<CodeBlockEffort> efforts = VolumeScoreCalculator.calculateCodeBlockEfforts(
                List.of(ncssDense), scaler, scaler, scaler, scaler,
                0, 0, 0, 0, ADD_MULT, MODIFY_MULT, TEST_MULT, 0.25, false);

        CodeBlockEffort cbe = efforts.get(0);
        assertEquals(0.5, cbe.getBlockRatioDeviationNcss(), 0.01,
                "block S/L = 15/10 = 1.5; bucket ratio = 1.0 → deviation = |1.5-1.0|/1.0 = 0.5");
        assertTrue(cbe.isBlockRatioOutlier(),
                "deviation 0.5 > maxDeviation 0.25 → outlier flag fires");
    }
    @Test
    void modifyBlockSkipsBothNcssAndInvocationsDeviation() {
        DriverScaler scaler = uniformScaler(1, 100);
        CodeBlockChange modify = CodeBlockChange.builder()
                .operation(Operation.MODIFY)
                .name("doStuff").file("Foo.java")
                .nonCommentCodeLines(10)
                .bodyCodeLines(10)
                .nonCommentCodeStatements(15)
                .directInvocationCount(15)
                .totalLinesChanged(10)
                .effectiveInvocationsChanged(15)
                .isConstructor(false).isTest(false).build();

        List<CodeBlockEffort> efforts = VolumeScoreCalculator.calculateCodeBlockEfforts(
                List.of(modify), scaler, scaler, scaler, scaler,
                0, 0, 0, 0, ADD_MULT, MODIFY_MULT, TEST_MULT, 0.25, false);

        CodeBlockEffort cbe = efforts.get(0);
        assertEquals(0.0, cbe.getBlockRatioDeviationNcss(), 0.001,
                "MODIFY drops NCSS from the score → blockRatioDeviationNcss must be 0");
        assertEquals(0.0, cbe.getBlockRatioDeviationInvocations(), 0.001,
                "MODIFY effective invocs/lines is a diff-shape artifact, not block structure → deviation always 0");
        assertFalse(cbe.isBlockRatioOutlier(), "MODIFY blocks can never be ratio outliers — abuse signal lives in NEW blocks only");
    }
    @Test
    void globalCapDriverFiresOnlyWhenCapBindsAndShareExceedsThreshold() {
        RunArgs args = neutralMultiplierArgs();
        DriverScaler scaler = uniformScaler(1, 100);
        CodeBlockChange giant = newMethodBlock(200, 200, 200, false);
        CodeBlockChange tiny = newMethodBlock(5, 5, 5, false);

        LlmScoringRequest request = LlmScoringRequest.builder()
                .changeSummary(ChangeSummary.builder().totalFilesChanged(1).build())
                .codeBlockChanges(List.of(giant, tiny))
                .methodScalerProd(scaler).methodScalerTest(scaler)
                .constructorScalerProd(scaler).constructorScalerTest(scaler)
                .build();
        PreComputedScores scores = new VolumeScoreCalculator(args).calculate(sized(request, 5));

        assertTrue(scores.isGlobalCapApplied(), "tiny quantile vs giant block must trigger the global cap");
        CodeBlockEffort dominant = scores.getCodeBlockEfforts().stream()
                .max((a, b) -> Double.compare(a.getEffort(), b.getEffort())).orElseThrow();
        assertTrue(dominant.getEffortShare() > args.getDriverFactorMaxDeviation(),
                "the dominant block's effortShare should clearly exceed driverFactorMaxDeviation");
        assertTrue(dominant.isGlobalCapDriver(),
                "globalCapDriver must fire for the block whose effortShare > maxDeviation when cap binds");
    }
    @Test
    void globalCapDriverNeverFiresWhenCapDoesNotBind() {
        RunArgs args = neutralMultiplierArgs();
        DriverScaler scaler = uniformScaler(1, 100);
        PreComputedScores scores = calculateWithQuantiles(args, scaler, newMethodBlock(50, 50, 50, false),
                1000, 1, /*generous prod quantile*/ 1000, 0, 0, 0);

        assertFalse(scores.isGlobalCapApplied(), "generous quantile keeps the cap inactive");
        scores.getCodeBlockEfforts().forEach(cbe ->
                assertFalse(cbe.isGlobalCapDriver(), "globalCapDriver must never fire when the global cap is inactive"));
    }
    @Test
    void fileFlaggedAsAbusiveWhenMajorityOfBlocksAreOutliers() {
        DriverScaler scaler = uniformScaler(1, 100);
        CodeBlockChange outlier1 = blockInFile("A.java", 10, 15, 10);
        CodeBlockChange outlier2 = blockInFile("A.java", 10, 18, 10);
        CodeBlockChange normal = blockInFile("A.java", 50, 50, 50);

        List<CodeBlockEffort> efforts = VolumeScoreCalculator.calculateCodeBlockEfforts(
                List.of(outlier1, outlier2, normal),
                scaler, scaler, scaler, scaler,
                0, 0, 0, 0, ADD_MULT, MODIFY_MULT, TEST_MULT, 0.25, false);

        VolumeScoreCalculator.FileEffort fileEffort = VolumeScoreCalculator.groupByFile(efforts).get(0);
        assertEquals(2, fileEffort.getBlocksFlaggedAsRatioOutlier());
        assertTrue(fileEffort.isFileFlaggedAsAbusive(),
                "2 of 3 blocks are outliers → strict majority rule (count*2 > total) flags the file");
    }
    @Test
    void fileNotFlaggedWhenOutliersAreMinority() {
        DriverScaler scaler = uniformScaler(1, 100);
        CodeBlockChange outlier = blockInFile("B.java", 10, 15, 10);
        CodeBlockChange normal1 = blockInFile("B.java", 50, 50, 50);
        CodeBlockChange normal2 = blockInFile("B.java", 50, 50, 50);

        List<CodeBlockEffort> efforts = VolumeScoreCalculator.calculateCodeBlockEfforts(
                List.of(outlier, normal1, normal2),
                scaler, scaler, scaler, scaler,
                0, 0, 0, 0, ADD_MULT, MODIFY_MULT, TEST_MULT, 0.25, false);

        VolumeScoreCalculator.FileEffort fileEffort = VolumeScoreCalculator.groupByFile(efforts).get(0);
        assertEquals(1, fileEffort.getBlocksFlaggedAsRatioOutlier());
        assertFalse(fileEffort.isFileFlaggedAsAbusive(),
                "1 of 3 outliers → no strict majority → file not flagged");
    }
    private static CodeBlockChange blockInFile(String file, int lines, int ncss, int invocations) {
        return CodeBlockChange.builder()
                .operation(Operation.NEW)
                .name("m_" + lines + "_" + ncss).file(file)
                .nonCommentCodeLines(lines)
                .bodyCodeLines(lines)
                .nonCommentCodeStatements(ncss)
                .directInvocationCount(invocations)
                .totalLinesChanged(lines)
                .isConstructor(false).isTest(false).build();
    }

    @Test
    void staticAnalysisProdErrorRuleCarriesFullPenalty() {
        RunArgs args = new RunArgs();
        CodeBlockChange prod = newMethodBlock(50, 50, 50, false);
        prod.getDiagnostics().add(errorDiagnostic("AvoidThrowingRawExceptionTypes", true));

        StaticAnalysisPreComputed sa = new VolumeScoreCalculator(args)
                .calculateStaticAnalysisPenalty(LlmScoringRequest.builder().codeBlockChanges(List.of(prod)).build());

        assertEquals(1, sa.getIntroducedCount());
        assertEquals(0, sa.getTestOnlyIntroducedCount());
        assertEquals(StaticAnalysisCategory.HAS_VIOLATIONS, sa.getCategory());
        assertEquals(Precision.round(args.getStaticAnalysisIntroducedPenalty(), 2), sa.getRecommendedImpact(), 0.001);
    }
    @Test
    void staticAnalysisTestOnlyErrorRuleIsDiscountedByTestCodePenaltyWeight() {
        RunArgs args = new RunArgs();
        CodeBlockChange test = newMethodBlock(50, 50, 50, true);
        test.getDiagnostics().add(errorDiagnostic("MethodNamingConventions", true));

        StaticAnalysisPreComputed sa = new VolumeScoreCalculator(args)
                .calculateStaticAnalysisPenalty(LlmScoringRequest.builder().codeBlockChanges(List.of(test)).build());

        assertEquals(1, sa.getIntroducedCount());
        assertEquals(1, sa.getTestOnlyIntroducedCount());
        assertEquals(StaticAnalysisCategory.HAS_VIOLATIONS, sa.getCategory());
        assertEquals(Precision.round(args.getStaticAnalysisIntroducedPenalty() * args.getTestCodePenaltyWeight(), 2),
                sa.getRecommendedImpact(), 0.001);
        assertTrue(Math.abs(sa.getRecommendedImpact()) < Math.abs(args.getStaticAnalysisIntroducedPenalty()),
                "test-only introduced rule must be penalized below the full introduced penalty");
    }
    @Test
    void staticAnalysisRuleSeenInProdAndTestCountsAsProd() {
        RunArgs args = new RunArgs();
        CodeBlockChange prod = newMethodBlock(50, 50, 50, false);
        CodeBlockChange test = newMethodBlock(50, 50, 50, true);
        prod.getDiagnostics().add(errorDiagnostic("AvoidThrowingRawExceptionTypes", true));
        test.getDiagnostics().add(errorDiagnostic("AvoidThrowingRawExceptionTypes", true));

        StaticAnalysisPreComputed sa = new VolumeScoreCalculator(args)
                .calculateStaticAnalysisPenalty(LlmScoringRequest.builder().codeBlockChanges(List.of(prod, test)).build());

        assertEquals(1, sa.getIntroducedCount());
        assertEquals(0, sa.getTestOnlyIntroducedCount());
        assertEquals(Precision.round(args.getStaticAnalysisIntroducedPenalty(), 2), sa.getRecommendedImpact(), 0.001);
    }
    @Test
    void staticAnalysisCleanWhenOnlyPreExistingErrors() {
        RunArgs args = new RunArgs();
        CodeBlockChange test = newMethodBlock(50, 50, 50, true);
        test.getDiagnostics().add(errorDiagnostic("MethodNamingConventions", false));

        StaticAnalysisPreComputed sa = new VolumeScoreCalculator(args)
                .calculateStaticAnalysisPenalty(LlmScoringRequest.builder().codeBlockChanges(List.of(test)).build());

        assertEquals(0, sa.getIntroducedCount());
        assertEquals(0, sa.getTestOnlyIntroducedCount());
        assertEquals(1, sa.getPreExistingCount());
        assertEquals(StaticAnalysisCategory.CLEAN, sa.getCategory());
        assertEquals(Precision.round(args.getStaticAnalysisCleanBonus(), 2), sa.getRecommendedImpact(), 0.001);
    }
    /**
     * absent measurements must not be mistaken for a clean result: with collection switched off every commit would
     * otherwise collect the clean bonus, so the two ignore flags would act as a project-wide score multiplier.
     */
    @Test
    void ignoredDiagnosticsEarnNoCleanBonus() {
        RunArgs args = new RunArgs();
        args.setIgnoreDiagnostics(true);

        StaticAnalysisPreComputed sa = new VolumeScoreCalculator(args).calculateStaticAnalysisPenalty(
                LlmScoringRequest.builder().codeBlockChanges(List.of(newMethodBlock(50, 50, 50, false))).build());

        assertEquals(0, sa.getIntroducedCount());
        assertEquals(0.0, sa.getRecommendedImpact(), 0.001);
    }
    @Test
    void ignoredCpdEarnsNoCleanBonus() {
        RunArgs args = new RunArgs();
        args.setIgnoreCpd(true);

        CpdPreComputed cpd = new VolumeScoreCalculator(args).calculateCpdPenalty(LlmScoringRequest.builder().build());

        assertEquals(0, cpd.getTotalClones());
        assertEquals(0.0, cpd.getRecommendedImpact(), 0.001);
    }
    @Test
    void collectedButEmptyCpdStillEarnsTheCleanBonus() {
        RunArgs args = new RunArgs();

        CpdPreComputed cpd = new VolumeScoreCalculator(args).calculateCpdPenalty(LlmScoringRequest.builder().build());

        assertEquals(Precision.round(args.getCpdCleanBonus(), 2), cpd.getRecommendedImpact(), 0.001);
    }
    private static DiagnosticInfo errorDiagnostic(String ruleId, boolean introduced) {
        return DiagnosticInfo.builder()
                .tool("pmd")
                .ruleId(ruleId)
                .severity(LlmScoringRequest.DiagnosticSeverity.ERROR)
                .introducedInCommit(introduced)
                .build();
    }
    private static CodeBlockChange newModifyBlock(int lines, int ncss, int invocations) {
        return CodeBlockChange.builder()
                .operation(Operation.MODIFY)
                .name("updateWork")
                .file("Foo.java")
                .nonCommentCodeLines(lines)
                .bodyCodeLines(lines)
                .nonCommentCodeStatements(ncss)
                .directInvocationCount(invocations)
                .totalLinesChanged(lines)
                .effectiveInvocationsChanged(invocations)
                .isConstructor(false)
                .isTest(false)
                .build();
    }
    private static PreComputedScores calculateWith(RunArgs args, DriverScaler scaler, CodeBlockChange block, long projectStatements) {
        return calculateWith(args, scaler, block, projectStatements, 1);
    }
    private static PreComputedScores calculateWith(RunArgs args, DriverScaler scaler, CodeBlockChange block, long projectStatements, int filesChanged) {
        return calculateWithQuantiles(args, scaler, block, projectStatements, filesChanged, 0, 0, 0, 0);
    }
    private static PreComputedScores calculateWithQuantiles(RunArgs args, DriverScaler scaler, CodeBlockChange block,
            long projectStatements, int filesChanged,
            int methodCapQuantileProd, int methodCapQuantileTest,
            int constructorCapQuantileProd, int constructorCapQuantileTest) {
        LlmScoringRequest request = LlmScoringRequest.builder()
                .changeSummary(ChangeSummary.builder().totalFilesChanged(filesChanged).build())
                .codeBlockChanges(List.of(block))
                .methodScalerProd(scaler)
                .methodScalerTest(scaler)
                .constructorScalerProd(scaler)
                .constructorScalerTest(scaler)
                .projectTotalStatements(projectStatements)
                .projectTotalMethods(100)
                .methodCapQuantileProd(methodCapQuantileProd)
                .methodCapQuantileTest(methodCapQuantileTest)
                .constructorCapQuantileProd(constructorCapQuantileProd)
                .constructorCapQuantileTest(constructorCapQuantileTest)
                .build();
        return new VolumeScoreCalculator(args).calculate(request);
    }
    /** the request of a project of 1,000 statements and 100 methods, whose 95th-percentile production method is the given size */
    private static LlmScoringRequest sized(LlmScoringRequest request, int methodCapQuantileProd) {
        request.setProjectTotalStatements(1000);
        request.setProjectTotalMethods(100);
        request.setMethodCapQuantileProd(methodCapQuantileProd);
        return request;
    }
}
