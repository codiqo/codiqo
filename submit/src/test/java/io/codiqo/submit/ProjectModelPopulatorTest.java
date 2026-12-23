package io.codiqo.submit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.apache.commons.lang3.ArrayUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.event.Level;

import com.google.common.collect.Lists;

import io.codiqo.api.JvmProjectSpec;
import io.codiqo.api.ModuleSet;
import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.Log;
import io.codiqo.client.model.DependencyModel;
import io.codiqo.client.model.ModuleDependencyUsageModel;
import io.codiqo.client.model.ModuleModel;
import io.codiqo.submit.ModuleDependencies.ModuleDependency;

class ProjectModelPopulatorTest {
    private static final String SECRET = "glcbt-secret";
    private static final String GUAVA = "com.google.guava:guava:jar:33.0";

    @TempDir
    Path workTree;

    @Test
    void aModuleIsSentWithItsRootsItsParentAndTheDependenciesItsBuildToolResolved() {
        RunArgs args = new RunArgs();
        args.setDefaultBranch("main");
        args.setRemoteUrls(Set.of("https://git.example.com/app.git"));
        JvmProjectSpec module = module();
        DependencyModel guava = new DependencyModel();
        ModuleDependencyUsageModel usage = new ModuleDependencyUsageModel();
        usage.setId(GUAVA);

        SubmissionContext ctx = context(args, ModuleSet.of(module), new RecordingLog());
        new ProjectModelPopulator(asked -> {
            assertSame(module, asked);
            return List.of(new ModuleDependency(guava, usage));
        }).accept(ctx);

        assertSame(ctx.getProjectModel(), ctx.getSubmissionModel().getProject());
        assertEquals("main", ctx.getProjectModel().getDefaultBranch());
        assertEquals(1, ctx.getProjectModel().getRepositoryUrls().size());

        ModuleModel sent = ctx.getProjectModel().getModules().iterator().next();
        assertEquals("ledger", sent.getBaseDirectory());
        assertEquals(List.of(Path.of("src", "main", "java").toString()), sent.getSourceRoots());
        assertEquals(List.of(Path.of("src", "test", "java").toString()), sent.getTestSourceRoots());
        assertEquals("com.example:parent", sent.getMavenInfo().getParent());
        assertEquals(List.of(GUAVA), sent.getDependencies());
        assertEquals(List.of(usage), sent.getDependencyUsages());
        assertSame(guava, ctx.getDependencyRegistryModel().getArtifacts().get(GUAVA));
    }
    /** a remote URL that cannot be parsed is not cleaned by the parse, so the log line cleans it itself, and the run goes on */
    @Test
    void aRemoteUrlThatCannotBeParsedIsAWarningWithoutItsCredentials() {
        RunArgs args = new RunArgs();
        args.setRemoteUrls(Set.of("https://ci-token:" + SECRET + "@git.example.com/%zz"));
        RecordingLog log = new RecordingLog();

        SubmissionContext ctx = context(args, ModuleSet.of(), log);
        new ProjectModelPopulator(_ -> List.of()).accept(ctx);

        assertEquals(1, log.warnings.size());
        assertTrue(log.warnings.iterator().next().contains("https://git.example.com/%zz"), log.warnings.toString());
        assertFalse(log.warnings.iterator().next().contains(SECRET), log.warnings.toString());
        assertTrue(ctx.getProjectModel().getRepositoryUrls().isEmpty());
    }
    private JvmProjectSpec module() {
        Path directory = workTree.resolve("ledger");
        JvmProjectSpec toReturn = mock(JvmProjectSpec.class);
        when(toReturn.getId()).thenReturn("com.example:ledger:1.0");
        when(toReturn.getBaseDirectory()).thenReturn(directory.toFile());
        when(toReturn.getCompileSourceRoots()).thenReturn(List.of(directory.resolve(Path.of("src", "main", "java")).toFile()));
        when(toReturn.getTestCompileSourceRoots()).thenReturn(List.of(directory.resolve(Path.of("src", "test", "java")).toFile()));
        when(toReturn.parent()).thenReturn(Optional.of("com.example:parent"));
        return toReturn;
    }
    private SubmissionContext context(RunArgs args, ModuleSet modules, Log log) {
        return SubmissionContext.create(args, modules, null, null, workTree, _ -> log, "demo:app", "app", null, List.of());
    }

    private static final class RecordingLog implements Log {
        private final List<String> warnings = Lists.newArrayList();

        @Override
        public boolean isLoggable(Level level) {
            return true;
        }
        @Override
        public void logEx(Level level, String message, Object[] formatArgs, Throwable error) {
            if (level == Level.WARN) {
                warnings.add(ArrayUtils.isEmpty(formatArgs) ? message : String.format(message, formatArgs));
            }
        }
        @Override
        public void log(Level level, String message, Object... formatArgs) {
            logEx(level, message, formatArgs, null);
        }
        @Override
        public int numErrors() {
            return 0;
        }
    }
}
