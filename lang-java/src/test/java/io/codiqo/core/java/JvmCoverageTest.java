package io.codiqo.core.java;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import javax.tools.ToolProvider;

import org.eclipse.jgit.lib.Repository;
import org.jacoco.core.data.ExecutionDataStore;
import org.jacoco.core.data.ExecutionDataWriter;
import org.jacoco.core.data.SessionInfoStore;
import org.jacoco.core.instr.Instrumenter;
import org.jacoco.core.runtime.LoggerRuntime;
import org.jacoco.core.runtime.RuntimeData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.common.collect.ArrayListMultimap;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.Multimap;

import io.codiqo.api.IndexingSummary;
import io.codiqo.api.JvmProjectSpec;
import io.codiqo.api.ModuleSet;
import io.codiqo.api.ProjectSpec;
import io.codiqo.api.RunArgs;
import io.codiqo.api.SourceDates;
import io.codiqo.api.code.CodeBlockInfo;
import io.codiqo.api.coverage.CoverageExclusionReason;
import io.codiqo.api.coverage.ExcludedCoverageClass;
import io.codiqo.api.coverage.LineCoverage;
import io.codiqo.api.diff.CommitAnalysis;
import io.codiqo.api.diff.FileAnalysis;
import io.codiqo.api.logging.Log;
import io.codiqo.lang.config.FileKinds;
import io.codiqo.lang.spec.JavaCodeBlockInfo;

/** The whole capture over modules compiled here, whose execution data JaCoCo's own instrumentation recorded. */
class JvmCoverageTest {
    private static final int RUN_LINE = 4;
    private static final int IDLE_LINE = 7;
    private static final Instant TESTED = Instant.parse("2026-01-01T00:00:00Z");
    private static final Date BEFORE = Date.from(TESTED.minus(Duration.ofHours(1)));
    private static final Date AFTER = Date.from(TESTED.plus(Duration.ofHours(1)));

    @TempDir
    Path workTree;

    private final RunArgs args = new RunArgs();
    private final SourceDates dates = new SourceDates();
    private final List<ProjectSpec> modules = Lists.newArrayList();
    private final List<FileAnalysis> changed = Lists.newArrayList();
    private final Map<File, Map<Integer, LineCoverage.Status>> lines = Maps.newHashMap();
    private final Multimap<File, CodeBlockInfo> blocks = ArrayListMultimap.create();
    private final List<ExcludedCoverageClass> excluded = Lists.newArrayList();

    @BeforeEach
    void openWorkTree() {
        Repository git = mock(Repository.class);
        when(git.getWorkTree()).thenReturn(workTree.toFile());
        args.setGit(git);
    }
    @Test
    void aModulesOwnTestsCoverItsFilesAndUnits() throws Exception {
        File source = module("app", "Sample", BEFORE, Optional.of(exec("app", "Sample")));
        JavaCodeBlockInfo unit = mock(JavaCodeBlockInfo.class, RETURNS_DEEP_STUBS);
        when(unit.getLocation().getStartLine()).thenReturn(RUN_LINE);
        when(unit.getLocation().getEndLine()).thenReturn(RUN_LINE);
        Map<Integer, LineCoverage.Status> unitLines = Maps.newHashMap();
        doAnswer(call -> unitLines.put(call.getArgument(0), call.<LineCoverage> getArgument(1).getStatus())).when(unit).lineCoverage(anyInt(), any());
        blocks.put(source, unit);

        capture();

        assertEquals(LineCoverage.Status.COVERED, lines.get(source).get(RUN_LINE));
        assertEquals(LineCoverage.Status.MISSED, lines.get(source).get(IDLE_LINE));
        assertEquals(Map.of(RUN_LINE, LineCoverage.Status.COVERED), unitLines);
    }
    @Test
    void coverageOlderThanItsModulesSourcesFailsTheRun() throws Exception {
        module("app", "Sample", AFTER, Optional.of(exec("app", "Sample")));

        IOException err = assertThrows(IOException.class, this::capture);

        assertTrue(err.getMessage().contains("may be stale"), err.getMessage());
    }
    @Test
    void aModuleOnlyAnotherModulesTestsRanIsCoveredByThem() throws Exception {
        File library = module("library", "Library", BEFORE, Optional.empty());
        module("tests", "Sample", BEFORE, Optional.of(exec("tests", "Sample", "library", "Library")));

        capture();

        assertEquals(LineCoverage.Status.COVERED, lines.get(library).get(RUN_LINE));
    }
    @Test
    void anotherModulesStaleCoverageLeavesTheModuleOutAndTheRunGoesOn() throws Exception {
        File library = module("library", "Library", AFTER, Optional.empty());
        File tests = module("tests", "Sample", BEFORE, Optional.of(exec("tests", "Sample", "library", "Library")));

        capture();

        assertEquals(Map.of(), lines.get(library));
        assertEquals(LineCoverage.Status.COVERED, lines.get(tests).get(RUN_LINE));
    }
    @Test
    void aModuleNoTestLoadedHasNoCoverageRatherThanNone() throws Exception {
        File library = module("library", "Library", BEFORE, Optional.empty());
        module("tests", "Sample", BEFORE, Optional.of(exec("tests", "Sample")));

        capture();

        assertEquals(Map.of(), lines.get(library));
    }
    /** the execution data names the class under the id of another body, so no copy of the name can be trusted */
    @Test
    void aNameWithTwoBodiesIsDroppedAndReported() throws Exception {
        File exec = exec("app", "Sample");
        File source = module("app", "Sample", BEFORE, Optional.of(exec));
        compile("app", "Sample", "int added = 1;");

        capture();

        assertEquals(Map.of(), lines.get(source));
        assertEquals(List.of(new ExcludedCoverageClass("p.Sample", CoverageExclusionReason.DUPLICATE_FULLY_QUALIFIED_NAME)), excluded);
    }
    @Test
    void anExcludedPathGetsNoCoverage() throws Exception {
        File source = module("app", "Sample", BEFORE, Optional.of(exec("app", "Sample")));
        args.setExcludePaths("app/src/**");

        capture();

        assertEquals(Map.of(), lines.get(source));
    }
    @Test
    void aModuleWhoseTestsRanWithoutCoverageFailsTheRun() throws Exception {
        module("app", "Sample", BEFORE, Optional.empty());
        File reports = Files.createDirectories(workTree.resolve("app/reports")).toFile();
        Files.createFile(reports.toPath().resolve("TEST-p.SampleTest.xml"));
        when(((JvmProjectSpec) modules.iterator().next()).getTestReportDirectories()).thenReturn(List.of(reports));
        args.setFailOnUninstrumentedModule(true);

        IOException err = assertThrows(IOException.class, this::capture);

        assertTrue(err.getMessage().contains("module(s) with tests: app"), err.getMessage());
    }
    private void capture() throws IOException {
        CommitAnalysis analysis = mock(CommitAnalysis.class);
        when(analysis.iterator()).thenAnswer(_ -> changed.iterator());
        when(analysis.locations()).thenReturn(lines.keySet());
        when(analysis.excludedCoverageClasses()).thenReturn(excluded);

        IndexingSummary summary = IndexingSummary.builder().modules(ModuleSet.of(modules.toArray(ProjectSpec[]::new))).blocks(blocks).sourceDates(dates).build();
        new JvmCoverage(mock(Log.class), args).capture(summary, analysis);
    }
    /** a module of one compiled class, whose source the commit changed */
    private File module(String name, String className, Date sourceDate, Optional<File> coverage) throws IOException {
        File toReturn = compile(name, className, "").toFile();
        JvmProjectSpec module = mock(JvmProjectSpec.class);
        when(module.getName()).thenReturn(name);
        when(module.getOutputDirectory()).thenReturn(classes(name).toFile());
        when(module.getCompileSourceRoots()).thenReturn(List.of(workTree.resolve(name).resolve("src").toFile()));
        when(module.coverage()).thenReturn(coverage);
        modules.add(module);
        dates.add(module, false, sourceDate);

        Map<Integer, LineCoverage.Status> fileLines = Maps.newHashMap();
        lines.put(toReturn, fileLines);
        FileAnalysis file = mock(FileAnalysis.class);
        when(file.getFile()).thenReturn(toReturn);
        when(file.isExtension(FileKinds.JAVA)).thenReturn(true);
        doAnswer(call -> fileLines.put(call.getArgument(0), call.<LineCoverage> getArgument(1).getStatus())).when(file).lineCoverage(anyInt(), any());
        changed.add(file);
        return toReturn;
    }
    private Path compile(String module, String className, String extra) throws IOException {
        Path toReturn = workTree.resolve(module).resolve("src/p").resolve(className + ".java");
        Files.createDirectories(toReturn.getParent());
        Files.createDirectories(classes(module));
        Files.writeString(toReturn, """
                package p;
                public class %s implements Runnable {
                    public void run() {
                        System.nanoTime();
                    }
                    public void idle() {
                        System.nanoTime();
                    }
                    %s
                }
                """.formatted(className, extra));
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-g", "-proc:none", "-d", classes(module).toString(), toReturn.toString()));
        return toReturn;
    }
    private Path classes(String module) {
        return workTree.resolve(module).resolve("classes");
    }
    /** the execution data of a test JVM that ran {@code run()} of each class, given as module and class name in turn */
    private File exec(String... moduleAndClass) throws Exception {
        LoggerRuntime runtime = new LoggerRuntime();
        RuntimeData data = new RuntimeData();
        runtime.startup(data);
        for (int i = 0; i < moduleAndClass.length; i += 2) {
            compile(moduleAndClass[i], moduleAndClass[i + 1], "");
            String name = "p." + moduleAndClass[i + 1];
            byte[] bytes = new Instrumenter(runtime).instrument(Files.readAllBytes(classes(moduleAndClass[i]).resolve("p").resolve(moduleAndClass[i + 1] + ".class")), name);
            Class<?> loaded = new ClassLoader(getClass().getClassLoader()) {
                @Override
                protected Class<?> findClass(String wanted) {
                    return defineClass(wanted, bytes, 0, bytes.length);
                }
            }.loadClass(name);
            ((Runnable) loaded.getDeclaredConstructor().newInstance()).run();
        }

        ExecutionDataStore store = new ExecutionDataStore();
        data.collect(store, new SessionInfoStore(), false);
        runtime.shutdown();

        Path toReturn = Files.createDirectories(workTree.resolve(moduleAndClass[0])).resolve("jacoco.exec");
        try (OutputStream out = Files.newOutputStream(toReturn)) {
            store.accept(new ExecutionDataWriter(out));
        }
        Files.setLastModifiedTime(toReturn, FileTime.from(TESTED));
        return toReturn.toFile();
    }
}
