package io.codiqo.llm;

import static java.util.function.Predicate.not;

import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.ToDoubleFunction;
import java.util.stream.Collectors;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.tuple.ImmutableTriple;
import org.apache.commons.lang3.tuple.Pair;
import org.apache.commons.math3.util.Precision;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.Lists;
import com.google.common.collect.Sets;

import io.codiqo.api.RunArgs;
import io.codiqo.api.metrics.DriverScaler;
import io.codiqo.api.metrics.DriverScore;
import io.codiqo.lang.config.FileKind;
import io.codiqo.lang.config.FileKinds;
import io.codiqo.llm.lang.LanguageCapabilities;
import io.codiqo.llm.schema.LlmScoringRequest;
import io.codiqo.llm.schema.LlmScoringRequest.ChangeSummary;
import io.codiqo.llm.schema.LlmScoringRequest.CodeBlockChange;
import io.codiqo.llm.schema.LlmScoringRequest.DiagnosticInfo;
import io.codiqo.llm.schema.LlmScoringRequest.DuplicationInfo;
import io.codiqo.llm.schema.LlmScoringRequest.DuplicationInfo.CloneDetail;
import io.codiqo.llm.schema.LlmScoringRequest.FileChange;
import lombok.Builder;
import lombok.RequiredArgsConstructor;
import lombok.Value;

@RequiredArgsConstructor
public class VolumeScoreCalculator {
    private static final int CPD_ROUNDING_PRECISION = 1;

    private final RunArgs args;

    public PreComputedScores calculate(LlmScoringRequest request) {
        ChangeSummary changeSummary = request.getChangeSummary();
        double testMult = args.getTestCodeScoreMultiplier();
        double sizeFactor = Math.cbrt(request.getProjectTotalStatements()) / args.getSizeFactorDivisor();
        /**
         * saturating base+scale form: bases are the asymptotes and may sit below 1.0, so either
         * operation can be discounted rather than only premium-priced. modify grows with project
         * size (s/(1+s) saturates at 1, cap kept as a safety clamp); add decays toward its base —
         * new code in a large codebase is priced below modifying entangled existing code
         */
        double modifyMult = args.getModifyMultiplierBase() + Math.min(args.getModifyMultiplierScale() * sizeFactor / (1.0 + sizeFactor), args.getModifyMultiplierCap());
        double addMult = args.getAddMultiplierBase() + args.getAddMultiplierScale() / (1.0 + sizeFactor);

        boolean degraded = Objects.nonNull(request.getBuildFailure());
        double maxDeviation = args.getDriverFactorMaxDeviation();
        List<CodeBlockEffort> initialEfforts = calculateCodeBlockEfforts(
                request.getCodeBlockChanges(),
                request.getMethodScalerProd(),
                request.getMethodScalerTest(),
                request.getConstructorScalerProd(),
                request.getConstructorScalerTest(),
                request.getMethodCapQuantileProd(),
                request.getMethodCapQuantileTest(),
                request.getConstructorCapQuantileProd(),
                request.getConstructorCapQuantileTest(),
                addMult,
                modifyMult,
                testMult,
                maxDeviation,
                degraded);
        Set<String> scoredCodeFiles = initialEfforts.stream().map(CodeBlockEffort::getFile).collect(Collectors.toSet());
        initialEfforts.addAll(calculateConfigFileEfforts(request.getFileChanges(), modifyMult, args.getConfigFileScoreMultiplier()));
        /** a degraded submission prices every file without a unit by its lines already */
        if (BooleanUtils.negate(degraded)) {
            initialEfforts.addAll(calculateOutsideUnitsEfforts(request.getFileChanges(), scoredCodeFiles, modifyMult, testMult));
            initialEfforts.addAll(calculateRemovalsOutsideUnits(request, scoredCodeFiles, modifyMult, testMult));
        }
        /**
         * a degraded (build-failure) submission scores diff-only for every file the source index failed to
         * parse into a code block; price those structured source files by line count so they earn volume
         * instead of collapsing to zero. scoredCodeFiles excludes files that already produced a block, so a
         * fully-parsed degraded commit — and every normal commit — is untouched
         */
        if (degraded) {
            initialEfforts.addAll(calculateDegradedSourceFileEfforts(request.getFileChanges(), scoredCodeFiles, addMult, modifyMult, testMult));
        }
        initialEfforts.addAll(calculateDeletionOnlyFileEfforts(request.getFileChanges(), scoredCodeFiles,
                request.getMethodScalerProd(), request.getMethodScalerTest(), modifyMult, testMult, args.getDeleteRewardWeight(), degraded,
                request.getMethodCapQuantileProd(), request.getMethodCapQuantileTest(), args.getDeleteRewardMaxQuantileUnits()));

        double totalEffortRaw = initialEfforts.stream().mapToDouble(CodeBlockEffort::getEffort).sum();
        double totalBaseline = initialEfforts.stream().mapToDouble(CodeBlockEffort::getBucketBaseline).sum();
        double globalCap = totalBaseline * args.getDriverScoreCapMultiplier();
        boolean globalCapApplied = BooleanUtils.and(new boolean[] { totalBaseline > 0, totalEffortRaw > globalCap });
        boolean capDryRun = args.isDriverScoreCapDryRun();
        double blockEffortSum = BooleanUtils.and(new boolean[] { globalCapApplied, BooleanUtils.negate(capDryRun) }) ? globalCap : totalEffortRaw;
        double volumeScore = Math.pow(blockEffortSum, args.getVolumeExponent());

        List<CodeBlockEffort> codeBlockEfforts = applyAbuseSignals(initialEfforts, totalEffortRaw, globalCapApplied, maxDeviation);
        List<FileEffort> fileEfforts = groupByFile(codeBlockEfforts);

        int filesChanged = changeSummary.getTotalFilesChanged();
        double filesScopeMultiplier = 1.0;
        if (filesChanged > 1) {
            double logBonus = Math.log(filesChanged) / Math.log(2) * args.getFilesScopeLogCoefficient();
            filesScopeMultiplier = 1.0 + Math.min(logBonus, args.getFilesScopeMaxBonus());
        }

        double totalVolumeScore = volumeScore * filesScopeMultiplier;
        double baseEffort = totalVolumeScore;

        int totalEffectiveStatements = (int) Math.round(codeBlockEfforts.stream()
                .filter(not(CodeBlockEffort::isConfig))
                .filter(cbe -> cbe.getOperation() != LlmScoringRequest.Operation.DELETE)
                .mapToDouble(CodeBlockEffort::getDriverScore).sum());
        int linesNew = sumScaledLines(codeBlockEfforts, LlmScoringRequest.Operation.NEW);
        int linesModified = sumScaledLines(codeBlockEfforts, LlmScoringRequest.Operation.MODIFY);

        CpdPreComputed cpd = calculateCpdPenalty(request);
        StaticAnalysisPreComputed sa = calculateStaticAnalysisPenalty(request);

        return PreComputedScores.builder()
                .projectTotalStatements(request.getProjectTotalStatements())
                .projectTotalMethods(request.getProjectTotalMethods())
                .methodCapQuantileProd(request.getMethodCapQuantileProd())
                .methodCapQuantileTest(request.getMethodCapQuantileTest())
                .constructorCapQuantileProd(request.getConstructorCapQuantileProd())
                .constructorCapQuantileTest(request.getConstructorCapQuantileTest())
                .sizeFactor(Precision.round(sizeFactor, RunArgs.SCORE_PRECISION))
                .modifyMult(Precision.round(modifyMult, RunArgs.SCORE_PRECISION))
                .addMult(Precision.round(addMult, RunArgs.SCORE_PRECISION))
                .linesChanged(changeSummary.getTotalLinesChanged())
                .linesNew(linesNew)
                .linesModified(linesModified)
                .totalEffectiveStatements(totalEffectiveStatements)
                .filesChanged(filesChanged)
                .filesScopeMultiplier(Precision.round(filesScopeMultiplier, RunArgs.SCORE_PRECISION))
                .blockEffortSum(Precision.round(blockEffortSum, RunArgs.SCORE_PRECISION))
                .totalEffortRaw(Precision.round(totalEffortRaw, RunArgs.SCORE_PRECISION))
                .totalBaseline(Precision.round(totalBaseline, RunArgs.SCORE_PRECISION))
                .globalCap(Precision.round(globalCap, RunArgs.SCORE_PRECISION))
                .globalCapApplied(globalCapApplied)
                .globalCapDryRun(capDryRun)
                .codeBlocksModified(changeSummary.getCodeBlocksModified())
                .codeBlocksAdded(changeSummary.getCodeBlocksAdded())
                .classesModified(changeSummary.getClassesModified())
                .classesAdded(changeSummary.getClassesAdded())
                .testCodeScoreMultiplier(testMult)
                .testLinesChanged(changeSummary.getTestLinesChanged())
                .testCodeBlocksModified(changeSummary.getTestCodeBlocksModified())
                .testCodeBlocksAdded(changeSummary.getTestCodeBlocksAdded())
                .testClassesModified(changeSummary.getTestClassesModified())
                .testClassesAdded(changeSummary.getTestClassesAdded())
                .testFilesChanged(changeSummary.getTestFilesChanged())
                .volumeScore(Precision.round(totalVolumeScore, RunArgs.SCORE_PRECISION))
                .volumeExponent(args.getVolumeExponent())
                .baseEffort(Precision.round(baseEffort, RunArgs.SCORE_PRECISION))
                .cpdEffectivePenalty(cpd.getEffectivePenalty())
                .cpdCategory(cpd.getCategory())
                .cpdRecommendedImpact(cpd.getRecommendedImpact())
                .cpdTotalClones(cpd.getTotalClones())
                .cpdIntroducedClones(cpd.getIntroducedClones())
                .cpdTestOnlyClones(cpd.getTestOnlyClones())
                .staticAnalysisErrorCount(sa.getErrorCount())
                .staticAnalysisIntroducedCount(sa.getIntroducedCount())
                .staticAnalysisTestOnlyIntroducedCount(sa.getTestOnlyIntroducedCount())
                .staticAnalysisPreExistingCount(sa.getPreExistingCount())
                .staticAnalysisCategory(sa.getCategory())
                .staticAnalysisRecommendedImpact(sa.getRecommendedImpact())
                .codeBlockEfforts(codeBlockEfforts)
                .fileEfforts(fileEfforts)
                .build();
    }
    public PreComputedScores recompute(PreComputedScores original, LinePrices prices, Map<Pair<String, String>, Double> perBlockCoeff, Map<Pair<String, String>, Double> perBlockMovedFactor) {
        double maxDeviation = args.getDriverFactorMaxDeviation();

        /**
         * The first pass billed the files changed only outside their units for their changed lines, scaled down to the
         * limit. Left at that, a formatter pass over one file used up the limit with lines that cost nothing, and a value
         * changed in another file earned a fraction of its line. The lines paid for replace that bill, scale included, and
         * the figures shown beside it, or a file paid for no line would show up to a hundred.
         */
        Map<String, Double> linesPaid = prices.linesPaid(args.getLinesOutsideUnitsMax(), original.getCodeBlockEfforts().stream()
                .filter(CodeBlockEffort::isOutsideUnits)
                .filter(cbe -> cbe.getOperation() == LlmScoringRequest.Operation.MODIFY)
                .toList());
        RemovalScales removalScales = removalScales(original, prices);
        List<CodeBlockEffort> rescaled = Lists.newArrayListWithCapacity(original.getCodeBlockEfforts().size());
        for (CodeBlockEffort cbe : original.getCodeBlockEfforts()) {
            Pair<String, String> key = blockKey(cbe.getFile(), cbe.getSignature());
            double factor = prices.share(cbe);
            double scaledLines = cbe.getScaledLines();
            int cappedStatements = cbe.getCappedStatements();
            int effectiveLinesChanged = cbe.getEffectiveLinesChanged();
            boolean removalOutsideUnits = BooleanUtils.and(new boolean[] { cbe.isOutsideUnits(), cbe.getOperation() == LlmScoringRequest.Operation.DELETE });
            if (removalOutsideUnits) {
                effectiveLinesChanged = prices.linesRemoved(cbe.getFile());
                if (effectiveLinesChanged == 0) {
                    continue;
                }
            } else if (cbe.isOutsideUnits()) {
                scaledLines = linesPaid.get(cbe.getFile());
                cappedStatements = (int) Math.round(scaledLines);
                factor = scaledLines / cbe.getScaledLines();
            }
            /**
             * the per-block difficulty category weights effort only, never the driver score: volume stays
             * a pure measure so category remains independent of the volume axis. the per-block moved
             * factor strips the invocation share billed by relocated lines (deleted-line anchors and
             * moved-in additions) — a volume correction like the per-file factor, so it scales the
             * driver score as well
             */
            double categoryCoeff = perBlockCoeff.getOrDefault(key, 1.0);
            /** the lines written outside the units share their key with the removal in the same file, whose discount is not theirs */
            if (BooleanUtils.and(new boolean[] { cbe.isOutsideUnits(), BooleanUtils.negate(removalOutsideUnits) })) {
                categoryCoeff = 1.0;
            }
            double movedFactor = perBlockMovedFactor.getOrDefault(key, 1.0);
            double scaledDriverScore = cbe.getDriverScore() * factor * movedFactor;
            double scaledEffort = cbe.getEffort() * factor * movedFactor * categoryCoeff;
            if (cbe.getOperation() == LlmScoringRequest.Operation.DELETE) {
                scaledEffort *= removalScales.of(cbe);
            }
            /** applyAbuseSignals recomputes these from the rescaled totals, so they are reset rather than carried over */
            rescaled.add(cbe.toBuilder()
                    .effectiveLinesChanged(effectiveLinesChanged)
                    .scaledLines(scaledLines)
                    .cappedStatements(cappedStatements)
                    .driverScore(scaledDriverScore)
                    .effort(scaledEffort)
                    .effortShare(0.0)
                    .globalCapDriver(false)
                    .build());
        }

        double totalEffortRaw = rescaled.stream().mapToDouble(CodeBlockEffort::getEffort).sum();
        double totalBaseline = original.getTotalBaseline();
        double globalCap = original.getGlobalCap();
        boolean globalCapApplied = BooleanUtils.and(new boolean[] { totalBaseline > 0, totalEffortRaw > globalCap });
        boolean capDryRun = original.isGlobalCapDryRun();
        double blockEffortSum = BooleanUtils.and(new boolean[] { globalCapApplied, BooleanUtils.negate(capDryRun) }) ? globalCap : totalEffortRaw;
        double volumeScore = Math.pow(blockEffortSum, args.getVolumeExponent());

        List<CodeBlockEffort> codeBlockEfforts = applyAbuseSignals(rescaled, totalEffortRaw, globalCapApplied, maxDeviation);
        List<FileEffort> fileEfforts = groupByFile(codeBlockEfforts);

        double totalVolumeScore = volumeScore * original.getFilesScopeMultiplier();
        double baseEffort = totalVolumeScore;

        int totalEffectiveStatements = (int) Math.round(codeBlockEfforts.stream()
                .filter(not(CodeBlockEffort::isConfig))
                .filter(cbe -> cbe.getOperation() != LlmScoringRequest.Operation.DELETE)
                .mapToDouble(CodeBlockEffort::getDriverScore).sum());

        return original.toBuilder()
                .linesNew(sumScaledLines(codeBlockEfforts, LlmScoringRequest.Operation.NEW))
                .linesModified(sumScaledLines(codeBlockEfforts, LlmScoringRequest.Operation.MODIFY))
                .blockEffortSum(Precision.round(blockEffortSum, RunArgs.SCORE_PRECISION))
                .totalEffortRaw(Precision.round(totalEffortRaw, RunArgs.SCORE_PRECISION))
                .globalCapApplied(globalCapApplied)
                .volumeScore(Precision.round(totalVolumeScore, RunArgs.SCORE_PRECISION))
                .baseEffort(Precision.round(baseEffort, RunArgs.SCORE_PRECISION))
                .totalEffectiveStatements(totalEffectiveStatements)
                .codeBlockEfforts(codeBlockEfforts)
                .fileEfforts(fileEfforts)
                .build();
    }
    /**
     * The deletion ceiling ({@link #deletionCeilingScale}) for a commit in which a file lost lines outside its units and
     * changed in other ways too. The first pass clipped only the files that did nothing but lose lines: how many lines
     * the others lost is known once the lines are classified, and the git count would let a formatter pass use up the
     * ceiling. Production removals of the second kind are then clipped together with the first kind, by one scale that
     * replaces the one already in its effort: paid only from what the first kind left, a removal lost its whole reward to
     * one value changed beside it. For the first kind's own scale its moved lines count as they did in the first pass, so
     * that no change in another file raises it; they take nothing from the second kind. Test removals of the second kind are paid from what is left,
     * since they earn less for the same share of the ceiling.
     */
    private RemovalScales removalScales(PreComputedScores original, LinePrices prices) {
        List<CodeBlockEffort> removals = original.getCodeBlockEfforts().stream().filter(cbe -> cbe.getOperation() == LlmScoringRequest.Operation.DELETE).toList();
        List<CodeBlockEffort> alone = removals.stream().filter(not(CodeBlockEffort::isOutsideUnits)).toList();
        List<CodeBlockEffort> besideChanges = removals.stream().filter(CodeBlockEffort::isOutsideUnits).filter(not(CodeBlockEffort::isTest)).toList();
        List<CodeBlockEffort> besideChangesInTests = removals.stream().filter(CodeBlockEffort::isOutsideUnits).filter(CodeBlockEffort::isTest).toList();

        ToDoubleFunction<CodeBlockEffort> removed = cbe -> cbe.getDriverScore() * prices.share(cbe);
        double besideChangesSize = besideChanges.stream().mapToDouble(removed).sum();
        double firstPass = clipped(ceilingUsed(original, alone, CodeBlockEffort::getDriverScore, 0.0), 1.0);
        double aloneScale = clipped(ceilingUsed(original, alone, CodeBlockEffort::getDriverScore, besideChangesSize), 1.0);
        double besideChangesScale = clipped(ceilingUsed(original, alone, removed, besideChangesSize), 1.0);
        double paid = ceilingUsed(original, alone, cbe -> removed.applyAsDouble(cbe) * aloneScale, besideChangesSize * besideChangesScale);
        return new RemovalScales(aloneScale / firstPass, besideChangesScale,
                clipped(ceilingUsed(original, besideChangesInTests, removed, 0.0), Math.max(0.0, 1.0 - paid)));
    }
    private double ceilingUsed(PreComputedScores original, List<CodeBlockEffort> removals, ToDoubleFunction<CodeBlockEffort> size, double otherProductionSize) {
        return ceilingUsed(
                otherProductionSize + removals.stream().filter(not(CodeBlockEffort::isTest)).mapToDouble(size).sum(),
                removals.stream().filter(CodeBlockEffort::isTest).mapToDouble(size).sum(),
                original.getMethodCapQuantileProd(), original.getMethodCapQuantileTest(), args.getDeleteRewardMaxQuantileUnits());
    }
    public CpdPreComputed calculateCpdPenalty(LlmScoringRequest request) {
        DuplicationInfo dup = request.getDuplication();
        if (Objects.isNull(dup) || CollectionUtils.isEmpty(dup.getCloneDetails())) {
            /**
             * with detection switched off nothing was measured, so there is no evidence of cleanliness to reward:
             * absent data has to score neutral, or ignoreCpd silently buys the duplicate-free bonus on every commit.
             */
            double impact = args.isIgnoreCpd() ? 0.0 : args.getCpdCleanBonus();
            return new CpdPreComputed(0, CpdCategory.CLEAN, impact, 0, 0, 0);
        }
        List<CloneDetail> clones = dup.getCloneDetails();
        int total = clones.size();
        int introduced = 0;
        int testOnly = 0;
        double effectivePenalty = 0;
        PortedUnits ports = new PortedUnits(request);
        Collection<Set<Pair<String, String>>> repeats = RepeatedUnits.groups(request);
        for (CloneDetail clone : clones) {
            if (clone.isAllTestCode()) {
                testOnly++;
            }
            if (clone.isIntroducedInCommit()) {
                introduced++;
                if (BooleanUtils.negate(ports.isPaidAsCopy(clone, repeats))) {
                    effectivePenalty += clone.isAllTestCode() ? args.getTestCodePenaltyWeight() : 1.0;
                }
            }
        }
        effectivePenalty = Precision.round(effectivePenalty, CPD_ROUNDING_PRECISION);
        CpdCategory category;
        double impact;
        if (effectivePenalty <= args.getCpdCleanThreshold()) {
            category = CpdCategory.CLEAN;
            impact = args.getCpdCleanBonus();
        } else if (effectivePenalty <= args.getCpdAcceptableThreshold()) {
            category = CpdCategory.ACCEPTABLE;
            impact = 0;
        } else if (effectivePenalty <= args.getCpdModerateThreshold()) {
            category = CpdCategory.MODERATE;
            impact = args.getCpdModeratePenalty();
        } else if (effectivePenalty <= args.getCpdHighThreshold()) {
            category = CpdCategory.HIGH;
            impact = args.getCpdHighPenalty();
        } else {
            category = CpdCategory.SEVERE;
            impact = args.getCpdSeverePenalty();
        }
        return new CpdPreComputed(effectivePenalty, category, impact, total, introduced, testOnly);
    }
    public StaticAnalysisPreComputed calculateStaticAnalysisPenalty(LlmScoringRequest request) {
        Set<String> introducedProdErrorRules = Sets.newHashSet();
        Set<String> introducedTestErrorRules = Sets.newHashSet();
        Set<String> preExistingErrorRules = Sets.newHashSet();
        if (Objects.nonNull(request.getCodeBlockChanges())) {
            for (CodeBlockChange codeBlock : request.getCodeBlockChanges()) {
                if (Objects.nonNull(codeBlock.getDiagnostics())) {
                    for (DiagnosticInfo diag : codeBlock.getDiagnostics()) {
                        if (BooleanUtils
                                .and(new boolean[] { diag.getSeverity() == LlmScoringRequest.DiagnosticSeverity.ERROR, Objects.nonNull(diag.getRuleId()) })) {
                            if (diag.isIntroducedInCommit()) {
                                if (codeBlock.isTest()) {
                                    introducedTestErrorRules.add(diag.getRuleId());
                                } else {
                                    introducedProdErrorRules.add(diag.getRuleId());
                                }
                            } else {
                                preExistingErrorRules.add(diag.getRuleId());
                            }
                        }
                    }
                }
            }
        }
        /**
         * a rule seen in both prod and test blocks counts as prod (full weight); test-only rules
         * mirror the CPD test-clone discount and are weighted by testCodePenaltyWeight
         */
        introducedTestErrorRules.removeAll(introducedProdErrorRules);
        preExistingErrorRules.removeAll(introducedProdErrorRules);
        preExistingErrorRules.removeAll(introducedTestErrorRules);

        int introducedProdCount = introducedProdErrorRules.size();
        int testOnlyIntroducedCount = introducedTestErrorRules.size();
        int introducedCount = introducedProdCount + testOnlyIntroducedCount;
        int preExistingCount = preExistingErrorRules.size();
        int totalCount = introducedCount + preExistingCount;

        StaticAnalysisCategory category;
        double impact;
        if (introducedCount == 0) {
            category = StaticAnalysisCategory.CLEAN;
            /** as with CPD: uncollected diagnostics are not evidence of clean code, so they earn no bonus */
            impact = args.isIgnoreDiagnostics() ? 0.0 : args.getStaticAnalysisCleanBonus();
        } else {
            category = StaticAnalysisCategory.HAS_VIOLATIONS;
            double effectiveIntroduced = introducedProdCount + testOnlyIntroducedCount * args.getTestCodePenaltyWeight();
            impact = Math.max(-args.getStaticAnalysisPenaltyCap(),
                    args.getStaticAnalysisIntroducedPenalty() * effectiveIntroduced +
                            args.getStaticAnalysisPreExistingPenalty() * preExistingCount);
        }
        return new StaticAnalysisPreComputed(totalCount, introducedCount, testOnlyIntroducedCount, preExistingCount, category, Precision.round(impact, RunArgs.SCORE_PRECISION));
    }
    /**
     * A file of a language with code outside its units ({@link FileKind#isCodeOutsideUnits()}) that changed only there
     * has no code block, so a value changed in a table of constants would earn nothing. A file whose only changed units
     * are trivial has none either and is priced here too. Each such file is priced by its changed lines at the config
     * discount, seeded from its added lines and as many deleted ones, since a changed value is one of each. The deleted
     * lines past those are a removal, of a whole unit as a rule, and no value anyone wrote. All of them together are
     * paid for at most {@code linesOutsideUnitsMax} lines, every file scaled alike; once the lines have their prices,
     * {@link LinePrices#linesPaid} applies the limit again to what they cost. The removed lines are billed by
     * calculateRemovalsOutsideUnits, and a file that only lost lines by calculateDeletionOnlyFileEfforts.
     */
    private List<CodeBlockEffort> calculateOutsideUnitsEfforts(List<FileChange> fileChanges, Set<String> scoredCodeFiles, double modifyMult, double testMult) {
        List<FileChange> outside = CollectionUtils.emptyIfNull(fileChanges).stream()
                .filter(not(FileChange::isConfig))
                .filter(fc -> BooleanUtils.and(new boolean[] { BooleanUtils.negate(scoredCodeFiles.contains(fc.getPath())), fc.getLinesAdded() > 0 }))
                .filter(fc -> FileKinds.of(fc.getPath()).filter(FileKind::isCodeOutsideUnits).isPresent())
                .toList();
        int total = outside.stream().mapToInt(LinePrices::written).sum();
        double scale = Math.min(1.0, args.getLinesOutsideUnitsMax() / (double) Math.max(1, total));

        List<CodeBlockEffort> toReturn = Lists.newArrayList();
        for (FileChange fc : outside) {
            int rawLines = LinePrices.written(fc);
            double driverScore = rawLines * scale;
            double testWeight = fc.isTest() ? testMult : 1.0;
            toReturn.add(CodeBlockEffort.builder()
                    .file(fc.getPath())
                    .name(fc.getPath())
                    .operation(LlmScoringRequest.Operation.MODIFY)
                    .effectiveLinesChanged(rawLines)
                    .scaledLines(driverScore)
                    .driverScore(driverScore)
                    .cappedStatements((int) Math.round(driverScore))
                    .effort(driverScore * modifyMult * testWeight * args.getConfigFileScoreMultiplier())
                    .isTest(fc.isTest())
                    .isConfig(true)
                    .isOutsideUnits(true)
                    .build());
        }
        return toReturn;
    }
    /**
     * The removal in each file calculateOutsideUnitsEfforts prices, at the rate calculateDeletionOnlyFileEfforts pays a
     * file that only lost lines: without it, one value changed or line re-spaced beside a large removal took the whole
     * deletion reward away. Every deleted line is billed here, since only the classification tells the removed ones from
     * the old side of changed and moved lines; recompute keeps those, and drops the block of a file that lost none.
     */
    private List<CodeBlockEffort> calculateRemovalsOutsideUnits(LlmScoringRequest request, Set<String> scoredCodeFiles, double modifyMult, double testMult) {
        List<CodeBlockEffort> toReturn = Lists.newArrayList();
        for (FileChange fc : CollectionUtils.emptyIfNull(request.getFileChanges())) {
            if (BooleanUtils.and(new boolean[] { args.getDeleteRewardWeight() > 0.0, fc.getLinesAdded() > 0,
                    isRemovalRewarded(fc, scoredCodeFiles), FileKinds.of(fc.getPath()).filter(FileKind::isCodeOutsideUnits).isPresent() })) {
                double driverScore = deletionDriverScore(fc, request.getMethodScalerProd(), request.getMethodScalerTest(), false);
                double testWeight = fc.isTest() ? testMult : 1.0;
                toReturn.add(CodeBlockEffort.builder()
                        .file(fc.getPath())
                        .name(fc.getPath())
                        .operation(LlmScoringRequest.Operation.DELETE)
                        .effectiveLinesChanged(fc.getLinesDeleted())
                        .driverScore(driverScore)
                        .cappedStatements((int) Math.round(driverScore))
                        .effort(driverScore * modifyMult * testWeight * args.getDeleteRewardWeight())
                        .isTest(fc.isTest())
                        .isOutsideUnits(true)
                        .build());
            }
        }
        return toReturn;
    }
    public static List<CodeBlockEffort> calculateCodeBlockEfforts(
            List<CodeBlockChange> codeBlocks,
            DriverScaler methodScalerProd,
            DriverScaler methodScalerTest,
            DriverScaler constructorScalerProd,
            DriverScaler constructorScalerTest,
            int methodCapQuantileProd,
            int methodCapQuantileTest,
            int constructorCapQuantileProd,
            int constructorCapQuantileTest,
            double addMult,
            double modifyMult,
            double testMult,
            double maxDeviation,
            boolean degraded) {
        if (CollectionUtils.isEmpty(codeBlocks)) {
            return Lists.newArrayList();
        }

        List<CodeBlockEffort> toReturn = Lists.newArrayList();
        for (CodeBlockChange block : codeBlocks) {
            if (block.isDelete()) {
                continue;
            }

            DriverScaler scaler = selectScaler(block, methodScalerProd, methodScalerTest, constructorScalerProd, constructorScalerTest);

            double changeRatio = 1.0;
            int invocationsChanged = 0;
            double driverScore;
            double projectedLines;
            double projectedNcss;
            double projectedInvocations;
            double deviationNcss;
            double deviationInvocations;
            int blockLines = block.getBodyCodeLines();
            /**
             * degraded build-failure scoring runs without a full project scan, so the driver scalers are
             * empty; fall back to raw changed/added line count (like config files) so code blocks still
             * earn effort instead of collapsing to zero. Gated on degraded: a normal commit with an empty
             * scaler keeps the statistical model's zero, so this never silently un-normalizes normal scores
             */
            if (block.isModify()) {
                int linesChanged = Math.min(block.getTotalLinesChanged(), blockLines);
                changeRatio = computeChangeRatio(block);
                invocationsChanged = block.getEffectiveInvocationsChanged();
                driverScore = degraded && scaler.isEmpty()
                        ? linesChanged
                        : DriverScore.forModify(scaler, linesChanged, invocationsChanged);
                projectedLines = linesChanged;
                projectedNcss = 0.0;
                projectedInvocations = invocationsChanged * scaler.invocationsFactor();
                deviationNcss = 0.0;
                deviationInvocations = 0.0;
            } else {
                driverScore = degraded && scaler.isEmpty()
                        ? blockLines
                        : DriverScore.forNew(scaler, blockLines,
                                block.getNonCommentCodeStatements(), block.getDirectInvocationCount());
                projectedLines = blockLines;
                projectedNcss = block.getNonCommentCodeStatements() * scaler.ncssFactor();
                projectedInvocations = block.getDirectInvocationCount() * scaler.invocationsFactor();
                deviationNcss = relativeDeviation(block.getNonCommentCodeStatements(), blockLines, bucketRatio(scaler.ncss(), scaler.lines()));
                deviationInvocations = relativeDeviation(block.getDirectInvocationCount(), blockLines, bucketRatio(scaler.invocations(), scaler.lines()));
            }

            int bucketQuantile = selectBucketQuantile(block, methodCapQuantileProd, methodCapQuantileTest, constructorCapQuantileProd, constructorCapQuantileTest);
            int cappedStatements = (int) Math.round(driverScore);
            double operationMult = block.isNew() ? addMult : modifyMult;
            double testWeight = block.isTest() ? testMult : 1.0;
            double effort = driverScore * operationMult * testWeight;
            double bucketBaseline = bucketQuantile * operationMult * testWeight;

            boolean ratioOutlier = BooleanUtils.or(new boolean[] { deviationNcss > maxDeviation, deviationInvocations > maxDeviation });

            toReturn.add(CodeBlockEffort.builder()
                    .file(block.getFile())
                    .name(block.getName())
                    .signature(block.getSignature())
                    .operation(block.getOperation())
                    .nonCommentCodeStatements(block.getNonCommentCodeStatements())
                    .directInvocationCount(block.getDirectInvocationCount())
                    .effectiveInvocationsChanged(invocationsChanged)
                    .nonCommentCodeLines(block.getNonCommentCodeLines())
                    .commentLines(block.getCommentLines())
                    .effectiveLinesChanged(block.getTotalLinesChanged())
                    .changeRatio(Precision.round(changeRatio, RunArgs.SCORE_PRECISION))
                    .scaledLines(Precision.round(projectedLines, RunArgs.SCORE_PRECISION))
                    .scaledNcss(Precision.round(projectedNcss, RunArgs.SCORE_PRECISION))
                    .scaledInvocations(Precision.round(projectedInvocations, RunArgs.SCORE_PRECISION))
                    .driverScore(driverScore)
                    .cappedStatements(cappedStatements)
                    .effort(effort)
                    .bucketBaseline(bucketBaseline)
                    .isTest(block.isTest())
                    .blockRatioDeviationNcss(Precision.round(deviationNcss, RunArgs.SCORE_PRECISION))
                    .blockRatioDeviationInvocations(Precision.round(deviationInvocations, RunArgs.SCORE_PRECISION))
                    .blockRatioOutlier(ratioOutlier)
                    .deletedCallAnchors(block.getDeletedCallAnchors())
                    .nestedRanges(block.getNestedRanges())
                    .bodyStartLine(block.getBodyStartLine())
                    .bodyEndLine(block.getBodyEndLine())
                    .bodyCodeLines(block.getBodyCodeLines())
                    .build());
        }
        return toReturn;
    }
    /**
     * non-code text files (pom.xml, proto) have no code blocks, so their effort is computed from line
     * count alone: one synthetic block per file weighted by the config multiplier. The LLM diff
     * classification later rescales these in recompute, collapsing cosmetic and in-place churn.
     */
    private static List<CodeBlockEffort> calculateConfigFileEfforts(List<FileChange> fileChanges, double modifyMult, double configMult) {
        if (CollectionUtils.isEmpty(fileChanges)) {
            return Lists.newArrayList();
        }

        List<CodeBlockEffort> toReturn = Lists.newArrayList();
        for (FileChange fc : fileChanges) {
            if (BooleanUtils.negate(fc.isConfig())) {
                continue;
            }
            /**
             * seed from added + deleted (like a Java block's totalLinesChanged) so the diff
             * classification factor effectiveLines/(added+deleted) collapses each delete+add pair
             * exactly once in recompute — seeding with max() would collapse the pair a second time
             */
            int rawLines = LinePrices.changed(fc);
            if (rawLines <= 0) {
                continue;
            }

            double driverScore = rawLines;
            double effort = driverScore * modifyMult * configMult;
            /**
             * bucketBaseline 0 keeps config out of the global-cap baseline; isConfig excludes it from
             * the effective-statements metric. scaledLines carries the line volume — lines are the
             * block's only driver component — so config churn shows up in the added/modified line
             * split instead of reporting zero lines for a real pom/proto change
             */
            toReturn.add(CodeBlockEffort.builder()
                    .file(fc.getPath())
                    .name(fc.getPath())
                    .operation(LlmScoringRequest.Operation.MODIFY)
                    .effectiveLinesChanged(rawLines)
                    .scaledLines(driverScore)
                    .driverScore(driverScore)
                    .cappedStatements((int) Math.round(driverScore))
                    .effort(effort)
                    .isConfig(true)
                    .build());
        }
        return toReturn;
    }
    /**
     * a degraded build-failure submission scores diff-only for every file the source index failed to
     * parse into a code block, so a changed structured source file that would normally yield code blocks
     * earns nothing and the commit collapses to zero. Price each such file from line count — one synthetic
     * block per file, seeded from added + deleted like config so the diff classification factor collapses
     * cosmetic/moved churn in recompute, weighted by the add/modify multiplier and the test discount but
     * WITHOUT the config discount (code outweighs config). Files already scored as code blocks
     * (scoredCodeFiles) are excluded, so a fully-parsed degraded commit is unaffected and a partially
     * parsed one still credits its unparsed files. Pure-deletion files (no added line) carry no code and
     * are priced by calculateDeletionOnlyFileEfforts instead.
     */
    @VisibleForTesting
    public static List<CodeBlockEffort> calculateDegradedSourceFileEfforts(List<FileChange> fileChanges, Set<String> scoredCodeFiles,
            double addMult, double modifyMult, double testMult) {
        if (CollectionUtils.isEmpty(fileChanges)) {
            return Lists.newArrayList();
        }

        List<CodeBlockEffort> toReturn = Lists.newArrayList();
        for (FileChange fc : fileChanges) {
            boolean structuredSourceAddition = BooleanUtils.and(new boolean[] {
                    BooleanUtils.negate(fc.isConfig()),
                    BooleanUtils.negate(scoredCodeFiles.contains(fc.getPath())),
                    LanguageCapabilities.isLineFilteringLanguage(fc.getLanguage()),
                    fc.getLinesAdded() > 0 });
            if (BooleanUtils.negate(structuredSourceAddition)) {
                continue;
            }

            int rawLines = LinePrices.changed(fc);
            boolean isNew = fc.getChangeType() == LlmScoringRequest.FileChangeType.ADDED;
            double operationMult = isNew ? addMult : modifyMult;
            double testWeight = fc.isTest() ? testMult : 1.0;
            double driverScore = rawLines;
            double effort = driverScore * operationMult * testWeight;

            /**
             * isConfig false so these count as real code effort (effective statements, line split);
             * bucketBaseline 0 keeps them out of the global-cap baseline, matching degraded's absent scan
             */
            toReturn.add(CodeBlockEffort.builder()
                    .file(fc.getPath())
                    .name(fc.getPath())
                    .operation(isNew ? LlmScoringRequest.Operation.NEW : LlmScoringRequest.Operation.MODIFY)
                    .effectiveLinesChanged(rawLines)
                    .scaledLines(rawLines)
                    .driverScore(driverScore)
                    .cappedStatements((int) Math.round(driverScore))
                    .effort(effort)
                    .isTest(fc.isTest())
                    .build());
        }
        return toReturn;
    }
    /**
     * a surviving file whose only effective change is deletion and that produced no scored code block
     * (scoredCodeFiles) yields no effort for its removed lines by default — deletions inside a surviving
     * MODIFY block are already billed there, so those files are excluded to avoid double counting. when
     * deleteRewardWeight &gt; 0 the remaining deletion-only files (change type MODIFIED, structured code,
     * non-config, no scored block) are credited with one synthetic effort priced like an in-place modify
     * of the removed lines (forModify, line-parity) scaled by the fractional weight — so a removal earns
     * at most that share of a same-size true_modify. files with any effective added line are skipped;
     * config deletions are already line-count scored; whole-file removals (change type DELETED) are
     * excluded. cosmetic/moved deletions are discounted later by the per-file diff-classification factor
     * in recompute, exactly as for real blocks.
     */
    @VisibleForTesting
    public static List<CodeBlockEffort> calculateDeletionOnlyFileEfforts(List<FileChange> fileChanges, Set<String> scoredCodeFiles,
            DriverScaler methodScalerProd, DriverScaler methodScalerTest,
            double modifyMult, double testMult, double deleteRewardWeight, boolean degraded,
            int methodCapQuantileProd, int methodCapQuantileTest, double maxQuantileUnits) {
        if (BooleanUtils.or(new boolean[] { deleteRewardWeight <= 0.0, CollectionUtils.isEmpty(fileChanges) })) {
            return Lists.newArrayList();
        }

        double deletionScale = deletionCeilingScale(fileChanges, scoredCodeFiles, methodScalerProd, methodScalerTest,
                degraded, methodCapQuantileProd, methodCapQuantileTest, maxQuantileUnits);

        List<CodeBlockEffort> toReturn = Lists.newArrayList();
        for (FileChange fc : fileChanges) {
            if (BooleanUtils.negate(isDeletionOnly(fc, scoredCodeFiles))) {
                continue;
            }

            double driverScore = deletionDriverScore(fc, methodScalerProd, methodScalerTest, degraded);
            double testWeight = fc.isTest() ? testMult : 1.0;
            double effort = driverScore * modifyMult * testWeight * deleteRewardWeight * deletionScale;

            /**
             * bucketBaseline 0 keeps deletion out of the global-cap baseline (like config); operation
             * DELETE excludes it from both the added/modified scaled-line split and effective statements
             */
            toReturn.add(CodeBlockEffort.builder()
                    .file(fc.getPath())
                    .name(fc.getPath())
                    .operation(LlmScoringRequest.Operation.DELETE)
                    .effectiveLinesChanged(fc.getLinesDeleted())
                    .driverScore(driverScore)
                    .cappedStatements((int) Math.round(driverScore))
                    .effort(effort)
                    .isTest(fc.isTest())
                    .build());
        }
        return toReturn;
    }
    /**
     * The per-block global cap cannot bound a deletion sweep. A mass removal is broad and shallow —
     * thousands of lines spread over dozens of files, each individually unremarkable — so its share of
     * the cap budget grows with file count exactly as fast as its effort does, and the cap never binds.
     * (Measured: a 3024-line removal over 59 files carries 2016 effort units against a 3098-unit budget.)
     * So the deletion contribution is bounded absolutely instead, at `maxQuantileUnits` p95-sized method
     * removals' worth of reward regardless of how many files it touches, and every deletion block is
     * scaled by the same factor so their relative sizes survive.
     */
    private static double deletionCeilingScale(List<FileChange> fileChanges, Set<String> scoredCodeFiles,
            DriverScaler methodScalerProd, DriverScaler methodScalerTest, boolean degraded,
            int methodCapQuantileProd, int methodCapQuantileTest, double maxQuantileUnits) {
        /**
         * driver scores are accumulated UNWEIGHTED by testMult. The ceiling is denominated in p95-sized
         * method removals — a size, not a reward — so weighting one side of the comparison and not the other
         * cancelled the test discount exactly where the cap binds: a mass test cleanup and an identical
         * production cleanup both landed on the same clipped total, handing the test sweep back the 1/testMult
         * it is discounted by everywhere else. testMult still applies to the effort each block earns.
         */
        double prodDriverEffort = 0.0;
        double testDriverEffort = 0.0;
        for (FileChange fc : fileChanges) {
            if (isDeletionOnly(fc, scoredCodeFiles)) {
                double driver = deletionDriverScore(fc, methodScalerProd, methodScalerTest, degraded);
                if (fc.isTest()) {
                    testDriverEffort += driver;
                } else {
                    prodDriverEffort += driver;
                }
            }
        }

        return clipped(ceilingUsed(prodDriverEffort, testDriverEffort, methodCapQuantileProd, methodCapQuantileTest, maxQuantileUnits), 1.0);
    }
    /** how much of the deletion ceiling removals of this size take, 1 being all of it, and 0 when there is no ceiling */
    private static double ceilingUsed(double prodDriverEffort, double testDriverEffort, int methodCapQuantileProd, int methodCapQuantileTest, double maxQuantileUnits) {
        double quantile = deletionCeilingQuantile(prodDriverEffort, testDriverEffort, methodCapQuantileProd, methodCapQuantileTest);
        if (BooleanUtils.or(new boolean[] { maxQuantileUnits <= 0.0, quantile <= 0.0 })) {
            return 0.0;
        }

        /**
         * modifyMult and deleteRewardWeight scale the ceiling and the raw effort identically, so they
         * cancel out of the ratio and are deliberately absent from both sides
         */
        return (prodDriverEffort + testDriverEffort) / (maxQuantileUnits * quantile);
    }
    private static double clipped(double used, double available) {
        return used <= available ? 1.0 : available / used;
    }
    /**
     * The ceiling is denominated in p95-sized method removals, so it has to be measured with the same
     * yardstick the effort was: test files are priced on the test scaler, and clipping them against the
     * production quantile scores dead-test removal below identical dead-production removal in any project
     * whose test methods are the larger of the two — a difference the model states nowhere. Blend the two
     * by where the deletions actually are, falling back to whichever bucket the project has.
     */
    private static double deletionCeilingQuantile(double prodDriverEffort, double testDriverEffort,
            int methodCapQuantileProd, int methodCapQuantileTest) {
        if (methodCapQuantileProd <= 0) {
            return methodCapQuantileTest;
        }
        if (methodCapQuantileTest <= 0) {
            return methodCapQuantileProd;
        }

        double total = prodDriverEffort + testDriverEffort;
        if (total <= 0.0) {
            return methodCapQuantileProd;
        }
        return (prodDriverEffort * methodCapQuantileProd + testDriverEffort * methodCapQuantileTest) / total;
    }
    private static boolean isDeletionOnly(FileChange fc, Set<String> scoredCodeFiles) {
        return BooleanUtils.and(new boolean[] { fc.getLinesAdded() == 0, isRemovalRewarded(fc, scoredCodeFiles) });
    }
    private static boolean isRemovalRewarded(FileChange fc, Set<String> scoredCodeFiles) {
        boolean renamed = BooleanUtils.and(new boolean[] {
                fc.getChangeType() == LlmScoringRequest.FileChangeType.RENAMED,
                FileKinds.of(fc.getPath()).filter(FileKind::isCodeOutsideUnits).isPresent() });
        return BooleanUtils.and(new boolean[] {
                BooleanUtils.or(new boolean[] { renamed, fc.getChangeType() == LlmScoringRequest.FileChangeType.MODIFIED }),
                fc.isLinesJustificationRequired(),
                BooleanUtils.negate(fc.isConfig()),
                BooleanUtils.negate(scoredCodeFiles.contains(fc.getPath())),
                fc.getLinesDeleted() > 0 });
    }
    /**
     * degraded commits carry empty scalers, where forModify returns 0 and the removal would collapse to
     * zero; fall back to the raw deleted-line count so degraded pure-deletion files earn the same
     * fractional reward as any other removal
     */
    private static double deletionDriverScore(FileChange fc, DriverScaler methodScalerProd, DriverScaler methodScalerTest, boolean degraded) {
        DriverScaler scaler = fc.isTest() ? methodScalerTest : methodScalerProd;
        if (degraded && scaler.isEmpty()) {
            return fc.getLinesDeleted();
        }
        return DriverScore.forModify(scaler, fc.getLinesDeleted(), 0);
    }
    private static List<CodeBlockEffort> applyAbuseSignals(List<CodeBlockEffort> initialEfforts, double totalEffortRaw, boolean globalCapApplied, double maxDeviation) {
        if (CollectionUtils.isEmpty(initialEfforts)) {
            return initialEfforts;
        }
        List<CodeBlockEffort> toReturn = Lists.newArrayListWithCapacity(initialEfforts.size());
        for (CodeBlockEffort cbe : initialEfforts) {
            double effortShare = totalEffortRaw > 0 ? cbe.getEffort() / totalEffortRaw : 0.0;
            boolean globalCapDriver = globalCapApplied && effortShare > maxDeviation;
            toReturn.add(cbe.toBuilder()
                    .effortShare(effortShare)
                    .globalCapDriver(globalCapDriver)
                    .build());
        }
        return toReturn;
    }
    /**
     * Added/modified line volume, config included: a pom-only commit really does change lines, and
     * reporting zero made every line metric blind to ~30% of commits. Config blocks are always
     * MODIFY (they are seeded from added + deleted), so their churn lands in the modified bucket
     * even for a brand-new descriptor — switching them to NEW would move them into the per-block
     * category coefficients and change scores, which this reporting metric must not do.
     */
    private static int sumScaledLines(List<CodeBlockEffort> blocks, LlmScoringRequest.Operation operation) {
        return (int) Math.round(blocks.stream()
                .filter(cbe -> cbe.getOperation() == operation)
                .mapToDouble(CodeBlockEffort::getScaledLines)
                .sum());
    }
    private static double bucketRatio(DriverScaler.DimensionStats numerator, DriverScaler.DimensionStats denominator) {
        if (denominator.p50() <= 0.0) {
            return 0.0;
        }
        return numerator.p50() / denominator.p50();
    }
    private static double relativeDeviation(int blockNumerator, int blockDenominator, double bucketRatio) {
        if (BooleanUtils.or(new boolean[] { blockDenominator <= 0, bucketRatio <= 0.0 })) {
            return 0.0;
        }
        double blockRatio = (double) blockNumerator / blockDenominator;
        return Math.abs(blockRatio - bucketRatio) / bucketRatio;
    }
    private static DriverScaler selectScaler(
            CodeBlockChange block,
            DriverScaler methodScalerProd,
            DriverScaler methodScalerTest,
            DriverScaler constructorScalerProd,
            DriverScaler constructorScalerTest) {
        if (block.isConstructor()) {
            return block.isTest() ? constructorScalerTest : constructorScalerProd;
        }
        return block.isTest() ? methodScalerTest : methodScalerProd;
    }
    private static int selectBucketQuantile(
            CodeBlockChange block,
            int methodCapQuantileProd,
            int methodCapQuantileTest,
            int constructorCapQuantileProd,
            int constructorCapQuantileTest) {
        int primary;
        int fallback;
        if (block.isConstructor()) {
            primary = block.isTest() ? constructorCapQuantileTest : constructorCapQuantileProd;
            fallback = block.isTest() ? constructorCapQuantileProd : constructorCapQuantileTest;
        } else {
            primary = block.isTest() ? methodCapQuantileTest : methodCapQuantileProd;
            fallback = block.isTest() ? methodCapQuantileProd : methodCapQuantileTest;
        }
        return primary > 0 ? primary : fallback;
    }
    private static double computeChangeRatio(CodeBlockChange block) {
        if (block.getBodyCodeLines() <= 0) {
            return 0.0;
        }
        double ratio = (double) block.getTotalLinesChanged() / block.getBodyCodeLines();
        return Math.min(ratio, 1.0);
    }
    public static Pair<String, String> blockKey(String file, String signature) {
        return Pair.of(file, signature);
    }
    @VisibleForTesting
    public static List<FileEffort> groupByFile(List<CodeBlockEffort> blockEfforts) {
        if (CollectionUtils.isEmpty(blockEfforts)) {
            return Lists.newArrayList();
        }
        Map<String, List<CodeBlockEffort>> byFile = blockEfforts.stream().collect(Collectors.groupingBy(CodeBlockEffort::getFile, Collectors.toList()));

        return byFile.entrySet().stream().map(entry -> {
            List<CodeBlockEffort> blocks = entry.getValue();
            double totalEffort = blocks.stream().mapToDouble(CodeBlockEffort::getEffort).sum();
            boolean isTest = blocks.iterator().next().isTest();

            int outliers = (int) blocks.stream().filter(CodeBlockEffort::isBlockRatioOutlier).count();
            int capDrivers = (int) blocks.stream().filter(CodeBlockEffort::isGlobalCapDriver).count();
            double maxDevNcss = blocks.stream().mapToDouble(CodeBlockEffort::getBlockRatioDeviationNcss).max().orElse(0.0);
            double maxDevInvocs = blocks.stream().mapToDouble(CodeBlockEffort::getBlockRatioDeviationInvocations).max().orElse(0.0);
            boolean abusive = outliers * 2 > blocks.size();

            return new FileEffort(entry.getKey(), totalEffort, isTest, blocks, outliers, capDrivers, maxDevNcss, maxDevInvocs, abusive);
        }).sorted(Comparator.comparingDouble(FileEffort::getTotalEffort).reversed()).collect(Collectors.toList());
    }

    @Value
    @Builder(toBuilder = true)
    public static class PreComputedScores {
        long projectTotalStatements;
        int projectTotalMethods;
        int methodCapQuantileProd;
        int methodCapQuantileTest;
        int constructorCapQuantileProd;
        int constructorCapQuantileTest;
        double sizeFactor;
        double modifyMult;
        double addMult;
        int linesChanged;
        int linesNew;
        int linesModified;
        int totalEffectiveStatements;
        int filesChanged;
        double filesScopeMultiplier;
        double blockEffortSum;
        double totalEffortRaw;
        double totalBaseline;
        double globalCap;
        boolean globalCapApplied;
        boolean globalCapDryRun;
        int codeBlocksModified;
        int codeBlocksAdded;
        int classesModified;
        int classesAdded;
        double testCodeScoreMultiplier;
        int testLinesChanged;
        int testCodeBlocksModified;
        int testCodeBlocksAdded;
        int testClassesModified;
        int testClassesAdded;
        int testFilesChanged;
        double volumeScore;
        double volumeExponent;
        double baseEffort;
        double cpdEffectivePenalty;
        CpdCategory cpdCategory;
        double cpdRecommendedImpact;
        int cpdTotalClones;
        int cpdIntroducedClones;
        int cpdTestOnlyClones;
        int staticAnalysisErrorCount;
        int staticAnalysisIntroducedCount;
        int staticAnalysisTestOnlyIntroducedCount;
        int staticAnalysisPreExistingCount;
        StaticAnalysisCategory staticAnalysisCategory;
        double staticAnalysisRecommendedImpact;
        @Builder.Default
        List<CodeBlockEffort> codeBlockEfforts = Lists.newArrayList();
        @Builder.Default
        List<FileEffort> fileEfforts = Lists.newArrayList();
    }

    @Value
    public static class CpdPreComputed {
        double effectivePenalty;
        CpdCategory category;
        double recommendedImpact;
        int totalClones;
        int introducedClones;
        int testOnlyClones;
    }

    public enum CpdCategory {
        CLEAN,
        ACCEPTABLE,
        MODERATE,
        HIGH,
        SEVERE
    }

    public enum StaticAnalysisCategory {
        CLEAN,
        HAS_VIOLATIONS
    }

    @Value
    public static class StaticAnalysisPreComputed {
        int errorCount;
        int introducedCount;
        int testOnlyIntroducedCount;
        int preExistingCount;
        StaticAnalysisCategory category;
        double recommendedImpact;
    }

    /**
     * built through the builder rather than positionally: with five consecutive doubles and three consecutive
     * ints, transposing an adjacent same-typed pair compiles cleanly and silently changes every score emitted.
     */
    @Value
    @Builder(toBuilder = true)
    public static class CodeBlockEffort {
        String file;
        String name;
        String signature;
        LlmScoringRequest.Operation operation;
        int nonCommentCodeStatements;
        int directInvocationCount;
        int effectiveInvocationsChanged;
        int nonCommentCodeLines;
        int commentLines;
        int effectiveLinesChanged;
        double changeRatio;
        double scaledLines;
        double scaledNcss;
        double scaledInvocations;
        double driverScore;
        int cappedStatements;
        double effort;
        double bucketBaseline;
        boolean isTest;
        double blockRatioDeviationNcss;
        double blockRatioDeviationInvocations;
        boolean blockRatioOutlier;
        double effortShare;
        boolean globalCapDriver;
        int bodyStartLine;
        int bodyEndLine;
        int bodyCodeLines;
        boolean isConfig;
        /** a file changed only outside its units, billed by its lines within the limit all such files share */
        boolean isOutsideUnits;

        /**
         * The request block's deletedCallAnchors: the new-file anchors of the deleted lines whose calls this block was
         * billed. FinalScoreCalculator takes a moved-out line's calls back from every block whose anchors hold the line's,
         * so a block built without them is never discounted for calls that moved out of it, nor shows a changed line as one.
         */
        @Builder.Default
        Set<Integer> deletedCallAnchors = Sets.newHashSet();

        /** the request block's nestedRanges: the lines of the units nested in this one, which its line counts leave out */
        @Builder.Default
        List<int[]> nestedRanges = Lists.newArrayList();
    }

    @Value
    public static class FileEffort {
        String file;
        double totalEffort;
        boolean isTest;
        List<CodeBlockEffort> codeBlockEfforts;
        int blocksFlaggedAsRatioOutlier;
        int blocksFlaggedAsGlobalCapDriver;
        double maxBlockRatioDeviationNcss;
        double maxBlockRatioDeviationInvocations;
        boolean fileFlaggedAsAbusive;
    }

    /** what the effort of a removal is multiplied by: in a file that only lost lines, and in production and test files that changed in other ways too */
    private static final class RemovalScales extends ImmutableTriple<Double, Double, Double> {
        private static final long serialVersionUID = 1L;

        private RemovalScales(double alone, double besideChanges, double besideChangesInTests) {
            super(alone, besideChanges, besideChangesInTests);
        }
        private double of(CodeBlockEffort removal) {
            double toReturn = getLeft();
            if (removal.isOutsideUnits()) {
                toReturn = removal.isTest() ? getRight() : getMiddle();
            }
            return toReturn;
        }
    }
}
