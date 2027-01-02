package io.codiqo.llm;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.OffsetDateTime;

import org.apache.commons.lang3.StringUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import com.google.common.collect.Lists;

import io.codiqo.api.RunArgs;
import io.codiqo.api.diff.CommentSyntax;
import io.codiqo.api.diff.IneffectiveLineFilter;
import io.codiqo.client.model.AnalysisBuildFailureModel;
import io.codiqo.client.model.AnalysisExcludeCategory;
import io.codiqo.client.model.AnalysisSubmissionModel;
import io.codiqo.client.model.CloneLocationModel;
import io.codiqo.client.model.CloneModel;
import io.codiqo.client.model.CodeUnitModel;
import io.codiqo.client.model.CommitModel;
import io.codiqo.client.model.CoverageModel;
import io.codiqo.client.model.DiagnosticModel;
import io.codiqo.client.model.DimensionStatsModel;
import io.codiqo.client.model.DriverScalerModel;
import io.codiqo.client.model.DriverScalersModel;
import io.codiqo.client.model.DuplicationReportModel;
import io.codiqo.client.model.FileChangeModel;
import io.codiqo.client.model.FullProjectCoverageModel;
import io.codiqo.client.model.JavaInfoModel;
import io.codiqo.client.model.LineCoverageModel;
import io.codiqo.client.model.LocationModel;
import io.codiqo.client.model.MetricsModel;
import io.codiqo.client.model.ProjectMetricsModel;
import io.codiqo.client.model.ProjectModel;
import io.codiqo.client.model.ProjectQualityModel;
import io.codiqo.client.model.SymbolKindModel;
import io.codiqo.llm.schema.LlmScoringRequest;
import io.codiqo.llm.schema.LlmScoringRequest.CoverageInfo;
import io.codiqo.llm.schema.LlmScoringRequest.DuplicationInfo.CloneDetail;
import io.codiqo.llm.schema.LlmScoringRequest.FileChange;
import io.codiqo.llm.schema.LlmScoringRequest.FileChangeType;

class SubmissionToRequestMapperTest {
    private static final String METHOD_DIFF =
            """
        --- a/Foo.java
        +++ b/Foo.java
        @@ -1,2 +1,6 @@
         package com.example;
        +import java.util.List;
        +// a comment
        +int realCode = 1;
        +
         class Foo {}
        """;

    private final SubmissionToRequestMapper mapper = new SubmissionToRequestMapper(new RunArgs());

    @Test
    void happyPathCopiesCommitAndProjectIdentity() {
        AnalysisSubmissionModel submission = baseSubmission();

        LlmScoringRequest request = mapper.apply(submission);

        assertEquals("abc123", request.getCommitHash());
        assertEquals("test commit", request.getCommitMessage());
        assertEquals("Jane", request.getAuthor());
        assertEquals("main", request.getBranch());
        assertEquals("proj-1", request.getRepository());
        assertFalse(request.isRevertCommit());
    }

    @Test
    void emptyBranchesListMapsToNullBranch() {
        AnalysisSubmissionModel submission = baseSubmission();
        submission.getCommit().setBranches(Lists.newArrayList());

        LlmScoringRequest request = mapper.apply(submission);

        assertNull(request.getBranch(), "commit reachable only from noisy branches → branch is null, not IOOBE");
    }

    @Test
    void revertCommitFlagIsLiftedFromCommitModel() {
        AnalysisSubmissionModel submission = baseSubmission();
        submission.getCommit().setIsRevert(true);
        submission.getCommit().setRevertedCommitId("deadbeef");

        LlmScoringRequest request = mapper.apply(submission);

        assertTrue(request.isRevertCommit());
        assertEquals("deadbeef", request.getRevertedCommitId());
    }

    @Test
    void nullIsRevertTreatedAsFalseViaBooleanTrueEquals() {
        AnalysisSubmissionModel submission = baseSubmission();
        submission.getCommit().setIsRevert(null);

        LlmScoringRequest request = mapper.apply(submission);

        assertFalse(request.isRevertCommit(), "null isRevert must not NPE; Boolean.TRUE.equals policy");
    }

    @ParameterizedTest
    @EnumSource(FileChangeModel.ChangeTypeEnum.class)
    void fileChangeTypeIsExhaustivelyMapped(FileChangeModel.ChangeTypeEnum input) {
        AnalysisSubmissionModel submission = baseSubmission();
        submission.getFiles().get(0).setChangeType(input);

        LlmScoringRequest request = mapper.apply(submission);

        FileChangeType mapped = request.getFileChanges().get(0).getChangeType();
        assertNotNull(mapped);
    }

    @ParameterizedTest
    @EnumSource(CodeUnitModel.OperationEnum.class)
    void codeUnitOperationIsExhaustivelyMapped(CodeUnitModel.OperationEnum input) {
        AnalysisSubmissionModel submission = baseSubmission();
        submission.getFiles().get(0).getCodeUnits().get(0).setOperation(input);

        mapper.apply(submission);
    }

    @ParameterizedTest
    @EnumSource(DiagnosticModel.SeverityEnum.class)
    void diagnosticSeverityIsExhaustivelyMapped(DiagnosticModel.SeverityEnum input) {
        AnalysisSubmissionModel submission = baseSubmission();
        CodeUnitModel method = submission.getFiles().get(0).getCodeUnits().get(0);
        DiagnosticModel diag = new DiagnosticModel();
        diag.setRuleId("R1");
        diag.setSeverity(input);
        diag.setMessage("boom");
        diag.setLocation(location(3, 3));
        method.setDiagnostics(Lists.newArrayList(List.of(diag)));

        LlmScoringRequest request = mapper.apply(submission);

        assertNotNull(request.getCodeBlockChanges().get(0).getDiagnostics().get(0).getSeverity());
    }

    @Test
    void devNullPathFallsBackToPreviousPath() {
        AnalysisSubmissionModel submission = baseSubmission();
        FileChangeModel file = submission.getFiles().get(0);
        file.setPath("/dev/null");
        file.setPreviousPath("OldFoo.java");

        LlmScoringRequest request = mapper.apply(submission);

        assertEquals("OldFoo.java", request.getFileChanges().get(0).getPath(),
                "deleted file with /dev/null path must fall back to previousPath");
    }

    @Test
    void emptyPathFallsBackToPreviousPath() {
        AnalysisSubmissionModel submission = baseSubmission();
        FileChangeModel file = submission.getFiles().get(0);
        file.setPath(StringUtils.EMPTY);
        file.setPreviousPath("Renamed.java");

        LlmScoringRequest request = mapper.apply(submission);

        assertEquals("Renamed.java", request.getFileChanges().get(0).getPath());
    }

    @Test
    void trivialCodeUnitIsExcludedFromCodeBlockChanges() {
        AnalysisSubmissionModel submission = baseSubmission();
        submission.getFiles().get(0).getCodeUnits().get(0).setIsTrivial(true);

        LlmScoringRequest request = mapper.apply(submission);

        assertTrue(request.getCodeBlockChanges().isEmpty(),
                "trivial methods are filtered out — LLM shouldn't see getters/setters");
    }

    @Test
    void testFileLinesAreCountedInTestBuckets() {
        AnalysisSubmissionModel submission = baseSubmission();
        submission.getFiles().get(0).setIsTest(true);

        LlmScoringRequest request = mapper.apply(submission);

        assertTrue(request.getChangeSummary().getTestLinesChanged() > 0,
                "a test-flagged file must contribute to testLinesChanged");
        assertEquals(1, request.getChangeSummary().getTestCodeBlocksAdded());
        assertEquals(1, request.getChangeSummary().getTestFilesChanged());
        assertTrue(request.getCodeBlockChanges().get(0).isTest());
    }

    @Test
    void classOperationsAreCountedSeparatelyFromMethods() {
        AnalysisSubmissionModel submission = baseSubmission();
        CodeUnitModel clazz = new CodeUnitModel();
        clazz.setName("Foo");
        clazz.setSignature("com.example.Foo");
        clazz.setKind(SymbolKindModel.propertyClass);
        clazz.setOperation(CodeUnitModel.OperationEnum.NEW);
        clazz.setLocation(location(1, 50));
        submission.getFiles().get(0).getCodeUnits().add(clazz);

        LlmScoringRequest request = mapper.apply(submission);

        assertEquals(1, request.getChangeSummary().getClassesAdded(),
                "SymbolKindModel.propertyClass with operation NEW increments classesAdded");
        assertEquals(1, request.getChangeSummary().getCodeBlocksAdded(),
                "method count must be unaffected by the class operation");
    }

    @Test
    void diffImportsAndCommentsAreExcludedFromEffectiveLineCounts() {
        AnalysisSubmissionModel submission = baseSubmission();

        LlmScoringRequest request = mapper.apply(submission);

        FileChange fileChange = request.getFileChanges().get(0);
        assertEquals(1, fileChange.getLinesAdded(),
                "of 4 added lines (import, comment, code, blank), only 'int realCode = 1;' counts");
        assertEquals(0, fileChange.getLinesDeleted());
    }
    @Test
    void diffStatsFiltersBlanksCommentsImportsFromDeletedLines() {
        AnalysisSubmissionModel submission = baseSubmission();
        submission.getFiles().get(0).setDiff(
                """
                    --- a/Foo.java
                    +++ b/Foo.java
                    @@ -1,6 +1,2 @@
                     package com.example;
                    -import java.util.List;
                    -// removed comment
                    -
                    -int removed = 1;
                     class Foo {}
                    """);

        LlmScoringRequest request = mapper.apply(submission);

        FileChange fileChange = request.getFileChanges().get(0);
        assertEquals(0, fileChange.getLinesAdded());
        assertEquals(1, fileChange.getLinesDeleted(),
                "of 4 deleted lines (import, comment, blank, code), only 'int removed = 1;' counts");
    }

    @Test
    void pomFileIsConfigEligibleWithXmlProfileAndCommentFiltering() {
        AnalysisSubmissionModel submission = baseSubmission();
        FileChangeModel file = submission.getFiles().get(0);
        file.setPath("pom.xml");
        file.setLanguage(null);
        file.setCodeUnits(Lists.newArrayList());
        file.setDiff(
                """
                    --- a/pom.xml
                    +++ b/pom.xml
                    @@ -1,3 +1,5 @@
                     <project>
                    -    <version>1.0.0</version>
                    +    <version>1.1.0</version>
                    +    <!-- bump for security patch -->
                    +    <name>app</name>
                     </project>
                    """);

        FileChange fileChange = mapper.apply(submission).getFileChanges().get(0);

        assertTrue(fileChange.isConfig(), "pom.xml is line-count scored");
        assertTrue(fileChange.isLinesJustificationRequired(), "pom.xml participates in diff classification");
        assertEquals(new IneffectiveLineFilter(CommentSyntax.XML, null), fileChange.getLineFilter());
        assertEquals(2, fileChange.getLinesAdded(), "the <!-- --> comment line is filtered; version + name remain");
        assertEquals(1, fileChange.getLinesDeleted());
    }
    @Test
    void protoFileIsConfigEligibleWithCStyleProfileAndImportFiltering() {
        AnalysisSubmissionModel submission = baseSubmission();
        FileChangeModel file = submission.getFiles().get(0);
        file.setPath("api/v1/user.proto");
        file.setLanguage(null);
        file.setCodeUnits(Lists.newArrayList());
        file.setDiff(
                """
                    --- a/api/v1/user.proto
                    +++ b/api/v1/user.proto
                    @@ -1,2 +1,3 @@
                     message User {
                    -  import "old.proto";
                    +  import "new.proto";
                    +  string name = 2;
                    """);

        FileChange fileChange = mapper.apply(submission).getFileChanges().get(0);

        assertTrue(fileChange.isConfig());
        assertEquals(new IneffectiveLineFilter(CommentSyntax.C_STYLE, IneffectiveLineFilter.IMPORT_PREFIX), fileChange.getLineFilter());
        assertEquals(1, fileChange.getLinesAdded(), "the proto import is filtered like a Java import; the field line remains");
        assertEquals(0, fileChange.getLinesDeleted(), "the deleted import is filtered");
    }
    @Test
    void configOnlyCommitCountsTheConfigFileAsChanged() {
        AnalysisSubmissionModel submission = baseSubmission();
        FileChangeModel file = submission.getFiles().get(0);
        file.setPath("pom.xml");
        file.setLanguage(null);
        file.setCodeUnits(Lists.newArrayList());
        file.setDiff(
                """
                    --- a/pom.xml
                    +++ b/pom.xml
                    @@ -1,3 +1,3 @@
                     <project>
                    -    <version>1.0.0</version>
                    +    <version>1.1.0</version>
                     </project>
                    """);

        LlmScoringRequest request = mapper.apply(submission);

        assertEquals(1, request.getChangeSummary().getTotalFilesChanged(),
                "a pom-only commit is one changed file, not zero");
    }

    @Test
    void driverScalersMappedFromProjectMetrics() {
        AnalysisSubmissionModel submission = baseSubmission();
        ProjectMetricsModel metrics = new ProjectMetricsModel();
        DriverScalersModel scalers = new DriverScalersModel();
        scalers.setMethodScalerProd(driverScaler(10, 5, 50));
        metrics.setDriverScalers(scalers);
        submission.setProjectMetrics(metrics);

        LlmScoringRequest request = mapper.apply(submission);

        assertEquals(10, request.getMethodScalerProd().population(),
                "driverScaler population must be copied from persisted scalers");
        assertEquals(5, request.getMethodScalerProd().lines().min());
        assertEquals(50, request.getMethodScalerProd().lines().max());
    }

    @Test
    void missingDriverScalersYieldEmptyScalers() {
        AnalysisSubmissionModel submission = baseSubmission();
        submission.setProjectMetrics(null);

        LlmScoringRequest request = mapper.apply(submission);

        assertTrue(request.getMethodScalerProd().isEmpty());
        assertTrue(request.getMethodScalerTest().isEmpty());
        assertTrue(request.getConstructorScalerProd().isEmpty());
        assertTrue(request.getConstructorScalerTest().isEmpty());
    }

    @Test
    void zeroPopulationScalerCollapsesToEmpty() {
        AnalysisSubmissionModel submission = baseSubmission();
        ProjectMetricsModel metrics = new ProjectMetricsModel();
        DriverScalersModel scalers = new DriverScalersModel();
        scalers.setMethodScalerProd(driverScaler(0, 0, 0));
        metrics.setDriverScalers(scalers);
        submission.setProjectMetrics(metrics);

        LlmScoringRequest request = mapper.apply(submission);

        assertTrue(request.getMethodScalerProd().isEmpty(),
                "a zero-population scaler record must collapse to DriverScaler.EMPTY");
    }

    @Test
    void changedCoverageSourcedFromProjectQualityBranchFromMethods() {
        AnalysisSubmissionModel submission = baseSubmission();
        CodeUnitModel method = submission.getFiles().get(0).getCodeUnits().get(0);
        CoverageModel coverage = new CoverageModel();
        coverage.setCoveredLines(8);
        coverage.setMissedLines(2);
        coverage.setCoveredBranches(3);
        coverage.setMissedBranches(1);
        coverage.setLinePercent(80.0);
        coverage.setBranchPercent(75.0);
        method.setCoverage(coverage);
        submission.setFullProjectCoverage(projectCoverage(65.0, 55.0));

        ProjectQualityModel projectQuality = new ProjectQualityModel();
        projectQuality.setChangedLineCoverage(72.5);
        projectQuality.setAddedLineCoverage(60.0);
        projectQuality.setModifiedLineCoverage(100.0);
        submission.setProjectQuality(projectQuality);

        LlmScoringRequest request = mapper.apply(submission);

        CoverageInfo info = request.getCoverage();
        assertEquals(72.5, info.getChangedLineCoverage().doubleValue(), 0.001,
                "changedLineCoverage is the deterministic value from projectQuality, not whole-method aggregation");
        assertEquals(60.0, info.getAddedLineCoverage().doubleValue(), 0.001);
        assertEquals(100.0, info.getModifiedLineCoverage().doubleValue(), 0.001);
        assertEquals(75.0, info.getChangedBranchCoverage(), 0.001,
                "changedBranchCoverage still aggregated from touched methods (3 of 4 branches)");
        assertEquals(65.0, info.getProjectLineCoverage());
        assertEquals(55.0, info.getProjectBranchCoverage());
    }

    @Test
    void coverageBelowLowThresholdAddsUncoveredPath() {
        RunArgs args = new RunArgs();
        AnalysisSubmissionModel submission = baseSubmission();
        CodeUnitModel method = submission.getFiles().get(0).getCodeUnits().get(0);
        CoverageModel coverage = new CoverageModel();
        coverage.setCoveredLines(1);
        coverage.setMissedLines(9);
        coverage.setLinePercent(5.0);
        method.setCoverage(coverage);
        submission.setFullProjectCoverage(projectCoverage(0.0, 0.0));

        LlmScoringRequest request = mapper.apply(submission);

        assertEquals(1, request.getCoverage().getUncoveredPaths().size());
        CoverageInfo.UncoveredPath path = request.getCoverage().getUncoveredPaths().get(0);
        assertEquals("Foo.java", path.getFile());
        assertEquals("doWork", path.getMethod());
        assertTrue(5.0 < args.getCoverageLowThreshold(),
                "this test only meaningful while 5% is below the configured low threshold");
    }

    @Test
    void coverageCriticalThresholdYieldsCriticalRiskLevel() {
        AnalysisSubmissionModel submission = baseSubmission();
        CodeUnitModel method = submission.getFiles().get(0).getCodeUnits().get(0);
        CoverageModel coverage = new CoverageModel();
        coverage.setCoveredLines(0);
        coverage.setMissedLines(10);
        coverage.setLinePercent(0.0);
        method.setCoverage(coverage);
        submission.setFullProjectCoverage(projectCoverage(0.0, 0.0));

        LlmScoringRequest request = mapper.apply(submission);

        assertEquals(CoverageInfo.RiskLevel.CRITICAL,
                request.getCoverage().getUncoveredPaths().get(0).getRiskLevel());
    }

    @Test
    void changedLineCoverageCountsOnlyChangedLinesForModify() {
        AnalysisSubmissionModel submission = baseSubmission();
        FileChangeModel file = submission.getFiles().get(0);
        file.setDiff(
                """
                    --- a/Foo.java
                    +++ b/Foo.java
                    @@ -1,3 +1,6 @@
                     package com.example;
                     class Foo {
                    +  int a = compute();
                    +  int b = compute();
                    +  int c = compute();
                     }
                    """);
        CodeUnitModel method = file.getCodeUnits().get(0);
        method.setOperation(CodeUnitModel.OperationEnum.MODIFY);
        method.setLocation(location(2, 6));

        CoverageModel coverage = new CoverageModel();
        coverage.setLines(Lists.newArrayList(List.of(
                lineCoverage(3, LineCoverageModel.StatusEnum.COVERED),
                lineCoverage(4, LineCoverageModel.StatusEnum.MISSED),
                lineCoverage(5, LineCoverageModel.StatusEnum.PARTIAL),
                lineCoverage(99, LineCoverageModel.StatusEnum.COVERED))));
        method.setCoverage(coverage);

        LlmScoringRequest request = mapper.apply(submission);

        var block = request.getCodeBlockChanges().get(0);
        assertEquals(1, block.getChangedLinesCovered());
        assertEquals(1, block.getChangedLinesMissed());
        assertEquals(1, block.getChangedLinesPartiallyCovered());
        assertEquals(Lists.newArrayList(List.of(4)), block.getUncoveredChangedLines(),
                "only the missed changed line is listed; line 99 sits outside the diff and is ignored");
    }

    @Test
    void highComplexityNewMethodIncrementsNewHighComplexityCount() {
        AnalysisSubmissionModel submission = baseSubmission();
        CodeUnitModel method = submission.getFiles().get(0).getCodeUnits().get(0);
        method.setOperation(CodeUnitModel.OperationEnum.NEW);
        method.getMetrics().setCyclomaticComplexity(new RunArgs().getHighComplexityThreshold() + 1);

        LlmScoringRequest request = mapper.apply(submission);

        assertEquals(1, request.getComplexity().getNewHighComplexityMethods());
        assertEquals(0, request.getComplexity().getModifiedHighComplexityMethods());
    }

    @Test
    void duplicationCloneFlagsSelfDuplicationWhenAllLocationsShareSignature() {
        AnalysisSubmissionModel submission = baseSubmission();
        DuplicationReportModel dup = new DuplicationReportModel();
        dup.setDuplicatedPercentage(5.0);
        CloneModel clone = new CloneModel();
        clone.setTokenCount(50);
        clone.setLineCount(10);
        clone.setIsCrossFile(false);
        clone.setLocations(Lists.newArrayList(List.of(
                cloneLocation("Foo.java", 1, 10, "com.example.Foo.doWork()"),
                cloneLocation("Foo.java", 20, 30, "com.example.Foo.doWork()"))));
        dup.setClones(Lists.newArrayList(List.of(clone)));
        submission.setDuplication(dup);

        LlmScoringRequest request = mapper.apply(submission);

        CloneDetail detail = request.getDuplication().getCloneDetails().get(0);
        assertTrue(detail.isSelfDuplication(),
                "two locations with the same method signature mark the clone as self-duplication");
        assertFalse(detail.isCrossFile());
    }

    @Test
    void duplicationCloneAllTestCodeFollowsFileTestFlag() {
        AnalysisSubmissionModel submission = baseSubmission();
        submission.getFiles().get(0).setIsTest(true);

        DuplicationReportModel dup = new DuplicationReportModel();
        CloneModel clone = new CloneModel();
        clone.setLocations(Lists.newArrayList(List.of(
                cloneLocation("Foo.java", 1, 5, "sigA"),
                cloneLocation("Foo.java", 10, 15, "sigB"))));
        dup.setClones(Lists.newArrayList(List.of(clone)));
        submission.setDuplication(dup);

        LlmScoringRequest request = mapper.apply(submission);

        CloneDetail detail = request.getDuplication().getCloneDetails().get(0);
        assertTrue(detail.isAllTestCode(),
                "when every clone location lands in a test file, the clone must be flagged allTestCode");
    }

    @Test
    void languageFallsBackToFileExtensionWhenLanguageEnumIsAbsent() {
        AnalysisSubmissionModel submission = baseSubmission();
        submission.getFiles().get(0).setLanguage(null);

        LlmScoringRequest request = mapper.apply(submission);

        assertEquals("java", request.getFileChanges().get(0).getLanguage(),
                "with no LanguageEnum set, mapper derives language from file extension");
    }
    /**
     * A file with no resolved language carries the wire value of the language its path names, not its extension as
     * written: the scorer compares it with the wire values of the kinds scored by units, and a language whose
     * extension differs from its wire value would leave such files untracked.
     */
    @Test
    void languageFallsBackToTheWireValueOfTheKindThePathNames() {
        AnalysisSubmissionModel submission = baseSubmission();
        submission.getFiles().get(0).setPath("Foo.JAVA");
        submission.getFiles().get(0).setLanguage(null);

        LlmScoringRequest request = mapper.apply(submission);

        assertEquals("java", request.getFileChanges().get(0).getLanguage());
    }
    @Test
    void untrackedResourceFilesAreExcludedFromTheRequest() {
        AnalysisSubmissionModel submission = baseSubmission();

        FileChangeModel sql = new FileChangeModel();
        sql.setPath("app-model/src/main/resources/db/migration/V2.0__initial.sql");
        sql.setChangeType(FileChangeModel.ChangeTypeEnum.MODIFY);
        sql.setLanguage(null);
        sql.setIsTest(false);
        sql.setDiff("+CREATE TABLE foo (id bigint);\n+INSERT INTO foo VALUES (1);\n");
        sql.setCodeUnits(Lists.newArrayList());
        submission.getFiles().add(sql);

        LlmScoringRequest request = mapper.apply(submission);

        assertEquals(1, request.getFileChanges().size(), "untracked .sql file must be excluded from the LLM request");
        assertEquals("Foo.java", request.getFileChanges().iterator().next().getPath(), "the tracked java file must remain");
    }
    /** a script in a repository whose run reads no scripts, whether the commit changed sources, only its build file, or broke its build */
    @Test
    void aFileOfALanguageTheRunDidNotReadIsNotScored() {
        FileChangeModel script = new FileChangeModel().path("src/main/resources/static/app.js").changeType(FileChangeModel.ChangeTypeEnum.ADD).diff("+export const get = () => 1\n");

        AnalysisSubmissionModel withSources = baseSubmission();
        withSources.getFiles().add(script);
        assertEquals(List.of("Foo.java"), scoredPaths(withSources));

        AnalysisSubmissionModel withBuildFile = baseSubmission();
        withBuildFile.setFiles(Lists.newArrayList(new FileChangeModel().path("pom.xml").changeType(FileChangeModel.ChangeTypeEnum.MODIFY).diff("+<a/>\n"), script));
        assertEquals(List.of("pom.xml"), scoredPaths(withBuildFile));

        AnalysisSubmissionModel broken = diffOnlySubmission();
        broken.getFiles().iterator().next().setLanguage(null);
        broken.getFiles().add(script);
        assertEquals(List.of("Foo.java"), scoredPaths(broken));

        AnalysisSubmissionModel frontend = diffOnlySubmission();
        frontend.getFiles().iterator().next().setLanguage(null);
        frontend.getFiles().add(new FileChangeModel().path("src/App.ts").language(FileChangeModel.LanguageEnum.TYPESCRIPT).changeType(FileChangeModel.ChangeTypeEnum.ADD).diff("+export const get = () => 1\n"));
        assertEquals(List.of("src/App.ts"), scoredPaths(frontend));
    }
    /** VolumeScoreCalculator prices such a file by its lines, so it is one of the files the commit had to coordinate */
    @Test
    void aFileChangedOnlyOutsideItsUnitsIsAChangedFile() {
        AnalysisSubmissionModel submission = baseSubmission();
        submission.setFiles(Lists.newArrayList(
                script("limits.ts", "@@ -1 +1 @@\n-export const LIMIT = 3\n+export const LIMIT = 4\n"),
                script("trivial.ts", "@@ -1 +1 @@\n-export const RATE = 1\n+export const RATE = 2\n").codeUnits(List.of(modifyMethod("rate", "rate", 3, 3).isTrivial(true))),
                script("types.ts", "@@ -1 +0,0 @@\n-export type Old = string\n")));

        assertEquals(2, mapper.apply(submission).getChangeSummary().getTotalFilesChanged(), "a file that only lost lines wrote no value");
    }
    @Test
    void aGeneratedFileIsNotScored() {
        AnalysisSubmissionModel submission = baseSubmission();
        submission.getFiles().add(new FileChangeModel().path("api/client.ts").changeType(FileChangeModel.ChangeTypeEnum.ADD).language(FileChangeModel.LanguageEnum.TYPESCRIPT).isGenerated(true).diff("+export const get = () => 1\n"));

        assertEquals(List.of("Foo.java"), scoredPaths(submission));
    }

    @Test
    void enclosingBlockWhoseOnlyChangesBelongToNestedBlockIsDropped() {
        CodeUnitModel outer = modifyMethod("outer", "com.example.Foo.outer()", 33, 53);
        CodeUnitModel inner = modifyMethod("createInstance", "com.example.Foo$1.createInstance()", 38, 43);

        AnalysisSubmissionModel submission = baseSubmission();
        FileChangeModel file = submission.getFiles().get(0);
        file.setDiff(
                """
                    --- a/Foo.java
                    +++ b/Foo.java
                    @@ -38,2 +38,2 @@
                     protected Object createInstance() {
                    -    container.start();
                    +    container.restart();
                    """);
        file.setCodeUnits(Lists.newArrayList(List.of(outer, inner)));

        LlmScoringRequest request = mapper.apply(submission);

        assertEquals(1, request.getCodeBlockChanges().size(),
                "the outer method's only changed line lives in the nested block — outer must not survive as a modified block");
        assertEquals("createInstance", request.getCodeBlockChanges().get(0).getName());
        assertEquals(2, request.getCodeBlockChanges().get(0).getTotalLinesChanged(),
                "inner block owns the added and the deleted line exactly once");
        assertEquals(1, request.getChangeSummary().getCodeBlocksModified(),
                "change summary must agree with the filtered block list");
    }

    /**
     * The calls of a deleted line anchored on a nested unit's annotation line are billed to the nested unit, whose
     * location starts there, and to no unit around it; the block records the anchors it was billed by its location, so
     * the nested unit, whose body starts a line later, records anchor 40 and the outer unit, whose body holds it, does
     * not.
     */
    @Test
    void aBlockRecordsTheDeletionAnchorsItWasBilledByItsLocation() {
        CodeUnitModel outer = modifyMethod("outer", "com.example.Foo.outer()", 30, 60);
        outer.getLocation().setBodyStartLine(31);
        outer.getLocation().setBodyEndLine(60);
        CodeUnitModel nested = modifyMethod("run", "com.example.Foo$1.run()", 40, 50);
        nested.getLocation().setBodyStartLine(41);
        nested.getLocation().setBodyEndLine(50);
        nested.setEffectiveInvocationsChanged(1);

        AnalysisSubmissionModel submission = baseSubmission();
        FileChangeModel file = submission.getFiles().get(0);
        file.setDiff(
                """
                    --- a/Foo.java
                    +++ b/Foo.java
                    @@ -35,1 +35,1 @@
                    -        first();
                    +        second();
                    @@ -40,2 +40,1 @@
                    -        moved();
                             @Override
                    """);
        file.setCodeUnits(Lists.newArrayList(List.of(outer, nested)));

        LlmScoringRequest request = mapper.apply(submission);

        LlmScoringRequest.CodeBlockChange outerBlock = request.getCodeBlockChanges().stream().filter(block -> "outer".equals(block.getName())).findFirst().orElseThrow();
        LlmScoringRequest.CodeBlockChange nestedBlock = request.getCodeBlockChanges().stream().filter(block -> "run".equals(block.getName())).findFirst().orElseThrow();
        assertEquals(Set.of(35), outerBlock.getDeletedCallAnchors(), "the nested unit covers anchor 40, so outer is not billed it");
        assertEquals(Set.of(40), nestedBlock.getDeletedCallAnchors(), "anchor 40 is the nested unit's annotation line, inside its location");
        assertArrayEquals(new int[] { 40, 50 }, outerBlock.getNestedRanges().iterator().next(), "outer's line counts leave out the nested unit, its annotation line included");
        assertTrue(nestedBlock.getNestedRanges().isEmpty());
    }
    @Test
    void twoAdjacentBlocksBothRecordTheAnchorBetweenThem() {
        CodeUnitModel first = modifyMethod("first", "com.example.Foo.first()", 30, 39);
        CodeUnitModel second = modifyMethod("second", "com.example.Foo.second()", 40, 50);

        AnalysisSubmissionModel submission = baseSubmission();
        FileChangeModel file = submission.getFiles().get(0);
        file.setDiff(
                """
                    --- a/Foo.java
                    +++ b/Foo.java
                    @@ -35,1 +35,1 @@
                    -        a();
                    +        b();
                    @@ -40,2 +40,1 @@
                    -        moved();
                             void second() {
                    @@ -45,1 +44,1 @@
                    -        c();
                    +        d();
                    """);
        file.setCodeUnits(Lists.newArrayList(List.of(first, second)));

        LlmScoringRequest request = mapper.apply(submission);

        for (LlmScoringRequest.CodeBlockChange block : request.getCodeBlockChanges()) {
            assertTrue(block.getDeletedCallAnchors().contains(40), block.getName() + " is billed the line between the two, as the client bills it to both");
        }
        assertEquals(2, request.getCodeBlockChanges().size());
    }
    /** EffectiveChangePopulator counts a deleted line's calls with no call shape on a file whose language is unresolved. */
    @Test
    void aBlockOfAFileWhoseLanguageIsUnresolvedRecordsNoDeletionAnchor() {
        AnalysisSubmissionModel submission = baseSubmission();
        FileChangeModel file = submission.getFiles().get(0);
        file.setLanguage(null);
        file.setDiff(
                """
                    --- a/Foo.java
                    +++ b/Foo.java
                    @@ -35,2 +35,1 @@
                    -        moved();
                    -        first();
                    +        second();
                    """);
        file.setCodeUnits(Lists.newArrayList(List.of(modifyMethod("outer", "com.example.Foo.outer()", 30, 60))));

        LlmScoringRequest request = mapper.apply(submission);

        assertEquals(1, request.getCodeBlockChanges().size());
        assertEquals(Set.of(), request.getCodeBlockChanges().iterator().next().getDeletedCallAnchors());
    }
    @Test
    void filesWithOnlyImportAndBlankAdditionsProduceNoCodeBlockChanges() {
        AnalysisSubmissionModel submission = baseSubmission();
        submission.getFiles().get(0).setDiff(
                """
                    --- a/Foo.java
                    +++ b/Foo.java
                    @@ -1,1 +1,3 @@
                     package com.example;
                    +import java.util.List;
                    +
                    """);

        LlmScoringRequest request = mapper.apply(submission);

        assertTrue(request.getCodeBlockChanges().isEmpty(),
                "a diff with only imports and blank lines must be filtered by effectiveChanges()");
    }

    @Test
    void diffOnlyDegradedSubmissionMapsWithoutStaticSections() {
        AnalysisSubmissionModel submission = diffOnlySubmission();

        LlmScoringRequest request = mapper.apply(submission);

        assertNull(request.getDuplication(), "no duplication section in the submission — request field must stay null");
        assertNull(request.getCoverage(), "no coverage source in the submission — request field must stay null, not zeros");
        assertNull(request.getBuildFailure());
        assertTrue(request.getCodeBlockChanges().isEmpty(), "no code units — no code block changes");
        assertEquals(1, request.getFileChanges().size());
    }
    @Test
    void buildFailureMapsReasonCategoryAndAbbreviatedDetail() {
        AnalysisSubmissionModel submission = diffOnlySubmission();
        AnalysisBuildFailureModel buildFailure = new AnalysisBuildFailureModel();
        buildFailure.setReason("[ERROR] COMPILATION ERROR");
        buildFailure.setCategory(AnalysisExcludeCategory.BUILD_FAILURE);
        buildFailure.setDetail(StringUtils.repeat('x', 10_000));
        submission.setBuildFailure(buildFailure);

        LlmScoringRequest request = mapper.apply(submission);

        assertEquals("[ERROR] COMPILATION ERROR", request.getBuildFailure().getReason());
        assertEquals("BUILD_FAILURE", request.getBuildFailure().getCategory());
        assertEquals(4096, request.getBuildFailure().getDetail().length(),
                "build-failure detail must be abbreviated to the prompt excerpt limit");
    }

    // metrics, coverage and a nested range the plugin never sends: each pass that read DELETE units would move
    @Test
    void deleteCodeUnitIsKeptOutOfScoring() {
        LlmScoringRequest without = mapper.apply(modifiedMethodSubmission());

        AnalysisSubmissionModel submission = modifiedMethodSubmission();
        submission.getFiles().get(0).getCodeUnits().add(removedUnit(2, 4));

        LlmScoringRequest with = mapper.apply(submission);

        assertEquals(without.getCodeBlockChanges(), with.getCodeBlockChanges(), "a removed method must neither be scored nor nest inside a kept one");
        assertEquals(without.getCoverage(), with.getCoverage());
        assertEquals(without.getComplexity(), with.getComplexity());
    }
    @Test
    void aFileWhoseOnlyUnitIsRemovedCountsLikeAFileWithoutUnits() {
        AnalysisSubmissionModel unitless = baseSubmission();
        unitless.getFiles().get(0).setCodeUnits(Lists.newArrayList());
        LlmScoringRequest without = mapper.apply(unitless);

        AnalysisSubmissionModel submission = baseSubmission();
        submission.getFiles().get(0).setCodeUnits(Lists.newArrayList(List.of(removedUnit(40, 60))));

        assertEquals(without.getChangeSummary(), mapper.apply(submission).getChangeSummary());
    }
    private List<String> scoredPaths(AnalysisSubmissionModel submission) {
        return mapper.apply(submission).getFileChanges().stream().map(LlmScoringRequest.FileChange::getPath).toList();
    }
    private static AnalysisSubmissionModel modifiedMethodSubmission() {
        AnalysisSubmissionModel toReturn = baseSubmission();
        toReturn.getFiles().get(0).setCodeUnits(Lists.newArrayList(List.of(modifyMethod("doWork", "com.example.Foo.doWork()", 1, 6))));
        return toReturn;
    }
    private static CodeUnitModel removedUnit(int startLine, int endLine) {
        MetricsModel metrics = baseMetrics();
        metrics.setCyclomaticComplexity(20);

        CoverageModel coverage = new CoverageModel();
        coverage.setCoveredLines(3);
        coverage.setMissedLines(1);
        coverage.setLinePercent(75.0);

        CodeUnitModel toReturn = new CodeUnitModel();
        toReturn.setName("retired()");
        toReturn.setSignature("com.example.Foo.retired()");
        toReturn.setKind(SymbolKindModel.METHOD);
        toReturn.setOperation(CodeUnitModel.OperationEnum.DELETE);
        toReturn.setLocation(location(startLine, endLine));
        toReturn.setIsTrivial(false);
        toReturn.setMetrics(metrics);
        toReturn.setCoverage(coverage);
        return toReturn;
    }

    private static AnalysisSubmissionModel diffOnlySubmission() {
        AnalysisSubmissionModel toReturn = baseSubmission();
        toReturn.setDuplication(null);
        toReturn.setFullProjectCoverage(null);
        toReturn.getFiles().get(0).setCodeUnits(null);
        return toReturn;
    }
    private static AnalysisSubmissionModel baseSubmission() {
        CodeUnitModel method = new CodeUnitModel();
        method.setName("doWork");
        method.setSignature("com.example.Foo.doWork()");
        method.setKind(SymbolKindModel.METHOD);
        method.setOperation(CodeUnitModel.OperationEnum.NEW);
        method.setLocation(location(1, 10));
        method.setMetrics(baseMetrics());
        method.setCallers(Lists.newArrayList());
        method.setDiagnostics(Lists.newArrayList());
        JavaInfoModel java = new JavaInfoModel();
        java.setPackageName("com.example");
        java.setClassName("Foo");
        method.setJavaInfo(java);

        FileChangeModel file = new FileChangeModel();
        file.setPath("Foo.java");
        file.setChangeType(FileChangeModel.ChangeTypeEnum.MODIFY);
        file.setLanguage(FileChangeModel.LanguageEnum.JAVA);
        file.setIsTest(false);
        file.setDiff(METHOD_DIFF);
        file.setCodeUnits(Lists.newArrayList(List.of(method)));

        CommitModel commit = new CommitModel();
        commit.setSha("abc123");
        commit.setMessage("test commit");
        commit.setAuthor("Jane");
        commit.setTimestamp(OffsetDateTime.parse("2026-01-01T00:00:00Z"));
        commit.setBranches(Lists.newArrayList(List.of("main")));

        ProjectModel project = new ProjectModel();
        project.setCode("proj-1");

        AnalysisSubmissionModel submission = new AnalysisSubmissionModel();
        submission.setProject(project);
        submission.setCommit(commit);
        submission.setFiles(Lists.newArrayList(List.of(file)));
        submission.setFullProjectCoverage(projectCoverage(0.0, 0.0));
        submission.setDuplication(new DuplicationReportModel());
        return submission;
    }

    private static FileChangeModel script(String path, String hunk) {
        return new FileChangeModel().path(path).changeType(FileChangeModel.ChangeTypeEnum.MODIFY).language(FileChangeModel.LanguageEnum.TYPESCRIPT)
                .diff("--- a/" + path + "\n+++ b/" + path + "\n" + hunk);
    }
    private static CodeUnitModel modifyMethod(String name, String signature, int startLine, int endLine) {
        CodeUnitModel toReturn = new CodeUnitModel();
        toReturn.setName(name);
        toReturn.setSignature(signature);
        toReturn.setKind(SymbolKindModel.METHOD);
        toReturn.setOperation(CodeUnitModel.OperationEnum.MODIFY);
        toReturn.setLocation(location(startLine, endLine));
        toReturn.setMetrics(baseMetrics());
        toReturn.setCallers(Lists.newArrayList());
        toReturn.setDiagnostics(Lists.newArrayList());
        return toReturn;
    }

    private static MetricsModel baseMetrics() {
        MetricsModel metrics = new MetricsModel();
        metrics.setCyclomaticComplexity(3);
        metrics.setCognitiveComplexity(2);
        metrics.setCodeLines(5);
        metrics.setNonCommentCodeLines(5);
        metrics.setNonCommentCodeStatements(4);
        metrics.setDirectInvocationCount(1);
        metrics.setParameterCount(0);
        metrics.setFanOut(0);
        metrics.setNpath(1L);
        metrics.setCommentLines(0);
        return metrics;
    }

    private static LocationModel location(int startLine, int endLine) {
        LocationModel loc = new LocationModel();
        loc.setStartLine(startLine);
        loc.setEndLine(endLine);
        return loc;
    }

    private static LineCoverageModel lineCoverage(int line, LineCoverageModel.StatusEnum status) {
        LineCoverageModel toReturn = new LineCoverageModel();
        toReturn.setLine(line);
        toReturn.setStatus(status);
        return toReturn;
    }

    private static DriverScalerModel driverScaler(int population, int min, int max) {
        DriverScalerModel model = new DriverScalerModel();
        model.setPopulation(population);
        model.setLines(dimStats(min, max));
        model.setNcss(dimStats(min, max));
        model.setInvocations(dimStats(min, max));
        return model;
    }

    private static DimensionStatsModel dimStats(int min, int max) {
        DimensionStatsModel stats = new DimensionStatsModel();
        stats.setMin(min);
        stats.setP50((min + max) / 2.0);
        stats.setP75((min + max) * 3.0 / 4);
        stats.setP90((min + max) * 9.0 / 10);
        stats.setP95((min + max) * new RunArgs().getStatsQuantile());
        stats.setMax(max);
        return stats;
    }

    private static FullProjectCoverageModel projectCoverage(double linePct, double branchPct) {
        FullProjectCoverageModel coverage = new FullProjectCoverageModel();
        coverage.setLinePercentage(linePct);
        coverage.setBranchPercentage(branchPct);
        return coverage;
    }

    private static CloneLocationModel cloneLocation(String path, int startLine, int endLine, String signature) {
        CloneLocationModel loc = new CloneLocationModel();
        loc.setPath(path);
        loc.setLocation(location(startLine, endLine));
        loc.setCodeUnitSignature(signature);
        return loc;
    }
}
