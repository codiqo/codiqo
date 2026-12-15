package io.codiqo.maven.timemachine;

import java.io.File;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.Objects;
import java.util.Optional;

import lombok.experimental.UtilityClass;

@UtilityClass
public class TimeMachineConfig {
    public static final String PROP_COMMIT_TIMESTAMP = "codiqo.commit.timestamp";
    public static final String PROP_HTTP_TIMEOUT_SECONDS = "codiqo.timemachine.httpTimeoutSeconds";
    public static final String PROP_MAX_STALENESS = "codiqo.timemachine.maxStaleness";
    public static final String PROP_FORWARD_WINDOW = "codiqo.timemachine.forwardWindow";
    public static final String PROP_TARGET_OFFSET = "codiqo.timemachine.targetOffset";
    public static final String PROP_META_DIR = "codiqo.timemachine.metaDir";
    /**
     * Set by the build that falls back to the latest snapshots once the commit's own could not be built: its snapshots
     * resolve as Maven resolves them, to their latest deploy, while everything else the time machine pins keeps the
     * commit's timestamp, so a build plugin the POM names without a version still resolves to the newest release
     * published by the commit (TimeMachinePluginVersionResolver). Releases are never taken down, so only the snapshots
     * have to be given up.
     */
    public static final String PROP_LATEST_SNAPSHOTS = "codiqo.timemachine.latestSnapshots";

    private static final int DEFAULT_HTTP_TIMEOUT_SECONDS = 30;
    private static final String DEFAULT_MAX_STALENESS = "P90D";
    private static final String DEFAULT_FORWARD_WINDOW = "P1D";

    public static Optional<Instant> targetTimestamp() {
        String raw = System.getProperty(PROP_COMMIT_TIMESTAMP);
        if (isBlank(raw)) {
            return Optional.empty();
        }
        return Optional.of(Instant.from(DateTimeFormatter.ISO_INSTANT.parse(raw.trim())));
    }
    public static boolean latestSnapshots() {
        return Boolean.parseBoolean(System.getProperty(PROP_LATEST_SNAPSHOTS));
    }
    public static Optional<File> metaDir() {
        String raw = System.getProperty(PROP_META_DIR);
        if (isBlank(raw)) {
            return Optional.empty();
        }
        return Optional.of(new File(raw.trim()));
    }
    public static int httpTimeoutSeconds() {
        String raw = System.getProperty(PROP_HTTP_TIMEOUT_SECONDS);
        if (isBlank(raw)) {
            return DEFAULT_HTTP_TIMEOUT_SECONDS;
        }
        return Integer.parseInt(raw.trim());
    }
    public static Duration maxStaleness() {
        String raw = System.getProperty(PROP_MAX_STALENESS);
        if (isBlank(raw)) {
            raw = DEFAULT_MAX_STALENESS;
        }
        return Duration.parse(raw);
    }
    public static Duration forwardWindow() {
        String raw = System.getProperty(PROP_FORWARD_WINDOW);
        if (isBlank(raw)) {
            raw = DEFAULT_FORWARD_WINDOW;
        }
        return Duration.parse(raw);
    }
    public static Duration targetOffset() {
        String raw = System.getProperty(PROP_TARGET_OFFSET);
        if (isBlank(raw)) {
            return Duration.ZERO;
        }
        return Duration.parse(raw.trim());
    }
    private static boolean isBlank(String s) {
        return Objects.isNull(s) || s.isBlank();
    }
}
