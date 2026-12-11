package io.codiqo.maven;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;


import com.google.common.base.Splitter;
import com.google.common.collect.Lists;

import io.codiqo.maven.eventspy.CompileReport;
import lombok.Value;
import lombok.experimental.UtilityClass;

/**
 * How each module of the forked build ended, read from the file the fork's {@code CompileReportEventSpy} wrote. Only
 * {@link CompileReport}'s constants are used, which javac copies into this class: the eventspy jar is a provided
 * dependency the plugin injects into the fork, so none of its classes is on the plugin's class path at run time.
 * {@code ReactorBuildTest} reads what the event spy writes, and {@code InjectedJarsTest} fails the build when a main class
 * of the plugin uses a class of an injected jar.
 */
@UtilityClass
public class ReactorBuild {
    public List<Module> read(Path file) throws IOException {
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(reader);
        }

        int count = Integer.parseInt(properties.getProperty(CompileReport.MODULES));
        List<Module> toReturn = Lists.newArrayListWithCapacity(count);
        for (int index = 0; index < count; index++) {
            toReturn.add(new Module(
                    properties.getProperty(key(index, CompileReport.ID)),
                    properties.getProperty(key(index, CompileReport.BASEDIR)),
                    properties.getProperty(key(index, CompileReport.PACKAGING)),
                    list(properties.getProperty(key(index, CompileReport.INPUTS))),
                    list(properties.getProperty(key(index, CompileReport.DOWNSTREAM))),
                    Result.valueOf(properties.getProperty(key(index, CompileReport.RESULT))),
                    properties.getProperty(key(index, CompileReport.COMPILER_MESSAGES))));
        }
        return toReturn;
    }
    private String key(int index, String field) {
        return CompileReport.MODULE_PREFIX + index + CompileReport.FIELD_SEPARATOR + field;
    }
    private List<String> list(String joined) {
        return Splitter.on(CompileReport.LIST_SEPARATOR).omitEmptyStrings().splitToList(joined);
    }

    /**
     * One reactor module: {@code groupId:artifactId:version}, its base directory and packaging, the absolute paths its
     * build reads, every module that can see it, how its build ended, and maven-compiler-plugin's messages when it failed
     * on compile errors javac reported in full (empty otherwise).
     */
    @Value
    public static class Module {
        String id;
        String basedir;
        String packaging;
        List<String> inputs;
        List<String> downstream;
        Result result;
        String compilerMessages;
    }

    /** the event spy's results by name; UNCHECKED built without its compiler being able to fail */
    public enum Result {
        SUCCEEDED,
        UNCHECKED,
        FAILED,
        NOT_BUILT
    }
}
