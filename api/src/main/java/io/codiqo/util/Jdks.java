package io.codiqo.util;

import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.SystemUtils;
import org.apache.commons.lang3.math.NumberUtils;
import org.apache.commons.lang3.tuple.ImmutableTriple;

import com.google.common.collect.Maps;

import lombok.experimental.UtilityClass;

/**
 * A JDK home as the JDK itself reports it. A configured home is asked for its java.home, java.version and
 * java.specification.version by running its bin/java with -XshowSettings:properties, never read from files under the
 * home and never replaced by the JVM running codiqo. Homebrew's opt/openjdk@25 only links bin/java into
 * libexec/openjdk.jdk/Contents/Home and holds neither the JDK's release file nor its lib directory, so reading the home
 * fails on it; and a home that is no JDK would otherwise pass a check and fail only when something is started on it.
 * The reported java.home is the JDK's real home.
 */
@UtilityClass
public class Jdks {
    private static final String JAVA_HOME = "java.home";
    private static final String JAVA_VERSION = "java.version";
    private static final String JAVA_SPECIFICATION_VERSION = "java.specification.version";

    /** one "    name = value" line of -XshowSettings:properties, for the three settings the probe reads */
    private static final Pattern SETTING = Pattern.compile("^\\s+(java\\.home|java\\.version|java\\.specification\\.version) = (.+)$");

    /** the specification version a JDK before 9 reports, which puts "1." in front of its feature release ("1.8") */
    private static final String LEGACY_VERSION_PREFIX = "1.";

    /**
     * A JVM that only prints its settings exits in about a tenth of a second; the limit is there for a JDK that hangs
     * as it starts (a broken install, a blocked file system), which would otherwise hold the run with nothing logged.
     */
    private static final Duration SETTINGS_TIMEOUT = Duration.ofSeconds(30);

    /** how much of a JVM's output a failure quotes: its own error comes first, and the rest is its usage text */
    private static final int SETTINGS_FAILURE_PREVIEW = 500;

    /**
     * Every JDK this JVM has probed, by the home it was named by. One commit asks for the same home up to four times,
     * the language server's check and the fork's before the commit's run and the host-side model building twice in it,
     * and a probe in the run that timed out on a loaded machine would halt the project although the same JDK had
     * already passed before the run, where a refusal halts nothing. Only answers are kept: a failed probe is asked again.
     */
    private static final Map<File, Jdk> PROBED = Maps.newConcurrentMap();

    /** the JDK at javaHome, which the setting named setting configured, as that JDK reports itself */
    public Jdk probe(String setting, File javaHome) throws IOException {
        File key = javaHome.getAbsoluteFile();
        Jdk known = PROBED.get(key);
        if (Objects.nonNull(known)) {
            return known;
        }
        Jdk toReturn = probeOnce(setting, javaHome);
        PROBED.put(key, toReturn);
        return toReturn;
    }
    private Jdk probeOnce(String setting, File javaHome) throws IOException {
        Path java = javaHome.toPath().resolve("bin").resolve(SystemUtils.IS_OS_WINDOWS ? "java.exe" : "java");
        if (Files.isExecutable(java)) {
            Map<String, String> settings = settings(java);
            String home = settings.get(JAVA_HOME);
            String version = settings.get(JAVA_VERSION);
            String release = Strings.CS.removeStart(settings.get(JAVA_SPECIFICATION_VERSION), LEGACY_VERSION_PREFIX);
            if (BooleanUtils.and(new boolean[] { StringUtils.isNotBlank(home), StringUtils.isNotBlank(version), NumberUtils.isDigits(release) })) {
                return new Jdk(new File(home), version, Integer.parseInt(release));
            }
            throw new IOException(String.format(Locale.ROOT,
                    "%s %s is not a JDK: %s reported java.home '%s', java.version '%s' and java.specification.version '%s'",
                    setting, javaHome.getAbsolutePath(), java, home, version, settings.get(JAVA_SPECIFICATION_VERSION)));
        }
        throw new IOException(String.format(Locale.ROOT, "%s %s is not a JDK: it has no executable %s", setting, javaHome.getAbsolutePath(), java));
    }
    /**
     * The settings -XshowSettings:properties prints to the error stream. The child JVM writes them in the platform's
     * native encoding, which this JVM shares, so a home path outside ASCII reads back as it was written.
     */
    private Map<String, String> settings(Path java) throws IOException {
        File output = Files.createTempFile("codiqo-java-settings", ".txt").toFile();
        try {
            Process process = new ProcessBuilder(java.toString(), "-XshowSettings:properties", "-version").redirectErrorStream(true).redirectOutput(output).start();
            if (process.waitFor(SETTINGS_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                String printed = FileUtils.readFileToString(output, Charset.forName(System.getProperty("native.encoding")));
                if (process.exitValue() == 0) {
                    Map<String, String> toReturn = Maps.newHashMap();
                    printed.lines().map(SETTING::matcher).filter(Matcher::matches).forEach(setting -> toReturn.putIfAbsent(setting.group(1), setting.group(2).strip()));
                    return toReturn;
                }
                throw new IOException(String.format(Locale.ROOT, "%s -XshowSettings:properties -version failed (exit %d): %s",
                        java, process.exitValue(), StringUtils.abbreviate(StringUtils.normalizeSpace(printed), SETTINGS_FAILURE_PREVIEW)));
            }
            process.destroyForcibly();
            throw new IOException(String.format(Locale.ROOT, "%s -XshowSettings:properties -version did not finish within %s", java, SETTINGS_TIMEOUT));
        } catch (InterruptedException err) {
            Thread.currentThread().interrupt();
            throw new IOException(err.getMessage(), err);
        } finally {
            FileUtils.deleteQuietly(output);
        }
    }
    /** a JDK's real home, its full java.version and its Java feature release, as the JDK reports them */
    public static final class Jdk extends ImmutableTriple<File, String, Integer> {
        public Jdk(File home, String version, int feature) {
            super(home, version, feature);
        }
        public File getHome() {
            return getLeft();
        }
        public String getVersion() {
            return getMiddle();
        }
        public int getFeature() {
            return getRight();
        }
    }
}
