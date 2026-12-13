package io.codiqo.maven;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.Pair;
import org.eclipse.jgit.lib.Repository;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Predicates;
import com.google.common.collect.Iterables;
import com.google.common.collect.Lists;

import io.codiqo.client.model.CompileErrorModel;
import io.codiqo.submit.outcome.CompileFailure;
import io.codiqo.submit.outcome.CompileFailures;
import io.codiqo.submit.outcome.ModuleBuild;
import lombok.experimental.UtilityClass;

/**
 * The compile errors a failed forked build sends, read from its {@link ReactorBuild}: maven-compiler-plugin's own list
 * of each failed module, one {@code /abs/path/Foo.java:[5,16] cannot find symbol} entry per error with the lines javac
 * prints below it ({@code symbol:}, {@code location:}, {@code required:}, {@code found:}, {@code reason:}) indented. A
 * module that failed in any other way, or on another compiler (kotlin-maven-plugin), sends none, so its build is scored
 * as before. Whether such a list can hold the commit is {@link CompileFailures}'s to decide, as for every build tool.
 */
@UtilityClass
public class CompilerErrors {
    /** the packagings whose module is a POM other modules inherit or import (Maven 4 names a BOM's {@code bom}) */
    private static final Set<String> POM_PACKAGINGS = Set.of("pom", "bom");
    /** an error maven-compiler-plugin could place in a file: {@code file:[line,column] message}, the column optional */
    private static final Pattern PLACED = Pattern.compile("(?<file>.+?):\\[(?<line>\\d+)(?:,(?<column>\\d+))?\\] (?<message>.*)");

    /** the compile failure of the fork's modules, as {@link CompileFailures#checked} reads it */
    public CompileFailure checked(List<ReactorBuild.Module> modules, Repository git, String commitId) throws IOException {
        return CompileFailures.checked(modules.stream().map(CompilerErrors::build).toList(), CompilerErrors::parse, Predicates.alwaysFalse(), git, commitId);
    }
    /**
     * The errors of one module's compiler messages, by their path relative to the work tree, or none when an entry is
     * not an error the compiler placed in a file of the work tree: the list would then leave an error out of the
     * comparison.
     */
    @VisibleForTesting
    public Optional<List<CompileErrorModel>> parse(String compilerMessages, Path root) throws IOException {
        List<Pair<Matcher, List<String>>> entries = Lists.newArrayList();
        for (String line : compilerMessages.lines().filter(StringUtils::isNotBlank).toList()) {
            Matcher placed = PLACED.matcher(line);
            if (placed.matches()) {
                entries.add(Pair.of(placed, Lists.newArrayList(placed.group("message"))));
            } else if (BooleanUtils.and(new boolean[] { CollectionUtils.isNotEmpty(entries), Character.isWhitespace(line.charAt(0)) })) {
                Iterables.getLast(entries).getValue().add(line);
            } else {
                return Optional.empty();
            }
        }

        List<CompileErrorModel> toReturn = Lists.newArrayList();
        for (Pair<Matcher, List<String>> entry : entries) {
            Matcher placed = entry.getKey();
            Optional<CompileErrorModel> error = CompileFailures.error(placed.group("file"), placed.group("line"), Optional.ofNullable(placed.group("column")), entry.getValue(), root);
            if (error.isEmpty()) {
                return Optional.empty();
            }
            toReturn.add(error.get());
        }
        return Optional.of(toReturn).filter(CollectionUtils::isNotEmpty);
    }
    /** the module as every build tool reports it: a pom or bom module compiles nothing of its own and configures others */
    private ModuleBuild build(ReactorBuild.Module module) {
        boolean pom = POM_PACKAGINGS.contains(module.getPackaging());
        return new ModuleBuild(module.getId(), module.getBasedir(), pom, pom, module.getInputs(), module.getDownstream(), module.getResult(),
                Stream.ofNullable(module.getCompilerMessages()).filter(StringUtils::isNotBlank).toList());
    }
}
