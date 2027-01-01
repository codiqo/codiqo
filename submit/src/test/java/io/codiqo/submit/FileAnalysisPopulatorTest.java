package io.codiqo.submit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.File;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import org.apache.commons.lang3.StringUtils;
import org.eclipse.jgit.diff.DiffEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import com.google.common.base.Joiner;

import io.codiqo.api.ProjectSpec;
import io.codiqo.api.code.CompilerFinding;
import io.codiqo.api.code.UnitKind;
import io.codiqo.api.coverage.LineCoverage;
import io.codiqo.api.diff.CommitAnalysis;
import io.codiqo.api.diff.FileAnalysis;
import io.codiqo.client.model.AnalysisSubmissionModel;
import io.codiqo.client.model.CodeUnitModel;
import io.codiqo.client.model.DiagnosticModel;
import io.codiqo.client.model.FileChangeModel;
import io.codiqo.client.model.LocationModel;
import io.codiqo.client.model.SymbolKindModel;
import io.codiqo.core.diff.GitFileAnalysis;

class FileAnalysisPopulatorTest {
    /** lines 3 and 4 of the new file are added, line 6 is context */
    private static final String DIFF = """
            --- a/core/Service.java
            +++ b/core/Service.java
            @@ -1,5 +1,7 @@
             class Service {
                 void run() {
            +        String.format("total", count, limit);
            +        Runnable later = () -> System.out.printf("done", count);
                     work();
                     int unused = 0;
                 }
            """;

    @Test
    void mapsUnitKindsToTheirSchemaCounterparts() {
        assertEquals(SymbolKindModel.ENUM_MEMBER, FileAnalysisPopulator.symbolKind(UnitKind.ENUM_MEMBER));
        assertEquals(SymbolKindModel.METHOD, FileAnalysisPopulator.symbolKind(UnitKind.METHOD));
        assertEquals(SymbolKindModel.CONSTRUCTOR, FileAnalysisPopulator.symbolKind(UnitKind.CONSTRUCTOR));
        assertEquals(SymbolKindModel.FIELD, FileAnalysisPopulator.symbolKind(UnitKind.FIELD));
        assertEquals(SymbolKindModel.propertyClass, FileAnalysisPopulator.symbolKind(UnitKind.CLASS));
    }
    @ParameterizedTest
    @EnumSource(UnitKind.class)
    void mapsEveryUnitKind(UnitKind kind) {
        assertNotNull(FileAnalysisPopulator.symbolKind(kind), "unmapped unit kind: " + kind);
    }
    /**
     * A compiler finding on an added line goes to the innermost added or changed unit holding it, as a warning of its
     * tool; one on a line the commit did not write, and one outside every unit, are not the commit's.
     */
    @Test
    void attachesCompilerFindingsOnAddedLinesToTheInnermostUnit() {
        CodeUnitModel run = unit(CodeUnitModel.OperationEnum.MODIFY, 2, 7);
        CodeUnitModel lambda = unit(CodeUnitModel.OperationEnum.NEW, 4, 4);
        CodeUnitModel removed = unit(CodeUnitModel.OperationEnum.DELETE, 3, 3);
        FileChangeModel file = new FileChangeModel().path("core/Service.java").diff(DIFF).codeUnits(List.of(removed, run, lambda));

        FileAnalysisPopulator.attachCompilerFindings(file, List.of(
                finding("FormatString", 3),
                finding("FormatString", 4),
                finding("UnusedVariable", 6),
                finding("MissingOverride", 9)));

        assertEquals(List.of("FormatString@3"), describe(run));
        assertEquals(List.of("FormatString@4"), describe(lambda));
        assertTrue(removed.getDiagnostics().isEmpty(), "a deleted unit has no new lines to hold a finding");

        DiagnosticModel diagnostic = run.getDiagnostics().getFirst();
        assertEquals(DiagnosticModel.ToolEnum.ERRORPRONE, diagnostic.getTool());
        assertEquals(DiagnosticModel.SeverityEnum.WARNING, diagnostic.getSeverity());
        assertEquals("core/Service.java", diagnostic.getFilePath());
        assertEquals("flagged", diagnostic.getMessage());
    }
    /**
     * The tests run the one line the author wrote. The generated file beside it, which no test runs, is not the author's
     * work: counted, it would turn the bonus for a tested change into a penalty.
     */
    @Test
    void aGeneratedFileIsLeftOutOfTheCoverageOfChangedLines() {
        ProjectSpec module = mock(ProjectSpec.class);
        when(module.getId()).thenReturn("shop");
        when(module.coverageTool()).thenReturn("istanbul");
        List<FileAnalysis> files = List.of(
                newFile(module, "src/price.ts", LineCoverage.Status.COVERED, "export const price = net * tax"),
                newFile(module, "src/client.ts", LineCoverage.Status.MISSED, "// @generated", "export const client = create()"));
        CommitAnalysis commit = mock(CommitAnalysis.class);
        when(commit.iterator()).thenReturn(files.iterator());
        SubmissionContext ctx = SubmissionContext.builder().analysis(commit).workTree(Path.of(".")).submissionModel(new AnalysisSubmissionModel()).build();

        new FileAnalysisPopulator().accept(ctx);

        assertEquals(1, ctx.trackerFor("shop").changedCoveredLines().intValue());
        assertEquals(1, ctx.trackerFor("shop").changedExecutableLines().intValue());
    }
    /** a new file, with what the tests did with its last line */
    private static FileAnalysis newFile(ProjectSpec module, String path, LineCoverage.Status status, String... lines) {
        GitFileAnalysis toReturn = new GitFileAnalysis();
        toReturn.setFile(new File(path));
        toReturn.setNewPath(path);
        toReturn.setChangeType(DiffEntry.ChangeType.ADD);
        toReturn.setContentAfter(Joiner.on(StringUtils.LF).join(lines));
        toReturn.setDiffText("--- /dev/null\n+++ b/" + path + "\n@@ -0,0 +1," + lines.length + " @@\n"
                + Arrays.stream(lines).map(line -> "+" + line).collect(Collectors.joining(StringUtils.LF)));
        toReturn.accept(module);
        toReturn.lineCoverage(lines.length, new LineCoverage(status, 1, 0, 0));
        return toReturn;
    }
    private static CodeUnitModel unit(CodeUnitModel.OperationEnum operation, int start, int end) {
        return new CodeUnitModel().operation(operation).location(new LocationModel().startLine(start).endLine(end));
    }
    private static CompilerFinding finding(String rule, int line) {
        return new CompilerFinding("errorprone", rule, "core/Service.java", line, "flagged");
    }
    private static List<String> describe(CodeUnitModel unit) {
        return unit.getDiagnostics().stream().map(diagnostic -> diagnostic.getRuleId() + "@" + diagnostic.getLocation().getStartLine()).toList();
    }
}
