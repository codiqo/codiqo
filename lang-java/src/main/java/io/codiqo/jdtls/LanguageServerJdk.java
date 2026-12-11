package io.codiqo.jdtls;

import java.io.File;
import java.io.IOException;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.SystemUtils;
import org.apache.commons.lang3.tuple.ImmutablePair;
import org.apache.commons.lang3.tuple.Pair;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Splitter;
import com.google.common.collect.Comparators;
import com.google.common.collect.Lists;

import io.codiqo.api.RunArgs;
import io.codiqo.util.Jdks;
import lombok.experimental.UtilityClass;

/**
 * The JDK the Eclipse JDT language server runs on: codiqo.jdtlsJavaHome, else codiqo.javaHome, else the one running
 * codiqo. Checked twice: once before the commit is built, where a refusal cannot halt the project yet
 * (DefaultLanguageProcessors.requireRuntime), and again by JdtLspProcess as the server starts, where it halts the
 * project like any other failure. A JDK the server cannot start on then ends the run with a message that says what to
 * change, instead of failing later with "JDT LSP process exited with code: 13".
 */
@UtilityClass
public class LanguageServerJdk {
    private static final int MIN_JDK = 21;

    /**
     * From jdt.ls 1.62.0 on, platform bundles the server cannot start without (org.eclipse.core.resources,
     * org.eclipse.core.filesystem, org.eclipse.buildship.core) require JavaSE 25. On an older JDK the OSGi framework
     * cannot resolve them and the server exits with code 13 before it answers. Measured by launching each archive on
     * JDK 21: 1.61.0 started, 1.62.0 and 1.63.0 exited with code 13. The snapshots channel builds from the newest line,
     * and a version that names no release number is taken for a new one, so both need Java 25 too.
     */
    private static final int MIN_JDK_FROM_1_62 = 25;
    private static final List<Integer> FIRST_NEEDING_JDK_25 = List.of(1, 62);
    private static final Comparator<Iterable<Integer>> VERSION_ORDER = Comparators.lexicographical(Comparator.<Integer> naturalOrder());
    private static final Pattern LEADING_NUMBER = Pattern.compile("^\\d{1,9}");

    private static final String JDTLS_JAVA_HOME_SETTING = "codiqo.jdtlsJavaHome";
    private static final String JAVA_HOME_SETTING = "codiqo.javaHome";

    /**
     * The JDK the language server will run on, once it is one the server starts on. The server's version is read as
     * configured, exactly as RunArgs downloads it, and never resolved here: resolving it downloads latest.txt for the
     * snapshots channel or a pinned build missing from the cache, and an outage of download.eclipse.org must not fail a
     * run that may start no server.
     */
    public ServerJdk require(RunArgs args) throws IOException {
        Optional<Pair<String, File>> configured = configuredHome(args);
        ServerJdk toReturn = new ServerJdk(SystemUtils.getJavaHome(), Runtime.version().feature());
        if (configured.isPresent()) {
            /**
             * The server is started with that home's bin/java, and registers the home the JDK reports as its runtime
             * (JdtLspProcess.runtimeWithoutSources), so the check asks that JDK rather than the JVM running codiqo.
             */
            Jdks.Jdk jdk = Jdks.probe(configured.get().getLeft(), configured.get().getRight());
            toReturn = new ServerJdk(jdk.getHome(), jdk.getFeature());
        }

        int minimum;
        String server;
        if (args.isJdtlsUseSnapshot()) {
            minimum = MIN_JDK_FROM_1_62;
            server = "from the snapshots channel";
        } else {
            minimum = minimum(args.getJdtlsVersion());
            server = "version '" + args.getJdtlsVersion() + "'";
        }

        if (toReturn.getFeature() >= minimum) {
            return toReturn;
        }
        throw new IOException(String.format(Locale.ROOT,
                "the Eclipse JDT language server %s needs Java %d or newer, but it would run on Java %d (%s)"
                        + " — point %s at a Java %d+ JDK; it runs only the language server, and the analysed project keeps its own JDK and release level",
                server,
                minimum,
                toReturn.getFeature(),
                configured.map(home -> home.getLeft() + StringUtils.SPACE + home.getRight().getAbsolutePath()).orElse("the JDK running codiqo"),
                JDTLS_JAVA_HOME_SETTING,
                minimum));
    }
    /**
     * The least Java feature release a language server release starts on. The leading number of each dot-separated part
     * is read up to the first part without one, so "1.63.0-SNAPSHOT" reads as 1.63.0 and "1.61.0.v2026" as 1.61.0; a
     * version with no number at all, a blank one included, is taken for a new release. A part's number is read from at
     * most its first nine digits, which always fit an int: a build stamp such as 202610300819 would overflow one, and a
     * number that long is past every release this check knows anyway.
     */
    @VisibleForTesting
    public int minimum(String jdtlsVersion) {
        List<Integer> parts = Lists.newArrayList();
        for (String part : Splitter.on('.').trimResults().split(StringUtils.defaultString(jdtlsVersion))) {
            Matcher number = LEADING_NUMBER.matcher(part);
            if (number.find()) {
                parts.add(Integer.valueOf(number.group()));
            } else {
                break;
            }
        }
        if (BooleanUtils.or(new boolean[] { CollectionUtils.isEmpty(parts), VERSION_ORDER.compare(parts, FIRST_NEEDING_JDK_25) >= 0 })) {
            return MIN_JDK_FROM_1_62;
        }
        return MIN_JDK;
    }
    /** the setting that names the language server's JDK and that JDK's home, or empty for the JDK running codiqo */
    private static Optional<Pair<String, File>> configuredHome(RunArgs args) {
        if (Objects.nonNull(args.getJdtlsJavaHome())) {
            return Optional.of(Pair.of(JDTLS_JAVA_HOME_SETTING, args.getJdtlsJavaHome()));
        }
        return Optional.ofNullable(args.getJavaHome()).map(home -> Pair.of(JAVA_HOME_SETTING, home));
    }
    /** the JDK home the language server runs on, as that JDK reports its java.home, and its Java feature release */
    public static final class ServerJdk extends ImmutablePair<File, Integer> {
        public ServerJdk(File home, int feature) {
            super(home, feature);
        }
        public File getHome() {
            return getLeft();
        }
        public int getFeature() {
            return getRight();
        }
    }
}
