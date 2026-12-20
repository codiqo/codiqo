package io.codiqo.maven;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;

import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;

import com.google.common.base.Preconditions;
import com.google.common.base.Splitter;
import com.google.common.collect.Lists;

import io.codiqo.maven.eventspy.CompileReport;
import io.codiqo.submit.outcome.ModuleBuild;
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
    /** a module's id, {@code groupId:artifactId:version}, which the failed build's source-only index splits */
    private static final int ID_PARTS = 3;

    /**
     * Every module returned has the id, base directory and packaging its readers use. The report can be written by the
     * event spy of another codiqo build (it is resolved apart from this plugin), so a key it no longer writes, or writes
     * in another shape, fails the read here, which the failed build's source-only index survives, rather than in the
     * module's reader, where a commit whose source could still be indexed would fail. A blank value counts as none: an
     * empty base directory resolves to this Maven's working directory, usually the top of the checkout, which an
     * exclusion naming that module would then leave out whole. The id keeps its empty parts, so {@code :demo:app:1} is
     * no three-part id: the source-only index splits it the same way and would read {@code demo} as its artifactId.
     */
    public List<Module> read(Path file) throws IOException {
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(reader);
        }

        int count = Integer.parseInt(properties.getProperty(CompileReport.MODULES));
        List<Module> toReturn = Lists.newArrayListWithCapacity(count);
        for (int index = 0; index < count; index++) {
            String id = properties.getProperty(key(index, CompileReport.ID));
            String basedir = properties.getProperty(key(index, CompileReport.BASEDIR));
            String packaging = properties.getProperty(key(index, CompileReport.PACKAGING));
            List<String> idParts = Splitter.on(':').splitToList(StringUtils.defaultString(id));
            Preconditions.checkState(BooleanUtils.and(new boolean[] { ID_PARTS == idParts.size(), idParts.stream().allMatch(StringUtils::isNotBlank), StringUtils.isNotBlank(basedir), StringUtils.isNotBlank(packaging) }),
                    "module %s of the compile report has no groupId:artifactId:version id, base directory or packaging (id %s)", index, id);

            toReturn.add(new Module(
                    id,
                    basedir,
                    properties.getProperty(key(index, CompileReport.POM)),
                    packaging,
                    list(properties.getProperty(key(index, CompileReport.INPUTS))),
                    list(properties.getProperty(key(index, CompileReport.DOWNSTREAM))),
                    ModuleBuild.Result.valueOf(properties.getProperty(key(index, CompileReport.RESULT))),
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
     * One reactor module: {@code groupId:artifactId:version}, its base directory, POM file and packaging, the absolute
     * paths its build reads, every module that can see it, how its build ended, and maven-compiler-plugin's messages when
     * it failed on compile errors javac reported in full (empty otherwise).
     */
    @Value
    public static class Module {
        String id;
        String basedir;
        String pom;
        String packaging;
        List<String> inputs;
        List<String> downstream;
        ModuleBuild.Result result;
        String compilerMessages;
    }
}
