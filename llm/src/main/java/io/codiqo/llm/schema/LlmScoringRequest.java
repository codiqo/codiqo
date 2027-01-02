package io.codiqo.llm.schema;

import static java.util.function.Predicate.not;

import java.util.List;
import java.util.Objects;
import java.util.Set;

import com.google.common.collect.Lists;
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
    private ChangeSummary changeSummary;
    @Builder.Default
    private List<FileChange> fileChanges = Lists.newArrayList();
    @Builder.Default
    private List<CodeBlockChange> codeBlockChanges = Lists.newArrayList();
    private CoverageInfo coverage;
    private DuplicationInfo duplication;
    /**
     * Whether the submission is the diff-only one of a commit whose build failed, which carries no coverage, static
     * analysis, duplication or code units.
     */
    private boolean buildFailed;

    @Builder.Default
    private DriverScaler methodScalerProd = DriverScaler.EMPTY;
    @Builder.Default
    private DriverScaler methodScalerTest = DriverScaler.EMPTY;
    @Builder.Default
    private DriverScaler constructorScalerProd = DriverScaler.EMPTY;
    @Builder.Default
    private DriverScaler constructorScalerTest = DriverScaler.EMPTY;
    /**
     * The project's own size: its totals, and the unit of each kind at the configured quantile
     * ({@code RunArgs.statsQuantile}), which the global cap and the deletion ceiling are measured in. Zero where the
     * submission carries no project metrics, and a cap whose quantiles are all zero does not apply.
     */
    private long projectTotalStatements;
    private int projectTotalMethods;
    private int methodCapQuantileProd;
    private int methodCapQuantileTest;
    private int constructorCapQuantileProd;
    private int constructorCapQuantileTest;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ChangeSummary {
        private int totalFilesChanged;
        private int totalLinesChanged;

        private int codeBlocksAdded;
        private int codeBlocksModified;
        private int classesAdded;
        private int classesModified;

        private int testLinesChanged;
        private int testCodeBlocksAdded;
        private int testCodeBlocksModified;
        private int testClassesAdded;
        private int testClassesModified;
        private int testFilesChanged;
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

        @Builder.Default
        private IneffectiveLineFilter lineFilter = IneffectiveLineFilter.NONE;

        /** the diff as {@code lineFilter} reads it; handed in by whoever read it already, else read when first asked for */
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
        private String name;
        private String signature;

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
         */
        @Builder.Default
        private Set<Integer> deletedCallAnchors = Sets.newHashSet();

        /**
         * The first and last new-file line of every unit nested in this one's body, annotations included, whose changed
         * lines this unit's line counts leave out. The scorer shows a changed line as one only in the unit that counted it
         * as two: told by the bodies alone, a line of a nested unit's annotation was taken from the unit around it.
         */
        @Builder.Default
        private List<int[]> nestedRanges = Lists.newArrayList();

        private int totalLinesChanged;
        /** Total physical code lines in this block (signature + body), excluding comments and blank lines. */
        private int nonCommentCodeLines;
        private int commentLines;
        /** Body-only physical code lines (`{` ... `}`, excluding comments and blanks); L in the driver score. */
        private int bodyCodeLines;

        private int nonCommentCodeStatements;
        private int directInvocationCount;
        private int effectiveInvocationsChanged;

        private boolean isConstructor;
        private boolean isTest;

        /** PMD and SpotBugs diagnostics for this method */
        @Builder.Default
        private List<DiagnosticInfo> diagnostics = Lists.newArrayList();

        public boolean isNew() {
            return operation == Operation.NEW;
        }
        public boolean isModify() {
            return operation == Operation.MODIFY;
        }
        public boolean isDelete() {
            return operation == Operation.DELETE;
        }
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class DiagnosticInfo {
        private String tool;
        private String ruleId;
        private String message;
        private DiagnosticSeverity severity;
        private int startLine;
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
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class DuplicationInfo {
        @Builder.Default
        private List<CloneDetail> cloneDetails = Lists.newArrayList();

        @Data
        @Builder
        @NoArgsConstructor
        @AllArgsConstructor
        public static class CloneDetail {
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
            private boolean testCode;
            private boolean introducedInCommit;
        }
    }
}
