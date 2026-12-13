package io.codiqo.util;

import static java.util.function.Predicate.not;

import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.SystemUtils;
import org.apache.commons.lang3.math.NumberUtils;
import org.apache.commons.lang3.tuple.Pair;
import org.apache.commons.lang3.tuple.Triple;

import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.primitives.Ints;

import lombok.Value;
import lombok.experimental.UtilityClass;

/**
 * A JDK home as the JDK itself reports it. A configured home is asked for its java.home, java.version,
 * java.specification.version and the other properties that identify it by running its bin/java with
 * -XshowSettings:properties, never read from files under the home and never replaced by the JVM running codiqo.
 * Homebrew's opt/openjdk@25 only links bin/java into libexec/openjdk.jdk/Contents/Home and holds neither the JDK's
 * release file nor its lib directory, so reading the home fails on it; and a home that is no JDK would otherwise pass a
 * check and fail only when something is started on it. The reported java.home is the JDK's real home.
 */
@UtilityClass
public class Jdks {
    private static final String JAVA_HOME = "java.home";
    private static final String JAVA_VERSION = "java.version";
    private static final String JAVA_SPECIFICATION_VERSION = "java.specification.version";

    /**
     * The properties a JDK reports that its installation fixes: what it is, who built it and which release it is. The
     * ones that depend on how its JVM is started (java.class.path, java.library.path, java.io.tmpdir, java.vm.info,
     * which -Xint or -Xshare changes) or on the machine and user it runs for (os.*, user.*) are left out, since the probe's
     * JVM is started neither as nor where the build's is. A JDK need not report all of them (Temurin sets
     * java.vendor.version, most distributions' builds do not), so whoever stands one JDK's identity in for another's
     * removes every one of these first.
     */
    public static final Set<String> IDENTITY = Set.of(
            JAVA_HOME, JAVA_VERSION, "java.version.date", "java.class.version",
            "java.vendor", "java.vendor.url", "java.vendor.url.bug", "java.vendor.version",
            "java.runtime.name", "java.runtime.version",
            "java.vm.name", "java.vm.vendor", "java.vm.version",
            "java.vm.specification.name", "java.vm.specification.vendor", "java.vm.specification.version",
            JAVA_SPECIFICATION_VERSION, "java.specification.name", "java.specification.vendor");

    /**
     * One "    name = value" line of -XshowSettings:properties. A property with several values prints the further ones on
     * lines of their own, indented deeper and without a name, which this does not match.
     */
    private static final Pattern SETTING = Pattern.compile("^ {4}(?<name>[^\\s=]+) = (?<value>.*)$");

    /**
     * The line a JVM prints first when JAVA_TOOL_OPTIONS, JDK_JAVA_OPTIONS or _JAVA_OPTIONS is set, which quotes the
     * variable's value, and with it whatever credential a CI job put there (an APM agent's API key): never quoted.
     */
    private static final Pattern PICKED_UP = Pattern.compile("(?:NOTE: )?Picked up \\w+: .*");
    /**
     * The value an option a JVM quotes carries ("--x=VALUE", "'X=VALUE'"), a quoted one whole ("--x='VALUE'"): Maven's
     * Unix launchers pass the quotes of MAVEN_OPTS on as characters of the value.
     */
    private static final Pattern OPTION_VALUE = Pattern.compile("=(?:'[^']*'?|\"[^\"]*\"?|[^'\\s]*)");

    private static final String SETTINGS_OPTION = "-XshowSettings:properties";
    private static final String VERSION_OPTION = "-version";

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
     * Every JDK this JVM has probed, by the launcher it runs: the real path of bin/java, its size and its modification
     * time. One commit asks for the same home up to four times, the language server's check and the fork's before the
     * commit's run and the host-side model building twice in it, and a probe in the run that timed out on a loaded
     * machine would halt the project although the same JDK had already passed before the run, where a refusal halts
     * nothing. A Gradle daemon outlives its builds, so a home can since have been pointed at another JDK (Homebrew's
     * opt link, SDKMAN's current) or reinstalled in place, which an answer kept by the configured path alone gave as the
     * JDK it named before: the worker would then start on the new JDK after the build, and fail where the check before
     * it was there to refuse. Only answers are kept: a failed probe is asked again.
     */
    private static final Map<Triple<Path, Long, FileTime>, Jdk> PROBED = Maps.newConcurrentMap();

    /** the JDK at javaHome, which the setting named setting configured, as that JDK reports itself */
    public Jdk probe(String setting, File javaHome) throws IOException {
        Path java = launcher(setting, javaHome);
        Path real = java.toRealPath();
        Triple<Path, Long, FileTime> installed = Triple.of(real, Files.size(real), Files.getLastModifiedTime(real));
        Jdk known = PROBED.get(installed);
        if (Objects.nonNull(known)) {
            return known;
        }
        Jdk toReturn = report(setting, javaHome, java);
        PROBED.put(installed, toReturn);
        return toReturn;
    }
    /**
     * The exit value of the JVM at javaHome started with the options and asked for its version, and what it printed on
     * both its streams, or none when it did not finish within the probe's limit.
     */
    public Optional<Pair<Integer, String>> version(String setting, File javaHome, List<String> options) throws IOException {
        List<String> arguments = Lists.newArrayList(options);
        arguments.add(VERSION_OPTION);
        return run(launcher(setting, javaHome), arguments);
    }
    /** what the JDK whose launcher java is reports, refused when it reports no home, version or feature release */
    private Jdk report(String setting, File javaHome, Path java) throws IOException {
        Optional<Pair<Integer, String>> finished = run(java, List.of(SETTINGS_OPTION, VERSION_OPTION));
        if (finished.isEmpty()) {
            throw new IOException(String.format(Locale.ROOT, "%s %s -version did not finish within %s", java, SETTINGS_OPTION, SETTINGS_TIMEOUT));
        }
        Pair<Integer, String> ran = finished.get();
        if (ran.getLeft() != 0) {
            throw new IOException(String.format(Locale.ROOT, "%s %s -version failed (exit %d): %s", java, SETTINGS_OPTION, ran.getLeft(),
                    quotable(ran.getRight().lines().filter(not(PICKED_UP.asMatchPredicate())).collect(Collectors.joining(StringUtils.SPACE)))));
        }

        Map<String, String> settings = Maps.newHashMap();
        ran.getRight().lines()
                .map(SETTING::matcher)
                .filter(Matcher::matches)
                .forEach(line -> settings.putIfAbsent(line.group("name"), line.group("value").strip()));
        String home = settings.get(JAVA_HOME);
        String version = settings.get(JAVA_VERSION);
        Optional<Integer> feature = Optional.ofNullable(Strings.CS.removeStart(settings.get(JAVA_SPECIFICATION_VERSION), LEGACY_VERSION_PREFIX))
                .filter(NumberUtils::isDigits)
                .map(Ints::tryParse);
        if (BooleanUtils.and(new boolean[] { StringUtils.isNotBlank(home), StringUtils.isNotBlank(version), feature.isPresent() })) {
            return new Jdk(new File(home), version, feature.get(), Map.copyOf(Maps.filterKeys(settings, IDENTITY::contains)));
        }
        throw new IOException(String.format(Locale.ROOT,
                "%s %s is not a JDK: %s reported java.home '%s', java.version '%s' and java.specification.version '%s'",
                setting, javaHome.getAbsolutePath(), java, home, version, settings.get(JAVA_SPECIFICATION_VERSION)));
    }
    /** the JDK's launcher, refused when javaHome has none */
    private Path launcher(String setting, File javaHome) throws IOException {
        Path toReturn = javaHome.toPath().resolve("bin").resolve(SystemUtils.IS_OS_WINDOWS ? "java.exe" : "java");
        if (Files.isExecutable(toReturn)) {
            return toReturn;
        }
        throw new IOException(String.format(Locale.ROOT, "%s %s is not a JDK: it has no executable %s", setting, javaHome.getAbsolutePath(), toReturn));
    }
    /**
     * The JVM's exit value and what it printed on both its streams when it ran with the arguments, or none when it did not
     * finish within the probe's limit. The child JVM writes in the platform's native encoding, which this JVM shares, so a
     * home path outside ASCII reads back as it was written.
     */
    private Optional<Pair<Integer, String>> run(Path java, List<String> arguments) throws IOException {
        File output = Files.createTempFile("codiqo-java", ".txt").toFile();
        try {
            List<String> command = Lists.newArrayList(java.toString());
            command.addAll(arguments);
            Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output).start();
            if (process.waitFor(SETTINGS_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                return Optional.of(Pair.of(process.exitValue(), FileUtils.readFileToString(output, Charset.forName(System.getProperty("native.encoding")))));
            }
            process.destroyForcibly();
            return Optional.empty();
        } catch (InterruptedException err) {
            Thread.currentThread().interrupt();
            throw new IOException(err.getMessage(), err);
        } finally {
            FileUtils.deleteQuietly(output);
        }
    }
    /**
     * A JVM's words, shortened, with the value of every option they quote left out: a JVM that refuses an option repeats
     * it whole ("Unrecognized option: --x=VALUE"), and a token or a password given to an agent is passed that way.
     */
    public String quotable(String printed) {
        return StringUtils.abbreviate(StringUtils.normalizeSpace(OPTION_VALUE.matcher(printed).replaceAll(StringUtils.EMPTY)), SETTINGS_FAILURE_PREVIEW);
    }
    /**
     * A JDK's real home, its full java.version, its Java feature release and the properties that identify it, java.home
     * and java.version among them, as the JDK reports them.
     */
    @Value
    public static class Jdk {
        File home;
        String version;
        int feature;
        Map<String, String> identity;
    }
}
