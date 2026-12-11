package io.codiqo.maven;

import static java.util.function.Predicate.not;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.io.FilenameUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.Pair;
import org.eclipse.jgit.lib.Repository;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.Iterables;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.MultimapBuilder;
import com.google.common.collect.Queues;
import com.google.common.collect.SetMultimap;
import com.google.common.collect.Sets;
import com.google.common.primitives.Ints;

import io.codiqo.client.model.CompileErrorModel;
import io.codiqo.submit.outcome.CompileFailure;
import io.codiqo.util.JGit;
import lombok.experimental.UtilityClass;

/**
 * The compile errors a failed forked build sends, read from its {@link ReactorBuild}: maven-compiler-plugin's own list
 * of each failed module, one {@code /abs/path/Foo.java:[5,16] cannot find symbol} entry per error with the lines javac
 * prints below it ({@code symbol:}, {@code location:}, {@code required:}, {@code found:}, {@code reason:}) indented. A
 * module that failed in any other way, or on another compiler (kotlin-maven-plugin), sends none, so its build is scored
 * as before.
 */
@UtilityClass
public class CompilerErrors {
    /** the packagings whose module is a POM other modules inherit or import (Maven 4 names a BOM's {@code bom}) */
    private static final Set<String> POM_PACKAGINGS = Set.of("pom", "bom");
    /** an error maven-compiler-plugin could place in a file: {@code file:[line,column] message}, the column optional */
    private static final Pattern PLACED = Pattern.compile("(?<file>.+?):\\[(?<line>\\d+)(?:,(?<column>\\d+))?\\] (?<message>.*)");

    /**
     * The compile errors of a build that failed on nothing else, and whether the commit's changes compiled wherever they
     * are visible; no errors when a module failed on anything else or the list is not whole.
     *
     * <p>
     * The server holds a commit whose every compile error its nearest built ancestor's build already had: the broken
     * build is the ancestor's, not the commit's. The errors are sent whenever they can be read, the commit that broke the
     * build included, since they are what a later commit's are compared with. Holding is only sound when the list cannot
     * hide an error of the commit's own, and a failed build leaves code unchecked: Maven skips every module after the
     * first one that fails, a module whose main code fails never compiles its tests, and javac stops short in a
     * compilation that has errors (it reports no flow errors once attribution failed, nothing after a syntax error, and no
     * error past its hundredth). So the changes count as compiled only when every module that can see a file the commit
     * changed built with a compiler able to fail ({@link ReactorBuild.Result#SUCCEEDED}), and so did every module that
     * can see one of those ({@link ReactorBuild.Module#getDownstream}) or reads a path inside its directory; a pom or
     * bom module the build never reached is taken to compile nothing, though the modules after it count. A commit
     * whose changes git cannot list (a shallow-clone boundary) does not count.
     */
    public CompileFailure checked(List<ReactorBuild.Module> modules, Repository git, String commitId) throws IOException {
        Path workTree = git.getWorkTree().toPath().toAbsolutePath().normalize();
        Path root = workTree.toRealPath();
        Optional<List<CompileErrorModel>> errors = errors(modules, root);
        if (errors.isPresent()) {
            return new CompileFailure(errors.get(), changesCompiled(modules, workTree, root, JGit.changedPaths(git, commitId)));
        }
        return CompileFailure.none();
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
            Optional<CompileErrorModel> error = error(entry.getKey(), entry.getValue(), root);
            if (error.isEmpty()) {
                return Optional.empty();
            }
            toReturn.add(error.get());
        }
        return Optional.of(toReturn).filter(CollectionUtils::isNotEmpty);
    }
    /** every failed module's errors, or none when a module failed on anything but compile errors */
    private Optional<List<CompileErrorModel>> errors(List<ReactorBuild.Module> modules, Path root) throws IOException {
        List<ReactorBuild.Module> failed = modules.stream().filter(module -> ReactorBuild.Result.FAILED == module.getResult()).toList();

        List<CompileErrorModel> toReturn = Lists.newArrayList();
        for (ReactorBuild.Module module : failed) {
            Optional<List<CompileErrorModel>> errors = parse(module.getCompilerMessages(), root);
            if (errors.isEmpty()) {
                return Optional.empty();
            }
            toReturn.addAll(errors.get());
        }
        return Optional.of(toReturn).filter(CollectionUtils::isNotEmpty);
    }
    /**
     * Whether every module that can see a changed file built, as {@link #checked} describes. A path a module reads outside
     * the work tree holds no changed file, and is left out before anything is resolved on disk: a configured {@code /} (a
     * web context path) would count as reading every file, and a configured {@code /dev/stdout} has no real path to
     * resolve. The work tree itself still counts, by either of its names.
     */
    private boolean changesCompiled(List<ReactorBuild.Module> modules, Path workTree, Path root, List<String> changed) throws IOException {
        Map<String, ReactorBuild.Module> byId = Maps.uniqueIndex(modules, ReactorBuild.Module::getId);
        SetMultimap<Path, ReactorBuild.Module> byDirectory = MultimapBuilder.hashKeys().linkedHashSetValues().build();
        SetMultimap<Path, ReactorBuild.Module> byInput = MultimapBuilder.hashKeys().linkedHashSetValues().build();
        for (ReactorBuild.Module module : modules) {
            byDirectory.put(real(Paths.get(module.getBasedir())), module);
            for (String input : module.getInputs()) {
                Path path = Paths.get(input).toAbsolutePath().normalize();
                if (BooleanUtils.or(new boolean[] { path.startsWith(workTree), path.startsWith(root) })) {
                    try {
                        byInput.put(real(path), module);
                    } catch (IOException err) {
                        /**
                         * A path whose real path cannot be read (a symbolic link loop, a directory the build cannot
                         * enter) could hold anything: the module counts as reading the whole work tree. Failing here
                         * instead would halt the project over a build its author broke.
                         */
                        byInput.put(root, module);
                    }
                }
            }
        }

        /**
         * A module reading a path inside another module's directory consumes that module, as a dependent does: a path
         * under {@code ../api/target/generated-sources} holds no changed file, while a change to api's sources changes
         * what is generated there.
         */
        SetMultimap<String, ReactorBuild.Module> readers = MultimapBuilder.hashKeys().linkedHashSetValues().build();
        for (Map.Entry<Path, ReactorBuild.Module> input : byInput.entries()) {
            owners(input.getKey(), byDirectory).stream()
                    .filter(not(input.getValue()::equals))
                    .forEach(owner -> readers.put(owner.getId(), input.getValue()));
        }

        boolean seenByBuiltModulesOnly = changed.stream()
                .map(root::resolve)
                .allMatch(file -> seers(file, root, modules, byDirectory, byInput).stream().allMatch(module -> built(module, byId, readers)));
        return BooleanUtils.and(new boolean[] { CollectionUtils.isNotEmpty(changed), seenByBuiltModulesOnly });
    }
    /**
     * Every module that can see a changed file: the modules of the deepest module directory that holds it, and every
     * module whose build reads it from outside that directory (a source root, a resource directory or a plugin input in
     * a sibling, such as build-helper's {@code add-source}). A file no nested module holds, and a file of a pom or bom
     * module (a BOM, a parent), can be seen by every module: the top of the work tree holds {@code .mvn/}, {@code lombok.config} and
     * the shared inputs of source generators, and a BOM is imported where Maven's reactor graph shows no edge.
     */
    private Collection<ReactorBuild.Module> seers(Path file, Path root, List<ReactorBuild.Module> modules,
            SetMultimap<Path, ReactorBuild.Module> byDirectory, SetMultimap<Path, ReactorBuild.Module> byInput) {
        Optional<Path> owner = owner(file, byDirectory);
        Set<ReactorBuild.Module> owners = owner.map(byDirectory::get).orElseGet(Set::of);
        if (BooleanUtils.and(new boolean[] {
                owner.filter(not(root::equals)).isPresent(),
                owners.stream().map(ReactorBuild.Module::getPackaging).noneMatch(POM_PACKAGINGS::contains) })) {
            Set<ReactorBuild.Module> toReturn = Sets.newLinkedHashSet(owners);
            byInput.entries().stream().filter(entry -> file.startsWith(entry.getKey())).map(Map.Entry::getValue).forEach(toReturn::add);
            return toReturn;
        }
        return modules;
    }
    /**
     * The error, or none when it cannot be placed: a file outside the work tree, or a line that does not fit an
     * {@code int}, which is no position javac reports. An error cannot be sent without its line, which the API requires,
     * while its column is optional, so such a column is left out instead.
     */
    private Optional<CompileErrorModel> error(Matcher placed, List<String> message, Path root) throws IOException {
        Path file;
        try {
            file = Paths.get(placed.group("file"));
        } catch (InvalidPathException err) {
            /**
             * plexus-compiler-javac names a file by its URI's path, which on Windows is {@code /C:/w/A.java} and no path
             * there: the error cannot be placed, so the list is not sent, as for any error outside the work tree.
             */
            return Optional.empty();
        }
        Integer line = Ints.tryParse(placed.group("line"));
        if (Objects.nonNull(line) && Files.isRegularFile(file) && file.toRealPath().startsWith(root)) {
            CompileErrorModel toReturn = new CompileErrorModel()
                    .path(FilenameUtils.separatorsToUnix(root.relativize(file.toRealPath()).toString()))
                    .line(line)
                    .message(message.stream().map(String::strip).filter(StringUtils::isNotEmpty).collect(Collectors.joining(StringUtils.LF)));
            Optional.ofNullable(placed.group("column")).map(Ints::tryParse).ifPresent(toReturn::setColumn);
            return Optional.of(toReturn);
        }
        return Optional.empty();
    }
    /**
     * Whether the module, and every module that can see it or reads a path inside it, built with a compiler able to fail.
     * A pom or bom module the build never reached is taken to compile nothing (a parent, a coverage
     * {@code report-aggregate}, a distribution), so it hides nothing, and the modules it leads to are still walked: one
     * that depends on every module is not built whenever any module fails, and would otherwise leave no commit of the
     * project held. One that failed or could not fail counts as any module does, since a pom module can bind a compiler
     * itself (maven-compiler-plugin, kotlin-maven-plugin).
     */
    private boolean built(ReactorBuild.Module module, Map<String, ReactorBuild.Module> byId, SetMultimap<String, ReactorBuild.Module> readers) {
        Set<String> consumers = Sets.newLinkedHashSet();
        Deque<String> pending = Queues.newArrayDeque(List.of(module.getId()));
        for (String next = pending.poll(); Objects.nonNull(next); next = pending.poll()) {
            if (consumers.add(next)) {
                Optional.ofNullable(byId.get(next)).map(ReactorBuild.Module::getDownstream).ifPresent(pending::addAll);
                readers.get(next).stream().map(ReactorBuild.Module::getId).forEach(pending::add);
            }
        }
        return consumers.stream().map(byId::get).allMatch(build -> Objects.nonNull(build) && BooleanUtils.or(new boolean[] {
                ReactorBuild.Result.SUCCEEDED == build.getResult(),
                BooleanUtils.and(new boolean[] { ReactorBuild.Result.NOT_BUILT == build.getResult(), POM_PACKAGINGS.contains(build.getPackaging()) }) }));
    }
    /** the modules of the deepest module directory holding the path */
    private Set<ReactorBuild.Module> owners(Path path, SetMultimap<Path, ReactorBuild.Module> byDirectory) {
        return owner(path, byDirectory).map(byDirectory::get).orElseGet(Set::of);
    }
    private Optional<Path> owner(Path path, SetMultimap<Path, ReactorBuild.Module> byDirectory) {
        return byDirectory.keySet().stream().filter(path::startsWith).max(Comparator.comparingInt(Path::getNameCount));
    }
    /**
     * The path with every symbolic link resolved, as the work tree's root is ({@code /tmp} is {@code /private/tmp} on
     * macOS), through its nearest existing ancestor: a generated-sources root does not exist before its module built.
     */
    private Path real(Path path) throws IOException {
        Path absolute = path.toAbsolutePath().normalize();
        Path existing = absolute;
        while (Files.notExists(existing)) {
            existing = existing.getParent();
        }
        return existing.toRealPath().resolve(existing.relativize(absolute));
    }
}
