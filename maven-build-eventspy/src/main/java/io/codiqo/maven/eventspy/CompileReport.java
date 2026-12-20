package io.codiqo.maven.eventspy;

import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collection;
import java.util.List;
import java.util.Properties;

import org.apache.commons.lang3.CharUtils;
import org.apache.commons.lang3.StringUtils;

import lombok.Value;
import lombok.With;
import lombok.experimental.UtilityClass;

/**
 * How each module of the codiqo-forked build ended, which {@link CompileReportEventSpy} writes when the session ends and
 * the plugin reads after the fork, to tell whether a failed build's compile errors can be read in full and whether the
 * commit's changes compiled wherever they are visible. A Java properties file, and joined with commons-lang3 rather than
 * Guava: this core extension carries neither a JSON library nor Guava onto Maven's extension class path, where it would
 * meet the versions Maven and other extensions bring.
 *
 * <p>
 * The plugin reads the file with a reader of its own ({@code ReactorBuild}) and takes only the constants below from this
 * class: the plugin declares this jar {@code provided}, since it only injects it into the fork, so no class of it is on
 * the plugin's class path at run time, and javac copies a constant into the class that uses it. Using anything else of
 * this class from the plugin compiles and passes its unit tests, which see provided jars, and then fails every real run
 * with {@code NoClassDefFoundError}.
 */
@UtilityClass
public class CompileReport {
    public static final String PROP_REPORT_FILE = "codiqo.compileReport.file";
    public static final String MODULES = "modules";
    public static final String MODULE_PREFIX = "module.";
    public static final String FIELD_SEPARATOR = ".";
    public static final String ID = "id";
    public static final String BASEDIR = "basedir";
    public static final String POM = "pom";
    public static final String PACKAGING = "packaging";
    public static final String INPUTS = "inputs";
    public static final String DOWNSTREAM = "downstream";
    public static final String RESULT = "result";
    public static final String COMPILER_MESSAGES = "compilerMessages";
    /** NUL, which no module id or path holds */
    public static final char LIST_SEPARATOR = CharUtils.NUL;

    /**
     * Written beside the file and moved over it, so the plugin reads a whole report or the empty file it created: a
     * report cut off half-way would fail the plugin's reading, which halts the project.
     */
    public void write(Collection<ModuleBuild> modules, Path file) throws IOException {
        Properties properties = new Properties();
        properties.setProperty(MODULES, String.valueOf(modules.size()));

        int index = 0;
        for (ModuleBuild module : modules) {
            properties.setProperty(key(index, ID), module.getId());
            properties.setProperty(key(index, BASEDIR), module.getBasedir());
            properties.setProperty(key(index, POM), module.getPom());
            properties.setProperty(key(index, PACKAGING), module.getPackaging());
            properties.setProperty(key(index, INPUTS), StringUtils.join(module.getInputs(), LIST_SEPARATOR));
            properties.setProperty(key(index, DOWNSTREAM), StringUtils.join(module.getDownstream(), LIST_SEPARATOR));
            properties.setProperty(key(index, RESULT), module.getResult().name());
            properties.setProperty(key(index, COMPILER_MESSAGES), module.getCompilerMessages());
            index++;
        }

        Path partial = Files.createTempFile(file.toAbsolutePath().getParent(), file.getFileName().toString(), null);
        try {
            try (Writer writer = Files.newBufferedWriter(partial, StandardCharsets.UTF_8)) {
                properties.store(writer, null);
            }
            Files.move(partial, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(partial);
        }
    }
    /**
     * Built by concatenation, never {@code String.format}: the fork runs in whatever locale the project's
     * {@code .mvn/jvm.config} sets, and a locale with other digits would write keys the plugin's JVM never reads.
     */
    private String key(int index, String field) {
        return MODULE_PREFIX + index + FIELD_SEPARATOR + field;
    }

    /**
     * One reactor module: {@code groupId:artifactId:version} (a reactor may hold one artifact at two versions), its base
     * directory, POM file and packaging as the forked build saw them, the absolute paths its build reads (its compile and test
     * source roots and resource directories, those a plugin added included once the module built, and every path outside
     * its directory, written yet or not, that its POM names, as {@link CompileReportEventSpy} describes; the execution
     * root for a path the build decides while it runs), every module that can see it, how its build ended, and
     * maven-compiler-plugin's messages when it failed on compile errors javac reported in full (empty otherwise).
     */
    @Value
    public static class ModuleBuild {
        String id;
        String basedir;
        String pom;
        String packaging;

        @With
        List<String> inputs;

        List<String> downstream;

        @With
        Result result;

        @With
        String compilerMessages;
    }

    /** the plugin's reader parses these by name, so a value added here needs a value of the same name there */
    public enum Result {
        SUCCEEDED,
        /**
         * Built, but a maven-compiler-plugin execution of the module ran with {@code failOnError} off or was skipped
         * ({@code skipMain}, {@code skip}), or one is bound to a phase after {@code package}, which the compile run never
         * reaches: the module succeeds whatever its code, so its success does not show that the code compiled.
         */
        UNCHECKED,
        FAILED,
        NOT_BUILT
    }
}
