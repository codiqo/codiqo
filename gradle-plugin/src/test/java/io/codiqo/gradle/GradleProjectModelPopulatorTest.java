package io.codiqo.gradle;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import org.apache.commons.lang3.ArrayUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.event.Level;

import com.google.common.collect.Lists;

import io.codiqo.api.ModuleSet;
import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.Log;
import io.codiqo.submit.SubmissionContext;

class GradleProjectModelPopulatorTest {
    private static final String SECRET = "glcbt-secret";

    @TempDir
    Path tempDir;

    /** a remote URL that cannot be parsed is not cleaned by the parse, so the log line cleans it itself */
    @Test
    void aRemoteUrlThatCannotBeParsedIsLoggedWithoutItsCredentials() {
        RunArgs args = new RunArgs();
        args.setRemoteUrls(Set.of("https://ci-token:" + SECRET + "@git.example.com/%zz"));
        RecordingLog log = new RecordingLog();

        SubmissionContext ctx = SubmissionContext.create(args, ModuleSet.of(), null, null, tempDir, null, "demo:app", "app", null, List.of());
        new GradleProjectModelPopulator(log).accept(ctx);

        assertTrue(log.messages.stream().anyMatch(message -> message.contains("https://git.example.com/%zz")), log.messages.toString());
        assertFalse(log.messages.stream().anyMatch(message -> message.contains(SECRET)), log.messages.toString());
        assertTrue(ctx.getProjectModel().getRepositoryUrls().isEmpty());
    }

    private static final class RecordingLog implements Log {
        private final List<String> messages = Lists.newArrayList();

        @Override
        public boolean isLoggable(Level level) {
            return true;
        }
        @Override
        public void logEx(Level level, String message, Object[] formatArgs, Throwable error) {
            messages.add(ArrayUtils.isEmpty(formatArgs) ? message : String.format(message, formatArgs));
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
