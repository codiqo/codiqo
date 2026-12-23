package io.codiqo.core.java;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.apache.commons.io.FilenameUtils;

import com.google.common.collect.Maps;
import com.google.common.collect.Sets;

import io.codiqo.api.JvmProjectSpec;
import io.codiqo.api.ProjectSpec;
import lombok.experimental.UtilityClass;

/** Finds a module's files by what the bytecode tools say of them, a compiled output or a source path without its root. */
@UtilityClass
public class ModuleFiles {
    /**
     * Every given file keyed by its path below the source root it lives under — the form both SpotBugs
     * ({@code getSourcePath} of its source line annotation) and JaCoCo (package name plus source file name) report locations in.
     * Matching on that key is exact, where comparing path suffixes conflates two same-named files in different modules.
     */
    public Map<String, File> bySourcePath(Collection<File> files, Collection<ProjectSpec> modules) {
        Set<Path> sourceRoots = sourceRoots(modules);
        Map<String, File> toReturn = Maps.newLinkedHashMap();
        for (File file : files) {
            Path normalized = file.toPath().normalize();
            for (Path root : sourceRoots) {
                if (normalized.startsWith(root)) {
                    toReturn.put(FilenameUtils.separatorsToUnix(root.relativize(normalized).toString()), file);
                    break;
                }
            }
        }
        return toReturn;
    }
    /** whether the directory holds a compiled class at any depth */
    public boolean hasClasses(File outputDir) throws IOException {
        try (Stream<Path> walk = Files.walk(outputDir.toPath())) {
            return walk.anyMatch(path -> JavaLanguageSpec.CLASS_EXTENSION.equals(FilenameUtils.getExtension(path.toString())));
        }
    }
    private Set<Path> sourceRoots(Collection<ProjectSpec> projects) {
        Set<Path> toReturn = Sets.newLinkedHashSet();
        for (ProjectSpec project : projects) {
            if (project instanceof JvmProjectSpec jvm) {
                jvm.getCompileSourceRoots().forEach(dir -> toReturn.add(dir.toPath().normalize()));
                jvm.getTestCompileSourceRoots().forEach(dir -> toReturn.add(dir.toPath().normalize()));
            }
        }
        return toReturn;
    }
}
