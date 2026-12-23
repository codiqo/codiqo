package io.codiqo.llm;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.EnumSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.experimental.Accessors;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.io.FilenameUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.mutable.MutableInt;
import org.apache.commons.math3.stat.descriptive.rank.Percentile;
import org.eclipse.jgit.patch.FormatError;
import org.eclipse.jgit.patch.Patch;

import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.Sets;

import io.codiqo.api.RunArgs;
import io.codiqo.api.SourceLanguage;
import io.codiqo.api.diff.EffectiveLineParser.LineKind;
import io.codiqo.api.diff.EffectiveLineParser;
import io.codiqo.api.diff.IneffectiveLineFilter;
import io.codiqo.api.diff.NestedBlockRanges;
import io.codiqo.api.metrics.DriverScaler;
import io.codiqo.client.model.AnalysisBuildFailureModel;
import io.codiqo.client.model.AnalysisSubmissionModel;
import io.codiqo.client.model.CallerModel;
import io.codiqo.client.model.CloneLocationModel;
import io.codiqo.client.model.CloneModel;
import io.codiqo.client.model.CodeUnitModel.OperationEnum;
import io.codiqo.client.model.CodeUnitModel;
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
import io.codiqo.client.model.ProjectQualityModel;
import io.codiqo.client.model.SymbolKindModel;
import io.codiqo.lang.config.FileKind;
import io.codiqo.lang.config.FileKinds;
import io.codiqo.llm.lang.LanguageCapabilities;
import io.codiqo.llm.schema.LlmScoringRequest.CallerInfo;
import io.codiqo.llm.schema.LlmScoringRequest.ChangeSummary;
import io.codiqo.llm.schema.LlmScoringRequest.CodeBlockChange;
import io.codiqo.llm.schema.LlmScoringRequest.ComplexityMetrics;
import io.codiqo.llm.schema.LlmScoringRequest.CoverageInfo;
import io.codiqo.llm.schema.LlmScoringRequest.DiagnosticInfo;
import io.codiqo.llm.schema.LlmScoringRequest.FileChange;
import io.codiqo.llm.schema.LlmScoringRequest;

@RequiredArgsConstructor
public class SubmissionToRequestMapper implements Function<AnalysisSubmissionModel, LlmScoringRequest> {
    private static final String DEV_NULL = "/dev/null";
    private static final EnumSet<SymbolKindModel> METHOD_OR_CONSTRUCTOR = EnumSet.of(SymbolKindModel.METHOD, SymbolKindModel.CONSTRUCTOR);
    private static final int MAX_UNCOVERED_CHANGED_LINES = 20;

    /**
     * the message is rendered into the scoring prompt, so an unbounded one both bloats the prompt and makes
     * the fence-stripping fixpoint quadratic in an input the author controls; a squash-merge changelog runs
     * to hundreds of KB and carries no scoring signal past its first screenful
     */
    private static final int MAX_COMMIT_MESSAGE_CHARS = 16 * 1024;
    private static final int BUILD_FAILURE_DETAIL_LIMIT = 4096;
    private static final EnumSet<LineCoverageModel.StatusEnum> COVERED_LINE_STATUSES =
            EnumSet.of(LineCoverageModel.StatusEnum.COVERED, LineCoverageModel.StatusEnum.FULLY_COVERED);
    private static final EnumSet<LineCoverageModel.StatusEnum> PARTIAL_LINE_STATUSES =
            EnumSet.of(LineCoverageModel.StatusEnum.PARTIAL, LineCoverageModel.StatusEnum.PARTIALLY_COVERED);
    private static final EnumSet<LineCoverageModel.StatusEnum> MISSED_LINE_STATUSES =
            EnumSet.of(LineCoverageModel.StatusEnum.MISSED, LineCoverageModel.StatusEnum.NOT_COVERED);

    private final RunArgs args;

    @Override
    public LlmScoringRequest apply(AnalysisSubmissionModel submission) {
        List<FileChangeModel> files = trackedFiles(submission.getFiles());
        FileContext fileContext = buildFileContext(files);
        DriverScalers scalers = extractScalers(submission);
        ProjectMetricsModel projectMetrics = Optional.ofNullable(submission.getProjectMetrics()).orElseGet(ProjectMetricsModel::new);
        List<String> branches = submission.getCommit().getBranches();
        List<CodeBlockChange> codeBlockChanges = mapCodeBlockChanges(files, fileContext);

        /**
         * a diff-only degraded submission (build failure) carries no coverage or duplication sections —
         * leave those request fields null so the prompt renders its "n/a" fallbacks instead of misleading zeros
         */
        boolean hasCoverageSource = BooleanUtils.or(new boolean[] {
                Objects.nonNull(submission.getFullProjectCoverage()),
                Objects.nonNull(submission.getProjectQuality()) });

        return LlmScoringRequest.builder()
                .commitHash(submission.getCommit().getSha())
                /**
                 * the scoring user message renders this verbatim, above the PROJECT CONVENTIONS fence — a
                 * message carrying the opening marker opens a region the system prompt grants standing for
                 * static-analysis re-review and finding triage, so the author would be writing conventions
                 * for their own commit. Fencing the classifier alone left this, the larger surface, open
                 */
                .commitMessage(PromptFences.stripBounded(submission.getCommit().getMessage(), MAX_COMMIT_MESSAGE_CHARS))
                .author(submission.getCommit().getAuthor())
                .timestamp(submission.getCommit().getTimestamp().toString())
                .branch(CollectionUtils.isNotEmpty(branches) ? branches.iterator().next() : null)
                .revertCommit(Boolean.TRUE.equals(submission.getCommit().getIsRevert()))
                .revertedCommitId(submission.getCommit().getRevertedCommitId())
                .repository(submission.getProject().getCode())
                .changeSummary(mapChangeSummary(files, codeBlockChanges, fileContext))
                .fileChanges(mapFileChanges(files, fileContext))
                .codeBlockChanges(codeBlockChanges)
                .coverage(hasCoverageSource ? mapCoverage(submission, files) : null)
                .complexity(mapComplexityMetrics(files))
                .duplication(Objects.nonNull(submission.getDuplication()) ? mapDuplication(submission.getDuplication(), fileContext) : null)
                .buildFailure(Objects.nonNull(submission.getBuildFailure()) ? mapBuildFailure(submission.getBuildFailure()) : null)
                .methodScalerProd(scalers.methodProd())
                .methodScalerTest(scalers.methodTest())
                .constructorScalerProd(scalers.ctorProd())
                .constructorScalerTest(scalers.ctorTest())
                .projectTotalStatements(Optional.ofNullable(projectMetrics.getTotalStatements()).orElse(0))
                .projectTotalMethods(Optional.ofNullable(projectMetrics.getTotalMethods()).orElse(0))
                .methodCapQuantileProd(Optional.ofNullable(projectMetrics.getMethodCapQuantileProd()).orElse(0))
                .methodCapQuantileTest(Optional.ofNullable(projectMetrics.getMethodCapQuantileTest()).orElse(0))
                .constructorCapQuantileProd(Optional.ofNullable(projectMetrics.getConstructorCapQuantileProd()).orElse(0))
                .constructorCapQuantileTest(Optional.ofNullable(projectMetrics.getConstructorCapQuantileTest()).orElse(0))
                .build();
    }
    /**
     * The method and constructor changes a submission is scored on, derived exactly as {@link #apply} derives the
     * request's {@code codeBlockChanges}: tracked files only, trivial blocks and modify blocks without an effective
     * change of their own left out, and a MODIFY block's {@code totalLinesChanged} counted from the diff's effective
     * added and deleted lines. The build's calibration summary prints its driver scores from these blocks, so its
     * rows agree with the score the server stores only as long as both read this one derivation: a summary that reads
     * the code units itself sees the signature-inclusive line count and a MODIFY block's added lines alone.
     */
    public static List<CodeBlockChange> codeBlockChanges(List<FileChangeModel> files) {
        List<FileChangeModel> tracked = trackedFiles(files);
        return mapCodeBlockChanges(tracked, buildFileContext(tracked));
    }
    private static DriverScalers extractScalers(AnalysisSubmissionModel submission) {
        DriverScalers toReturn = new DriverScalers();
        if (Objects.isNull(submission.getProjectMetrics())) {
            return toReturn;
        }
        DriverScalersModel model = submission.getProjectMetrics().getDriverScalers();
        if (Objects.isNull(model)) {
            return toReturn;
        }
        toReturn.methodProd = toScaler(model.getMethodScalerProd());
        toReturn.methodTest = toScaler(model.getMethodScalerTest());
        toReturn.ctorProd = toScaler(model.getConstructorScalerProd());
        toReturn.ctorTest = toScaler(model.getConstructorScalerTest());
        return toReturn;
    }
    private static DriverScaler toScaler(DriverScalerModel model) {
        if (Objects.isNull(model) || Objects.isNull(model.getPopulation()) || model.getPopulation() == 0) {
            return DriverScaler.EMPTY;
        }
        return DriverScaler.fromPersisted(
                model.getPopulation(),
                statsOf(model.getLines()),
                statsOf(model.getNcss()),
                statsOf(model.getInvocations()));
    }
    private static DriverScaler.DimensionStats statsOf(DimensionStatsModel model) {
        if (Objects.isNull(model)) {
            return DriverScaler.DimensionStats.ZERO;
        }
        return DriverScaler.DimensionStats.builder()
                .min(Optional.ofNullable(model.getMin()).orElse(0))
                .p50(Optional.ofNullable(model.getP50()).orElse(0.0))
                .p75(Optional.ofNullable(model.getP75()).orElse(0.0))
                .p90(Optional.ofNullable(model.getP90()).orElse(0.0))
                .p95(Optional.ofNullable(model.getP95()).orElse(0.0))
                .max(Optional.ofNullable(model.getMax()).orElse(0))
                .build();
    }

    @lombok.Getter
    @Accessors(fluent = true)
    private static final class DriverScalers {
        private DriverScaler methodProd = DriverScaler.EMPTY;
        private DriverScaler methodTest = DriverScaler.EMPTY;
        private DriverScaler ctorProd = DriverScaler.EMPTY;
        private DriverScaler ctorTest = DriverScaler.EMPTY;
    }

    private static LlmScoringRequest.BuildFailureInfo mapBuildFailure(AnalysisBuildFailureModel buildFailure) {
        return LlmScoringRequest.BuildFailureInfo.builder()
                .reason(buildFailure.getReason())
                .category(buildFailure.getCategory().getValue())
                .detail(StringUtils.abbreviate(buildFailure.getDetail(), BUILD_FAILURE_DETAIL_LIMIT))
                .build();
    }
    private LlmScoringRequest.DuplicationInfo mapDuplication(DuplicationReportModel duplication, FileContext fileContext) {
        LlmScoringRequest.DuplicationInfo.DuplicationInfoBuilder builder = LlmScoringRequest.DuplicationInfo.builder()
                .duplicatedPercentage(Optional.ofNullable(duplication.getDuplicatedPercentage()).orElse(0.0))
                .totalDuplicatedLines(Optional.ofNullable(duplication.getTotalDuplicatedLines()).orElse(0))
                .totalDuplicatedTokens(Optional.ofNullable(duplication.getTotalDuplicatedTokens()).orElse(0))
                .minimumTokens(Optional.ofNullable(duplication.getMinimumTokens()).orElse(0))
                .changedLineCpdPercent(duplication.getChangedLineCpdPercent())
                .addedLineCpdPercent(duplication.getAddedLineCpdPercent())
                .modifiedLineCpdPercent(duplication.getModifiedLineCpdPercent());
        if (CollectionUtils.isNotEmpty(duplication.getClones())) {
            builder.cloneDetails(duplication.getClones().stream()
                    .map(clone -> mapCloneDetail(clone, fileContext))
                    .collect(Collectors.toList()));
        }
        if (CollectionUtils.isNotEmpty(duplication.getClonesFromExisting())) {
            builder.clonesFromExisting(duplication.getClonesFromExisting().stream()
                    .map(clone -> LlmScoringRequest.DuplicationInfo.CloneFromExisting.builder()
                            .affectedSignature(clone.getAffectedSignature())
                            .sourceSignatures(Optional.ofNullable(clone.getSourceSignatures()).orElse(Lists.newArrayList()))
                            .build())
                    .collect(Collectors.toList()));
        }
        if (CollectionUtils.isNotEmpty(duplication.getNewClones())) {
            builder.newClones(duplication.getNewClones().stream()
                    .map(clone -> LlmScoringRequest.DuplicationInfo.NewCloneGroup.builder()
                            .memberSignatures(Optional.ofNullable(clone.getMemberSignatures()).orElse(Lists.newArrayList()))
                            .build())
                    .collect(Collectors.toList()));
        }
        return builder.build();
    }
    private LlmScoringRequest.DuplicationInfo.CloneDetail mapCloneDetail(CloneModel clone, FileContext fileContext) {
        List<CloneLocationModel> locations = clone.getLocations();
        boolean selfDuplication = false;
        if (CollectionUtils.isNotEmpty(locations) && locations.size() >= 2) {
            Set<String> uniqueSignatures = locations.stream()
                    .map(CloneLocationModel::getCodeUnitSignature)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toSet());
            selfDuplication = uniqueSignatures.size() == 1;
        }

        List<LlmScoringRequest.DuplicationInfo.CloneLocation> mappedLocations = Lists.newArrayList();
        if (CollectionUtils.isNotEmpty(locations)) {
            mappedLocations = locations.stream().map(loc -> mapCloneLocation(loc, fileContext)).collect(Collectors.toList());
        }

        boolean allTestCode = CollectionUtils.isNotEmpty(mappedLocations)
                && mappedLocations.stream().allMatch(LlmScoringRequest.DuplicationInfo.CloneLocation::isTestCode);
        boolean introducedInCommit = mappedLocations.stream().anyMatch(LlmScoringRequest.DuplicationInfo.CloneLocation::isIntroducedInCommit);

        return LlmScoringRequest.DuplicationInfo.CloneDetail.builder()
                .tokenCount(Optional.ofNullable(clone.getTokenCount()).orElse(0))
                .lineCount(Optional.ofNullable(clone.getLineCount()).orElse(0))
                .crossFile(Boolean.TRUE.equals(clone.getIsCrossFile()))
                .selfDuplication(selfDuplication)
                .allTestCode(allTestCode)
                .introducedInCommit(introducedInCommit)
                .locations(mappedLocations)
                .build();
    }
    private LlmScoringRequest.DuplicationInfo.CloneLocation mapCloneLocation(CloneLocationModel loc, FileContext fileContext) {
        int startLine = 0;
        int endLine = 0;
        if (Objects.nonNull(loc.getLocation())) {
            startLine = Optional.ofNullable(loc.getLocation().getStartLine()).orElse(0);
            endLine = Optional.ofNullable(loc.getLocation().getEndLine()).orElse(0);
        }
        String filePath = loc.getPath();
        boolean isTestCode = fileContext.testFiles().contains(filePath);
        int linesOverlapping = 0;
        int totalCloneLines = Math.max(1, endLine - startLine + 1);
        Set<Integer> addedLines = fileContext.addedLinesByFile().get(filePath);
        if (Objects.nonNull(addedLines) && startLine > 0 && endLine >= startLine) {
            for (int line = startLine; line <= endLine; line++) {
                if (addedLines.contains(line)) {
                    linesOverlapping++;
                }
            }
        }
        double overlapRatio = (double) linesOverlapping / totalCloneLines;
        boolean introducedInCommit = overlapRatio > args.getCpdIntroducedThreshold();
        return LlmScoringRequest.DuplicationInfo.CloneLocation.builder()
                .file(filePath)
                .startLine(startLine)
                .endLine(endLine)
                .methodSignature(loc.getCodeUnitSignature())
                .sourceSlice(loc.getSourceSlice())
                .testCode(isTestCode)
                .introducedInCommit(introducedInCommit)
                .linesOverlappingDiff(linesOverlapping)
                .build();
    }
    private CoverageInfo mapCoverage(AnalysisSubmissionModel submission, List<FileChangeModel> files) {
        CoverageInfo.CoverageInfoBuilder builder = CoverageInfo.builder();
        if (Objects.nonNull(submission.getFullProjectCoverage())) {
            mapProjectCoverage(submission.getFullProjectCoverage(), builder);
        }
        if (Objects.nonNull(submission.getProjectQuality())) {
            mapChangedCoverage(submission.getProjectQuality(), builder);
        }
        mapFileCoverage(files, builder);
        return builder.build();
    }
    private static void mapChangedCoverage(ProjectQualityModel projectQuality, CoverageInfo.CoverageInfoBuilder builder) {
        builder.changedLineCoverage(projectQuality.getChangedLineCoverage())
                .addedLineCoverage(projectQuality.getAddedLineCoverage())
                .modifiedLineCoverage(projectQuality.getModifiedLineCoverage());
    }
    private void mapFileCoverage(List<FileChangeModel> files, CoverageInfo.CoverageInfoBuilder builder) {
        int totalCoveredBranches = 0;
        int totalBranches = 0;
        Map<String, CoverageInfo.MethodCoverage> methodCoverages = Maps.newHashMap();
        List<CoverageInfo.UncoveredPath> uncoveredPaths = Lists.newArrayList();
        for (FileChangeModel file : files) {
            if (CollectionUtils.isEmpty(scoredCodeUnits(file))) {
                continue;
            }
            for (CodeUnitModel codeUnit : scoredCodeUnits(file)) {
                CoverageModel coverage = codeUnit.getCoverage();
                if (Objects.isNull(coverage)) {
                    continue;
                }
                int coveredLines = Optional.ofNullable(coverage.getCoveredLines()).orElse(BigDecimal.ZERO.intValue());
                int missedLines = Optional.ofNullable(coverage.getMissedLines()).orElse(BigDecimal.ZERO.intValue());
                int coveredBranches = Optional.ofNullable(coverage.getCoveredBranches()).orElse(BigDecimal.ZERO.intValue());
                int missedBranches = Optional.ofNullable(coverage.getMissedBranches()).orElse(BigDecimal.ZERO.intValue());
                totalCoveredBranches += coveredBranches;
                totalBranches += coveredBranches + missedBranches;
                double linePercent = Optional.ofNullable(coverage.getLinePercent()).orElse(BigDecimal.ZERO.doubleValue());
                double branchPercent = Optional.ofNullable(coverage.getBranchPercent()).orElse(BigDecimal.ZERO.doubleValue());
                methodCoverages.put(codeUnit.getName(), CoverageInfo.MethodCoverage.builder()
                        .methodName(codeUnit.getName())
                        .lineCoverage(linePercent)
                        .branchCoverage(branchPercent)
                        .coveredLines(coveredLines)
                        .missedLines(missedLines)
                        .coveredBranches(coveredBranches)
                        .missedBranches(missedBranches)
                        .build());
                if (linePercent < args.getCoverageLowThreshold()) {
                    uncoveredPaths.add(buildUncoveredPath(file, codeUnit, linePercent));
                }
            }
        }
        double changedBranchCoverage = totalBranches > 0 ? totalCoveredBranches * 100.0 / totalBranches : BigDecimal.ZERO.doubleValue();
        builder.changedBranchCoverage(changedBranchCoverage)
                .methodCoverages(methodCoverages)
                .uncoveredPaths(uncoveredPaths);
    }
    private CoverageInfo.UncoveredPath buildUncoveredPath(FileChangeModel file, CodeUnitModel codeUnit, double linePercent) {
        return CoverageInfo.UncoveredPath.builder()
                .file(file.getPath())
                .method(codeUnit.getName())
                .startLine(codeUnit.getLocation().getStartLine())
                .endLine(codeUnit.getLocation().getEndLine())
                .riskLevel(classifyRiskLevel(linePercent))
                .build();
    }
    private LlmScoringRequest.CoverageInfo.RiskLevel classifyRiskLevel(double linePercent) {
        if (linePercent < args.getCoverageCriticalThreshold()) {
            return LlmScoringRequest.CoverageInfo.RiskLevel.CRITICAL;
        }
        if (linePercent < args.getCoverageHighThreshold()) {
            return LlmScoringRequest.CoverageInfo.RiskLevel.HIGH;
        }
        return LlmScoringRequest.CoverageInfo.RiskLevel.MEDIUM;
    }
    private ComplexityMetrics mapComplexityMetrics(List<FileChangeModel> files) {
        int totalCyclomatic = 0;
        int totalCognitive = 0;
        int maxComplexity = 0;
        int newHighComplexity = 0;
        int modifiedHighComplexity = 0;
        List<Integer> perMethodCyclomatic = Lists.newArrayList();

        for (FileChangeModel file : files) {
            if (CollectionUtils.isEmpty(scoredCodeUnits(file))) {
                continue;
            }
            for (CodeUnitModel codeUnit : scoredCodeUnits(file)) {
                if (isMethodOrConstructor(codeUnit.getKind())) {
                    MetricsModel metrics = codeUnit.getMetrics();
                    if (Objects.isNull(metrics)) {
                        continue;
                    }
                    int cyclomatic = Optional.ofNullable(metrics.getCyclomaticComplexity()).orElse(BigDecimal.ZERO.intValue());
                    int cognitive = Optional.ofNullable(metrics.getCognitiveComplexity()).orElse(BigDecimal.ZERO.intValue());
                    totalCyclomatic += cyclomatic;
                    totalCognitive += cognitive;
                    maxComplexity = Math.max(maxComplexity, cyclomatic);
                    perMethodCyclomatic.add(cyclomatic);
                    if (cyclomatic > args.getHighComplexityThreshold()) {
                        OperationEnum operation = codeUnit.getOperation();
                        if (operation == OperationEnum.NEW) {
                            newHighComplexity++;
                        } else if (operation == OperationEnum.MODIFY) {
                            modifiedHighComplexity++;
                        }
                    }
                }
            }
        }

        double quantileLevel = args.getStatsQuantile() * 100.0;
        double complexityQuantile = 0;
        if (CollectionUtils.isNotEmpty(perMethodCyclomatic)) {
            double[] values = perMethodCyclomatic.stream().mapToDouble(Integer::doubleValue).toArray();
            complexityQuantile = new Percentile().evaluate(values, quantileLevel);
        }

        return ComplexityMetrics.builder()
                .totalCyclomaticComplexity(totalCyclomatic)
                .totalCognitiveComplexity(totalCognitive)
                .maxMethodComplexity(maxComplexity)
                .methodComplexityQuantile(complexityQuantile)
                .newHighComplexityMethods(newHighComplexity)
                .modifiedHighComplexityMethods(modifiedHighComplexity)
                .complexityThreshold(args.getHighComplexityThreshold())
                .build();
    }
    private static List<FileChange> mapFileChanges(List<FileChangeModel> files, FileContext fileContext) {
        return files.stream().map(file -> mapFileChange(file, fileContext)).collect(Collectors.toList());
    }
    private static FileChange mapFileChange(FileChangeModel file, FileContext fileContext) {
        IneffectiveLineFilter filter = LanguageCapabilities.filterFor(file);
        DiffStats stats = fileContext.diffStatsFor(file);
        return FileChange.builder()
                .path(resolveEffectivePath(file))
                .changeType(mapFileChangeType(file.getChangeType()))
                .diff(file.getDiff())
                .isTest(Boolean.TRUE.equals(file.getIsTest()))
                .isConfig(LanguageCapabilities.isLineCountScored(file))
                .language(mapLanguage(file))
                .linesAdded(stats.effectiveAdded())
                .linesDeleted(stats.effectiveDeleted())
                .lineFilter(filter)
                .linesJustificationRequired(LanguageCapabilities.requiresDiffClassification(file))
                .build();
    }
    private static List<CodeBlockChange> mapCodeBlockChanges(List<FileChangeModel> files, FileContext fileContext) {
        List<CodeBlockChange> toReturn = Lists.newArrayList();
        for (FileChangeModel file : files) {
            if (CollectionUtils.isEmpty(scoredCodeUnits(file))) {
                continue;
            }
            DiffStats stats = fileContext.diffStatsFor(file);
            if (BooleanUtils.negate(stats.effectiveChanges())) {
                continue;
            }
            for (CodeUnitModel codeUnit : scoredCodeUnits(file)) {
                if (isMethodOrConstructor(codeUnit.getKind())) {
                    if (Boolean.TRUE.equals(codeUnit.getIsTrivial())) {
                        continue;
                    }
                    CodeBlockChange block = mapCodeBlockChange(file, codeUnit, fileContext);
                    // a modify block whose only changed lines belong to nested blocks carries no effective change of its own
                    if (BooleanUtils.and(new boolean[] { block.isModify(), block.getTotalLinesChanged() == 0, block.getEffectiveInvocationsChanged() == 0 })) {
                        continue;
                    }
                    toReturn.add(block);
                }
            }
        }
        return toReturn;
    }
    private static CodeBlockChange mapCodeBlockChange(FileChangeModel file, CodeUnitModel codeUnit, FileContext fileContext) {
        int startLine = codeUnit.getLocation().getStartLine();
        int endLine = codeUnit.getLocation().getEndLine();
        int bodyStartLine = Optional.ofNullable(codeUnit.getLocation().getBodyStartLine()).orElse(0);
        int bodyEndLine = Optional.ofNullable(codeUnit.getLocation().getBodyEndLine()).orElse(0);
        String filePath = file.getPath();

        CodeBlockChange.CodeBlockChangeBuilder builder = CodeBlockChange.builder()
                .name(codeUnit.getName())
                .signature(codeUnit.getSignature())
                .file(resolveEffectivePath(file))
                .operation(mapOperation(codeUnit.getOperation()))
                .isConstructor(codeUnit.getKind() == SymbolKindModel.CONSTRUCTOR)
                .isTest(Boolean.TRUE.equals(file.getIsTest()))
                .startLine(startLine)
                .endLine(endLine)
                .bodyStartLine(bodyStartLine)
                .bodyEndLine(bodyEndLine);

        extractClassName(codeUnit).ifPresent(builder::className);

        mapMetrics(codeUnit.getMetrics(), builder);
        mapCallers(codeUnit.getCallers(), builder);
        mapDiagnostics(codeUnit.getDiagnostics(), filePath, fileContext, builder);
        mapChangeMetrics(codeUnit, file, bodyStartLine, bodyEndLine, startLine, endLine, fileContext, builder);

        return builder.build();
    }
    private static void mapChangeMetrics(CodeUnitModel codeUnit, FileChangeModel file, int bodyStartLine, int bodyEndLine,
            int startLine, int endLine, FileContext fileContext, CodeBlockChange.CodeBlockChangeBuilder builder) {
        String filePath = file.getPath();
        MetricsModel metrics = codeUnit.getMetrics();

        int nonCommentCodeLines = Optional.ofNullable(metrics.getNonCommentCodeLines())
                .orElse(Optional.ofNullable(metrics.getCodeLines()).orElse(0));
        builder.nonCommentCodeLines(nonCommentCodeLines);
        builder.commentLines(Optional.ofNullable(metrics.getCommentLines()).orElse(0));
        builder.declarationCodeLines(Optional.ofNullable(metrics.getDeclarationCodeLines()).orElse(0));
        builder.bodyCodeLines(Optional.ofNullable(metrics.getBodyCodeLines()).orElse(nonCommentCodeLines));

        if (codeUnit.getOperation() != OperationEnum.MODIFY) {
            return;
        }

        int rangeStart = bodyStartLine > 0 ? bodyStartLine : startLine;
        int rangeEnd = bodyEndLine >= bodyStartLine && bodyEndLine > 0 ? bodyEndLine : endLine;
        List<int[]> nestedRanges = NestedBlockRanges.nestedWithin(rangeStart, rangeEnd,
                fileContext.blockRangesByFile().getOrDefault(filePath, Collections.emptyList()));

        int effectiveLinesChanged = Optional.ofNullable(codeUnit.getEffectiveLinesChanged()).orElse(0);
        if (effectiveLinesChanged <= 0) {
            Set<Integer> effectiveAdded = fileContext.effectiveAddedLinesByFile().get(filePath);
            if (Objects.nonNull(effectiveAdded) && rangeStart > 0 && rangeEnd >= rangeStart) {
                effectiveLinesChanged = countEffectiveAddedInRange(effectiveAdded, rangeStart, rangeEnd, nestedRanges);
            }
        }

        int effectiveLinesDeleted = 0;
        Map<Integer, Integer> deletionAnchors = fileContext.effectiveDeletionAnchorsByFile().get(filePath);
        if (Objects.nonNull(deletionAnchors) && rangeStart > 0 && rangeEnd >= rangeStart) {
            effectiveLinesDeleted = countEffectiveDeletionsInRange(deletionAnchors, rangeStart, rangeEnd, nestedRanges);
        }

        /**
         * The anchors of the deleted lines whose calls this unit was billed. EffectiveChangePopulator bills them only on
         * a file whose language is scored by units (any other file's call shape is none) and whose line filter is not
         * NONE (it tracks no deleted line under one), over the unit's whole location
         * (annotations and Javadoc included), with the units nested in that location left out; they are recorded under
         * the same condition, over the same range, by the same rule, not over the body the line counts above use. The
         * scorer takes a moved-out line's calls back from the blocks that recorded its anchor: recorded over the body, a
         * line anchored on a nested unit's annotation was taken back from the unit around it, which was never billed it.
         */
        if (BooleanUtils.and(new boolean[] { Objects.nonNull(deletionAnchors), LanguageCapabilities.kindScoredByUnits(file).isPresent(),
                BooleanUtils.negate(LanguageCapabilities.filterFor(file).isNone()), startLine > 0, endLine >= startLine })) {
            List<int[]> nestedInLocation = NestedBlockRanges.nestedWithin(startLine, endLine, fileContext.blockRangesByFile().getOrDefault(filePath, Collections.emptyList()));
            builder.deletedCallAnchors(deletionAnchors.keySet().stream()
                    .filter(anchor -> NestedBlockRanges.billsDeletion(startLine, endLine, nestedInLocation, anchor))
                    .collect(Collectors.toSet()));
        }

        builder.linesAdded(effectiveLinesChanged);
        builder.totalLinesChanged(effectiveLinesChanged + effectiveLinesDeleted);
        builder.effectiveInvocationsChanged(Optional.ofNullable(codeUnit.getEffectiveInvocationsChanged()).orElse(0));

        mapChangedLineCoverage(codeUnit, filePath, fileContext, builder);
    }
    private static void mapChangedLineCoverage(CodeUnitModel codeUnit, String filePath,
            FileContext fileContext, CodeBlockChange.CodeBlockChangeBuilder builder) {
        CoverageModel coverage = codeUnit.getCoverage();
        Set<Integer> changedLines = fileContext.addedLinesByFile().get(filePath);
        boolean hasCoverageLines = Objects.nonNull(coverage) && CollectionUtils.isNotEmpty(coverage.getLines());
        if (BooleanUtils.and(new boolean[] { hasCoverageLines, CollectionUtils.isNotEmpty(changedLines) })) {
            int covered = 0;
            int missed = 0;
            int partial = 0;
            List<Integer> uncoveredChangedLines = Lists.newArrayList();
            for (LineCoverageModel line : coverage.getLines()) {
                if (changedLines.contains(line.getLine())) {
                    LineCoverageModel.StatusEnum status = line.getStatus();
                    if (COVERED_LINE_STATUSES.contains(status)) {
                        covered++;
                    } else if (PARTIAL_LINE_STATUSES.contains(status)) {
                        partial++;
                    } else if (MISSED_LINE_STATUSES.contains(status)) {
                        missed++;
                        if (uncoveredChangedLines.size() < MAX_UNCOVERED_CHANGED_LINES) {
                            uncoveredChangedLines.add(line.getLine());
                        }
                    }
                }
            }

            builder.changedLinesCovered(covered);
            builder.changedLinesMissed(missed);
            builder.changedLinesPartiallyCovered(partial);
            builder.uncoveredChangedLines(uncoveredChangedLines);
        }
    }
    private static void mapCallers(List<CallerModel> callers, CodeBlockChange.CodeBlockChangeBuilder builder) {
        builder.callers(callers.stream().map(SubmissionToRequestMapper::mapCaller).collect(Collectors.toList()));
    }
    private static CallerInfo mapCaller(CallerModel caller) {
        return CallerInfo.builder()
                .callerMethod(caller.getName())
                .file(caller.getPath())
                .line(caller.getLocation().getStartLine())
                .isTestCaller(Boolean.TRUE.equals(caller.getIsTest()))
                .kind(Objects.nonNull(caller.getKind()) ? caller.getKind().getValue() : null)
                .symbol(caller.getSymbol())
                .isDeprecated(Boolean.TRUE.equals(caller.getIsDeprecated()))
                .callSiteCount(CollectionUtils.size(caller.getCallSites()))
                .build();
    }
    private static ChangeSummary mapChangeSummary(List<FileChangeModel> files, List<CodeBlockChange> codeBlocks, FileContext fileContext) {
        int linesAdded = 0;
        int linesDeleted = 0;
        int testLinesAdded = 0;
        int testLinesDeleted = 0;
        int codeBlocksAdded = 0;
        int codeBlocksModified = 0;
        int codeBlocksDeleted = 0;
        int testCodeBlocksAdded = 0;
        int testCodeBlocksModified = 0;
        int classesAdded = 0;
        int classesModified = 0;
        int testClassesAdded = 0;
        int testClassesModified = 0;
        int filesWithChanges = 0;
        int testFilesWithChanges = 0;
        Set<String> packagesAffected = Sets.newHashSet();
        for (FileChangeModel file : files) {
            boolean isTest = Boolean.TRUE.equals(file.getIsTest());
            DiffStats stats = fileContext.diffStatsFor(file);
            if (BooleanUtils.negate(stats.effectiveChanges())) {
                continue;
            }

            // files without code units (config, resources) always count their lines
            if (CollectionUtils.isEmpty(scoredCodeUnits(file))) {
                linesAdded += stats.effectiveAdded();
                linesDeleted += stats.effectiveDeleted();

                // line-count-scored files (pom.xml, proto) contribute scored effort, so they count as changed files
                boolean lineCountScored = LanguageCapabilities.isLineCountScored(file);
                if (lineCountScored) {
                    filesWithChanges++;
                }
                if (isTest) {
                    testLinesAdded += stats.effectiveAdded();
                    testLinesDeleted += stats.effectiveDeleted();
                    if (lineCountScored) {
                        testFilesWithChanges++;
                    }
                }
                continue;
            }

            boolean fileHasCodeBlockChange = false;
            boolean fileHasClassChange = false;
            for (CodeUnitModel codeUnit : scoredCodeUnits(file)) {
                SymbolKindModel kind = codeUnit.getKind();
                OperationEnum operation = codeUnit.getOperation();
                if (isMethodOrConstructor(kind)) {
                    if (Boolean.TRUE.equals(codeUnit.getIsTrivial())) {
                        continue;
                    }
                    fileHasCodeBlockChange = true;
                } else if (kind == SymbolKindModel.propertyClass) {
                    if (operation == OperationEnum.NEW) {
                        fileHasClassChange = true;
                        classesAdded++;
                        if (isTest) {
                            testClassesAdded++;
                        }
                    } else if (operation == OperationEnum.MODIFY) {
                        fileHasClassChange = true;
                        classesModified++;
                        if (isTest) {
                            testClassesModified++;
                        }
                    }
                }
                extractPackageName(codeUnit).ifPresent(packagesAffected::add);
            }

            if (BooleanUtils.or(new boolean[] { fileHasCodeBlockChange, fileHasClassChange })) {
                linesAdded += stats.effectiveAdded();
                linesDeleted += stats.effectiveDeleted();
                filesWithChanges++;
                if (isTest) {
                    testLinesAdded += stats.effectiveAdded();
                    testLinesDeleted += stats.effectiveDeleted();
                    testFilesWithChanges++;
                }
            }
        }

        for (CodeBlockChange block : codeBlocks) {
            if (block.isNew()) {
                codeBlocksAdded++;
                if (block.isTest()) {
                    testCodeBlocksAdded++;
                }
            } else if (block.isModify()) {
                codeBlocksModified++;
                if (block.isTest()) {
                    testCodeBlocksModified++;
                }
            } else if (block.isDelete()) {
                codeBlocksDeleted++;
            }
        }

        return ChangeSummary.builder()
                .totalFilesChanged(filesWithChanges)
                .totalLinesChanged(linesAdded + linesDeleted)
                .linesAdded(linesAdded)
                .linesDeleted(linesDeleted)
                .codeBlocksAdded(codeBlocksAdded)
                .codeBlocksModified(codeBlocksModified)
                .codeBlocksDeleted(codeBlocksDeleted)
                .classesAdded(classesAdded)
                .classesModified(classesModified)
                .testLinesChanged(testLinesAdded + testLinesDeleted)
                .testCodeBlocksAdded(testCodeBlocksAdded)
                .testCodeBlocksModified(testCodeBlocksModified)
                .testClassesAdded(testClassesAdded)
                .testClassesModified(testClassesModified)
                .testFilesChanged(testFilesWithChanges)
                .packagesAffected(Lists.newArrayList(packagesAffected))
                .build();
    }
    private static FileContext buildFileContext(List<FileChangeModel> files) {
        Set<String> testFiles = Sets.newHashSet();
        Map<FileChangeModel, DiffStats> diffStatsByFile = new IdentityHashMap<>();
        Map<String, Set<Integer>> addedByFile = Maps.newHashMap();
        Map<String, Set<Integer>> effectiveAddedByFile = Maps.newHashMap();
        Map<String, Map<Integer, Integer>> effectiveDeletionAnchorsByFile = Maps.newHashMap();
        Map<String, List<int[]>> blockRangesByFile = Maps.newHashMap();
        for (FileChangeModel file : files) {
            String path = file.getPath();
            if (Boolean.TRUE.equals(file.getIsTest())) {
                testFiles.add(path);
            }

            List<int[]> blockRanges = collectBlockRanges(scoredCodeUnits(file));
            if (CollectionUtils.isNotEmpty(blockRanges)) {
                blockRangesByFile.put(path, blockRanges);
            }

            IneffectiveLineFilter filter = LanguageCapabilities.filterFor(file);
            // computed outside the diff guard: a file with no diff has to throw rather than read as a clean zero-line change
            diffStatsByFile.put(file, DiffStats.fromPatch(file.getDiff(), filter));

            if (Objects.nonNull(file.getDiff())) {
                Predicate<String> addedIneffective = filter.commentFilter();
                Predicate<String> deletedIneffective = filter.commentOrImportFilter();

                Set<Integer> addedLines = EffectiveLineParser.parseAddedLines(file.getDiff());
                if (CollectionUtils.isNotEmpty(addedLines)) {
                    addedByFile.put(path, addedLines);
                }

                Set<Integer> effectiveAdded = EffectiveLineParser.parseEffectiveAddedLines(file.getDiff(), addedIneffective);
                if (CollectionUtils.isNotEmpty(effectiveAdded)) {
                    effectiveAddedByFile.put(path, effectiveAdded);
                }

                Map<Integer, Integer> deletionAnchors = EffectiveLineParser.parseEffectiveDeletionAnchors(file.getDiff(), deletedIneffective);
                if (MapUtils.isNotEmpty(deletionAnchors)) {
                    effectiveDeletionAnchorsByFile.put(path, deletionAnchors);
                }
            }
        }
        return new FileContext(testFiles, diffStatsByFile, addedByFile, effectiveAddedByFile, effectiveDeletionAnchorsByFile, blockRangesByFile);
    }
    /**
     * DELETE units are located in the previous content and carry no metrics, so scoring skips them: a method removed
     * beside other edits in the same file earns no deletion effort
     */
    private static List<CodeUnitModel> scoredCodeUnits(FileChangeModel file) {
        return CollectionUtils.emptyIfNull(file.getCodeUnits()).stream()
                .filter(codeUnit -> codeUnit.getOperation() != OperationEnum.DELETE)
                .toList();
    }
    private static List<int[]> collectBlockRanges(List<CodeUnitModel> codeUnits) {
        List<int[]> toReturn = Lists.newArrayList();
        for (CodeUnitModel codeUnit : CollectionUtils.emptyIfNull(codeUnits)) {
            if (Boolean.TRUE.equals(codeUnit.getIsTrivial())) {
                continue;
            }
            if (isMethodOrConstructor(codeUnit.getKind())) {
                LocationModel location = codeUnit.getLocation();
                if (Objects.nonNull(location) && Objects.nonNull(location.getStartLine()) && Objects.nonNull(location.getEndLine())) {
                    toReturn.add(new int[] { location.getStartLine(), location.getEndLine() });
                }
            }
        }
        return toReturn;
    }
    private static int countEffectiveAddedInRange(Set<Integer> effectiveAdded, int startLine, int endLine, List<int[]> nestedRanges) {
        int count = 0;
        for (int line = startLine; line <= endLine; line++) {
            if (effectiveAdded.contains(line) && BooleanUtils.negate(NestedBlockRanges.coversLine(nestedRanges, line))) {
                count++;
            }
        }
        return count;
    }
    private static int countEffectiveDeletionsInRange(Map<Integer, Integer> anchors, int startLine, int endLine, List<int[]> nestedRanges) {
        int count = 0;
        for (Map.Entry<Integer, Integer> entry : anchors.entrySet()) {
            if (NestedBlockRanges.billsDeletion(startLine, endLine, nestedRanges, entry.getKey())) {
                count += entry.getValue();
            }
        }
        return count;
    }
    private static void mapDiagnostics(List<DiagnosticModel> diagnostics, String filePath, FileContext fileContext,
            CodeBlockChange.CodeBlockChangeBuilder builder) {
        Set<Integer> addedLines = fileContext.addedLinesByFile().get(filePath);
        builder.diagnostics(diagnostics.stream()
                .map(diag -> mapDiagnostic(diag, addedLines))
                .collect(Collectors.toList()));
    }
    private static DiagnosticInfo mapDiagnostic(DiagnosticModel diag, Set<Integer> addedLines) {
        int startLine = 0;
        int endLine = 0;
        if (Objects.nonNull(diag.getLocation())) {
            startLine = diag.getLocation().getStartLine();
            endLine = diag.getLocation().getEndLine();
        }
        boolean introducedInCommit = false;
        if (Objects.nonNull(addedLines) && startLine > 0) {
            for (int line = startLine; line <= Math.max(startLine, endLine); line++) {
                if (addedLines.contains(line)) {
                    introducedInCommit = true;
                    break;
                }
            }
        }
        DiagnosticInfo.DiagnosticInfoBuilder toReturn = DiagnosticInfo.builder()
                .tool(Objects.nonNull(diag.getTool()) ? diag.getTool().getValue() : null)
                .ruleId(diag.getRuleId())
                .message(diag.getMessage())
                .category(diag.getCategory())
                .startLine(startLine)
                .endLine(endLine)
                .introducedInCommit(introducedInCommit);

        Optional.ofNullable(diag.getSeverity()).map(SubmissionToRequestMapper::mapDiagnosticSeverity).ifPresent(toReturn::severity);
        return toReturn.build();
    }
    private static LlmScoringRequest.DiagnosticSeverity mapDiagnosticSeverity(DiagnosticModel.SeverityEnum severity) {
        return switch (severity) {
            case ERROR -> LlmScoringRequest.DiagnosticSeverity.ERROR;
            case WARNING -> LlmScoringRequest.DiagnosticSeverity.WARNING;
            case INFO -> LlmScoringRequest.DiagnosticSeverity.INFO;
            case NOTE -> LlmScoringRequest.DiagnosticSeverity.NOTE;
            case NONE -> LlmScoringRequest.DiagnosticSeverity.NONE;
            default -> throw new IllegalArgumentException("Unknown diagnostic severity: " + severity);
        };
    }
    private static void mapMetrics(MetricsModel metrics, CodeBlockChange.CodeBlockChangeBuilder builder) {
        builder.nonCommentCodeStatements(Optional.ofNullable(metrics.getNonCommentCodeStatements())
                .orElse(Optional.ofNullable(metrics.getCodeLines()).orElse(0)));
        builder.directInvocationCount(Optional.ofNullable(metrics.getDirectInvocationCount()).orElse(0));
        builder.cyclomaticComplexity(Optional.ofNullable(metrics.getCyclomaticComplexity()).orElse(BigDecimal.ZERO.intValue()));
        builder.cognitiveComplexity(Optional.ofNullable(metrics.getCognitiveComplexity()).orElse(BigDecimal.ZERO.intValue()));
        builder.parameterCount(Optional.ofNullable(metrics.getParameterCount()).orElse(BigDecimal.ZERO.intValue()));
        builder.fanOut(Optional.ofNullable(metrics.getFanOut()).orElse(BigDecimal.ZERO.intValue()));
        builder.npath(Optional.ofNullable(metrics.getNpath()).orElse(BigDecimal.ZERO.longValue()));
    }
    private static void mapProjectCoverage(FullProjectCoverageModel projectCoverage, CoverageInfo.CoverageInfoBuilder builder) {
        builder.projectLineCoverage(Optional.ofNullable(projectCoverage.getLinePercentage()).orElse(BigDecimal.ZERO.doubleValue()));
        builder.projectBranchCoverage(Optional.ofNullable(projectCoverage.getBranchPercentage()).orElse(BigDecimal.ZERO.doubleValue()));
    }
    private static String resolveEffectivePath(FileChangeModel file) {
        String path = file.getPath();
        if (BooleanUtils.or(new boolean[] { DEV_NULL.equals(path), StringUtils.isEmpty(path) })) {
            String previousPath = file.getPreviousPath();
            if (StringUtils.isNotEmpty(previousPath)) {
                return previousPath;
            }
        }
        return path;
    }
    private static boolean isMethodOrConstructor(SymbolKindModel kind) {
        return METHOD_OR_CONSTRUCTOR.contains(kind);
    }
    private static Optional<String> extractPackageName(CodeUnitModel codeUnit) {
        return Optional.ofNullable(codeUnit.getJavaInfo()).map(JavaInfoModel::getPackageName);
    }
    private static Optional<String> extractClassName(CodeUnitModel codeUnit) {
        JavaInfoModel java = codeUnit.getJavaInfo();
        if (Objects.nonNull(java) && Objects.nonNull(java.getClassName())) {
            return Optional.of(java.getClassName());
        }
        return extractClassNameFromSignature(codeUnit.getSignature());
    }
    private static Optional<String> extractClassNameFromSignature(String signature) {
        int lastDot = signature.lastIndexOf('.');
        if (lastDot <= 0) {
            return Optional.empty();
        }
        String beforeMethod = signature.substring(0, lastDot);
        int classNameStart = Math.max(beforeMethod.lastIndexOf('/'), beforeMethod.lastIndexOf('.'));
        return Optional.of(classNameStart >= 0 ? beforeMethod.substring(classNameStart + 1) : beforeMethod);
    }
    /**
     * The language a file is scored in: the one the analysis resolved, else the wire value of the language its path
     * names, else its extension. Whether a file is tracked, and the degraded scorer, compare this value with the wire
     * values of the kinds scored by units, and a diff-only submission resolves no language: a language whose
     * extension differs from its wire value ({@code ts} and {@code typescript}) would otherwise leave such a file
     * untracked once it is scored by units.
     */
    private static String mapLanguage(FileChangeModel file) {
        if (Objects.nonNull(file.getLanguage())) {
            return file.getLanguage().getValue();
        }
        Optional<String> named = FileKinds.of(file.getPath()).flatMap(FileKind::getLanguage).map(SourceLanguage::getWireId);
        if (named.isPresent()) {
            return named.get();
        }
        String extension = FilenameUtils.getExtension(file.getPath());
        return StringUtils.isNotEmpty(extension) ? extension : null;
    }
    /**
     * Only files of a line-filtering language or a line-count-scored config file are scored: an untracked file (.sql,
     * a model .xml, an arbitrary resource) has no ineffective-line filter and no scoring rule, so it is kept out of
     * the request altogether; let in, its raw lines would enter the request's change totals unfiltered.
     */
    private static List<FileChangeModel> trackedFiles(List<FileChangeModel> files) {
        return files.stream()
                .filter(SubmissionToRequestMapper::isTracked)
                .collect(Collectors.toList());
    }
    private static boolean isTracked(FileChangeModel file) {
        return LanguageCapabilities.isLineCountScored(file) || LanguageCapabilities.isLineFilteringLanguage(mapLanguage(file));
    }
    private static LlmScoringRequest.FileChangeType mapFileChangeType(FileChangeModel.ChangeTypeEnum changeType) {
        return switch (changeType) {
            case ADD, COPY -> LlmScoringRequest.FileChangeType.ADDED;
            case MODIFY -> LlmScoringRequest.FileChangeType.MODIFIED;
            case DELETE -> LlmScoringRequest.FileChangeType.DELETED;
            case RENAME -> LlmScoringRequest.FileChangeType.RENAMED;
        };
    }
    private static LlmScoringRequest.Operation mapOperation(OperationEnum operation) {
        return switch (operation) {
            case NEW -> LlmScoringRequest.Operation.NEW;
            case MODIFY -> LlmScoringRequest.Operation.MODIFY;
            case DELETE -> LlmScoringRequest.Operation.DELETE;
            default -> throw new IllegalArgumentException("Unknown operation: " + operation);
        };
    }

    @Getter
    @Accessors(fluent = true)
    @RequiredArgsConstructor(access = AccessLevel.PRIVATE)
    private static final class DiffStats {
        private final int effectiveAdded;
        private final int effectiveDeleted;

        private boolean effectiveChanges() {
            return BooleanUtils.or(new boolean[] { effectiveAdded > 0, effectiveDeleted > 0 });
        }
        private static DiffStats fromPatch(String diff, IneffectiveLineFilter filter) {
            Patch patch = EffectiveLineParser.parsePatch(diff);
            List<FormatError> errors = patch.getErrors().stream()
                    .filter(err -> err.getSeverity() == FormatError.Severity.ERROR)
                    .collect(Collectors.toList());
            if (CollectionUtils.isNotEmpty(errors)) {
                throw new IllegalArgumentException("failed to parse diff: " + errors);
            }

            Predicate<String> ineffective = filter.commentOrImportFilter();
            MutableInt effectiveAdded = new MutableInt();
            MutableInt effectiveDeleted = new MutableInt();

            EffectiveLineParser.walk(patch, (kind, _, content) -> {
                String trimmed = content.trim();
                if (BooleanUtils.or(new boolean[] { trimmed.isEmpty(), ineffective.test(trimmed) })) {
                    return;
                }
                if (kind == LineKind.ADDED) {
                    effectiveAdded.increment();
                } else if (kind == LineKind.DELETED) {
                    effectiveDeleted.increment();
                }
            });

            return new DiffStats(effectiveAdded.intValue(), effectiveDeleted.intValue());
        }
    }

    @Getter
    @Accessors(fluent = true)
    @RequiredArgsConstructor(access = AccessLevel.PRIVATE)
    private static final class FileContext {
        private final Set<String> testFiles;
        /**
         * keyed on the model instance, not on its path: a deleted file's path is "/dev/null", so two deletions in
         * one commit would share a key and each would read the other's line counts
         */
        private final Map<FileChangeModel, DiffStats> diffStatsByFile;
        private final Map<String, Set<Integer>> addedLinesByFile;
        private final Map<String, Set<Integer>> effectiveAddedLinesByFile;
        private final Map<String, Map<Integer, Integer>> effectiveDeletionAnchorsByFile;
        private final Map<String, List<int[]>> blockRangesByFile;

        private DiffStats diffStatsFor(FileChangeModel file) {
            return diffStatsByFile.get(file);
        }
    }
}
