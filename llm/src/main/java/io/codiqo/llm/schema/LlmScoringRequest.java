package io.codiqo.llm.schema;

import static java.util.function.Predicate.not;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.apache.commons.collections4.CollectionUtils;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.Sets;

import io.codiqo.api.diff.DiffLines;
import io.codiqo.api.diff.IneffectiveLineFilter;
import io.codiqo.api.metrics.DriverScaler;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LlmScoringRequest {
    private String commitHash;
    private String commitMessage;
    private String author;
    private String authorEmail;
    private String timestamp;
    private String repository;
    private String branch;
    private boolean revertCommit;
    private String revertedCommitId;

    private ChangeSummary changeSummary;
    @Builder.Default
    private List<FileChange> fileChanges = Lists.newArrayList();
    @Builder.Default
    private List<CodeBlockChange> codeBlockChanges = Lists.newArrayList();
    private CoverageInfo coverage;
    private ComplexityMetrics complexity;
    private DuplicationInfo duplication;
    private BuildFailureInfo buildFailure;

    /**
     * In-process inputs, kept out of the JSON the model receives: the model sees their effect through the
     * pre-computed scores instead.
     */
    @JsonIgnore
    @Builder.Default
    private DriverScaler methodScalerProd = DriverScaler.EMPTY;
    @JsonIgnore
    @Builder.Default
    private DriverScaler methodScalerTest = DriverScaler.EMPTY;
    @JsonIgnore
    @Builder.Default
    private DriverScaler constructorScalerProd = DriverScaler.EMPTY;
    @JsonIgnore
    @Builder.Default
    private DriverScaler constructorScalerTest = DriverScaler.EMPTY;
    /**
     * The project's own size: its totals, and the unit of each kind at the configured quantile
     * ({@code RunArgs.statsQuantile}), which the global cap and the deletion ceiling are measured in. Zero where the
     * submission carries no project metrics, and a cap whose quantiles are all zero does not apply.
     */
    @JsonIgnore
    private long projectTotalStatements;
    @JsonIgnore
    private int projectTotalMethods;
    @JsonIgnore
    private int methodCapQuantileProd;
    @JsonIgnore
    private int methodCapQuantileTest;
    @JsonIgnore
    private int constructorCapQuantileProd;
    @JsonIgnore
    private int constructorCapQuantileTest;

    /**
     * Present when this is a diff-only degraded analysis of a build-breaking commit — no
     * coverage/static-analysis/duplication/code-unit data was collectable.
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class BuildFailureInfo {
        private String reason;
        private String category;
        private String detail;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ChangeSummary {
        private int totalFilesChanged;
        private int totalLinesChanged;
        private int linesAdded;
        private int linesDeleted;
        private int linesModified;

        private int codeBlocksAdded;
        private int codeBlocksModified;
        private int codeBlocksDeleted;
        private int classesAdded;
        private int classesModified;
        private int classesDeleted;

        private int testLinesChanged;
        private int testCodeBlocksAdded;
        private int testCodeBlocksModified;
        private int testClassesAdded;
        private int testClassesModified;
        private int testFilesChanged;

        @Builder.Default
        private List<String> packagesAffected = Lists.newArrayList();
        private ChangeType changeType;
    }

    public enum ChangeType {
        FEATURE, BUGFIX, REFACTOR, CONFIG, TEST
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class FileChange {
        private String path;
        private FileChangeType changeType;
        private int linesAdded;
        private int linesDeleted;
        private String diff;
        private String language;
        private boolean isTest;
        private boolean isConfig;
        private boolean linesJustificationRequired;

        /** In-process input, kept out of the JSON: the model sees its effect as the cleaned diff. */
        @JsonIgnore
        @Builder.Default
        private IneffectiveLineFilter lineFilter = IneffectiveLineFilter.NONE;

        /** the diff as {@code lineFilter} reads it; handed in by whoever read it already, else read when first asked for */
        @JsonIgnore
        @Getter(AccessLevel.NONE)
        @Setter(AccessLevel.NONE)
        @ToString.Exclude
        @EqualsAndHashCode.Exclude
        private DiffLines diffLines;

        public DiffLines diffLines() {
            if (Objects.isNull(diffLines)) {
                diffLines = DiffLines.read(diff, lineFilter);
            }
            return diffLines;
        }
    }

    public enum FileChangeType {
        ADDED, MODIFIED, DELETED, RENAMED
    }

    public enum Operation {
        NEW, MODIFY, DELETE
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CodeBlockChange {
        private String className;
        private String name;
        private String signature;
        private String fullyQualifiedName;

        private Operation operation;

        private String file;
        private int startLine;
        private int endLine;
        /** Body block range: the lines of `{` and `}`. 0 when the block has no body (abstract / interface methods). */
        private int bodyStartLine;
        private int bodyEndLine;

        /**
         * For MODIFY: the new-file anchors of the deleted lines whose calls this block was billed
         * ({@code effectiveInvocationsChanged}), by the rule the client billed them with
         * ({@link io.codiqo.api.diff.NestedBlockRanges#billsDeletion}, over the block's whole location). The scorer takes a
         * moved-out line's calls back from exactly these blocks, rather than finding a block again by its body range,
         * which missed a line anchored on an annotation and discounted one of two adjacent blocks the line was billed to.
         * Only the scorer reads it, in the process that mapped the request, so it is not serialized, like the line filter.
         */
        @JsonIgnore
        @Builder.Default
        private Set<Integer> deletedCallAnchors = Sets.newHashSet();

        /**
         * The first and last new-file line of every unit nested in this one's body, annotations included, whose changed
         * lines this unit's line counts leave out. The scorer shows a changed line as one only in the unit that counted it
         * as two: told by the bodies alone, a line of a nested unit's annotation was taken from the unit around it. Not
         * serialized, as the anchors above.
         */
        @JsonIgnore
        @Builder.Default
        private List<int[]> nestedRanges = Lists.newArrayList();

        private int linesAdded;
        private int linesDeleted;
        private int totalLinesChanged;
        /** Total physical code lines in this block (signature + body), excluding comments and blank lines. */
        private int nonCommentCodeLines;
        private int commentLines;
        /**
         * Declaration-only physical code lines: signature, parameters, throws and modifiers, everything before `{`.
         * 1 for an abstract / interface method (the signature line). When `{` shares a line with the signature, that
         * line is attributed to the body, not the declaration.
         */
        private int declarationCodeLines;
        /** Body-only physical code lines (`{` ... `}`, excluding comments and blanks); L in the driver score. */
        private int bodyCodeLines;

        private int nonCommentCodeStatements;
        private int directInvocationCount;
        private int effectiveInvocationsChanged;
        private int cyclomaticComplexity;
        private int cognitiveComplexity;
        private int nestingDepth;
        private int parameterCount;
        private int fanOut;
        private long npath;

        /** for MODIFY: the complexity BEFORE the change */
        private Integer previousCyclomaticComplexity;
        private Integer previousCognitiveComplexity;

        private String visibility;
        private boolean isConstructor;
        private boolean isTest;

        @Builder.Default
        private List<CallerInfo> callers = Lists.newArrayList();

        /**
         * How many caller entries were omitted when {@code callers} was capped for the prompt. The caller counts
         * add these back, so they stay exact even though the list is truncated.
         */
        private int omittedCallerCount;
        private int omittedProductionCallerCount;

        /** PMD and SpotBugs diagnostics for this method */
        @Builder.Default
        private List<DiagnosticInfo> diagnostics = Lists.newArrayList();

        /**
         * For MODIFY: coverage of the lines this block changed — post-change JaCoCo per-line status
         * intersected with the diff's added lines. Lets the LLM estimate whether the change improved
         * coverage of the touched code. All zero / empty for NEW and DELETE.
         */
        private int changedLinesCovered;
        private int changedLinesMissed;
        private int changedLinesPartiallyCovered;

        @Builder.Default
        private List<Integer> uncoveredChangedLines = Lists.newArrayList();

        public boolean isNew() {
            return operation == Operation.NEW;
        }
        public boolean isModify() {
            return operation == Operation.MODIFY;
        }
        public boolean isDelete() {
            return operation == Operation.DELETE;
        }
        public int getCallerCount() {
            return CollectionUtils.size(callers) + omittedCallerCount;
        }
        public long getProductionCallerCount() {
            long shown = Objects.nonNull(callers) ? callers.stream().filter(not(CallerInfo::isTestCaller)).count() : 0;
            return shown + omittedProductionCallerCount;
        }
    }

    /** caller information from JDTLS, for blast radius analysis */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CallerInfo {
        private String callerMethod;
        private String file;
        private int line;
        private boolean isTestCaller;
        private String kind;
        private String symbol;
        private boolean isDeprecated;

        /** call sites from this caller to the target method; more than one indicates tighter coupling */
        private int callSiteCount;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class DiagnosticInfo {
        private String tool;
        private String ruleId;
        private String message;
        private String category;
        private DiagnosticSeverity severity;
        private int startLine;
        private int endLine;
        private boolean introducedInCommit;
    }

    public enum DiagnosticSeverity {
        ERROR,
        WARNING,
        INFO,
        NOTE,
        NONE
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CoverageInfo {
        private Double changedLineCoverage;
        private Double addedLineCoverage;
        private Double modifiedLineCoverage;
        private double changedBranchCoverage;

        private double projectLineCoverage;
        private double projectBranchCoverage;

        @Builder.Default
        private Map<String, MethodCoverage> methodCoverages = Maps.newHashMap();
        @Builder.Default
        private List<UncoveredPath> uncoveredPaths = Lists.newArrayList();

        @Data
        @Builder
        @NoArgsConstructor
        @AllArgsConstructor
        public static class MethodCoverage {
            private String methodName;
            private double lineCoverage;
            private double branchCoverage;
            private int coveredLines;
            private int missedLines;
            private int coveredBranches;
            private int missedBranches;
        }

        @Data
        @Builder
        @NoArgsConstructor
        @AllArgsConstructor
        public static class UncoveredPath {
            private String file;
            private String method;
            private int startLine;
            private int endLine;
            private String pathDescription;
            private RiskLevel riskLevel;
        }

        public enum RiskLevel {
            LOW, MEDIUM, HIGH, CRITICAL
        }
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ComplexityMetrics {
        private int totalCyclomaticComplexity;
        private int totalCognitiveComplexity;
        private int maxMethodComplexity;
        private double methodComplexityQuantile;

        /** Positive means the change made the code more complex overall. */
        private int complexityDelta;
        private int newHighComplexityMethods;
        private int modifiedHighComplexityMethods;

        private int complexityThreshold;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class DuplicationInfo {
        private double duplicatedPercentage;
        private int totalDuplicatedLines;
        private int totalDuplicatedTokens;
        private int minimumTokens;

        private Double changedLineCpdPercent;
        private Double addedLineCpdPercent;
        private Double modifiedLineCpdPercent;

        @Builder.Default
        private List<CloneDetail> cloneDetails = Lists.newArrayList();
        @Builder.Default
        private List<CloneFromExisting> clonesFromExisting = Lists.newArrayList();
        @Builder.Default
        private List<NewCloneGroup> newClones = Lists.newArrayList();

        @Data
        @Builder
        @NoArgsConstructor
        @AllArgsConstructor
        public static class CloneDetail {
            private int tokenCount;
            private int lineCount;
            private boolean crossFile;
            private boolean selfDuplication;
            private boolean allTestCode;
            private boolean introducedInCommit;
            @Builder.Default
            private List<CloneLocation> locations = Lists.newArrayList();
        }

        @Data
        @Builder
        @NoArgsConstructor
        @AllArgsConstructor
        public static class CloneLocation {
            private String file;
            private int startLine;
            private int endLine;
            private String methodSignature;
            private String sourceSlice;
            private boolean testCode;
            private boolean introducedInCommit;
            private int linesOverlappingDiff;
        }

        @Data
        @Builder
        @NoArgsConstructor
        @AllArgsConstructor
        public static class CloneFromExisting {
            private String affectedSignature;
            @Builder.Default
            private List<String> sourceSignatures = Lists.newArrayList();
        }

        @Data
        @Builder
        @NoArgsConstructor
        @AllArgsConstructor
        public static class NewCloneGroup {
            @Builder.Default
            private List<String> memberSignatures = Lists.newArrayList();
        }
    }
}
