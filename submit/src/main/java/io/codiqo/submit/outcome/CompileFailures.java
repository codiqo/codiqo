package io.codiqo.submit.outcome;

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
import java.util.function.Predicate;
import java.util.stream.Collectors;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.io.FilenameUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.function.FailableBiFunction;
import org.eclipse.jgit.lib.Repository;

import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.MultimapBuilder;
import com.google.common.collect.Queues;
import com.google.common.collect.SetMultimap;
import com.google.common.collect.Sets;
import com.google.common.primitives.Ints;

import io.codiqo.client.model.CompileErrorModel;
import io.codiqo.util.JGit;
import lombok.experimental.UtilityClass;

/**
 * The compile failure a failed build sends, read from how each of its modules built ({@link ModuleBuild}), whichever
 * build tool ran it. Each build tool reads its own compiler's output into errors; what makes the list one that can hold
 * a commit is the same for every build tool, and lives here.
 */
@UtilityClass
public class CompileFailures {
    /**
     * The compile errors of a build that failed on nothing else, and whether the commit's changes compiled wherever they
     * are visible; no errors when a module failed on anything else or the list is not whole.
     *
     * <p>
     * The server holds a commit whose every compile error its nearest built ancestor's build already had: the broken
     * build is the ancestor's, not the commit's. The errors are sent whenever they can be read, the commit that broke the
     * build included, since they are what a later commit's are compared with. Holding is only sound when the list cannot
     * hide an error of the commit's own, and a failed build leaves code unchecked: a build tool skips every module that
     * builds on one that failed, a module whose main code fails never compiles its tests, and javac stops short in a
     * compilation that has errors (it reports no flow errors once attribution failed, nothing after a syntax error, and no
     * error past its hundredth). So the changes count as compiled only when every module that can see a file the commit
     * changed built with a compiler able to fail ({@link ModuleBuild.Result#SUCCEEDED}), and so did every module that
     * can see one of those ({@link ModuleBuild#getDownstream}) or reads a path inside its directory; a module that
     * compiles nothing of its own and that the build never reached is taken to compile nothing, though the modules after
     * it count. A commit whose changes git cannot list (a shallow-clone boundary) does not count.
     *
     * @param parser reads one compilation's output into its errors placed in the work tree, or none when an entry of it
     *        cannot be read or placed
     * @param configuresEveryModule whether a file can configure every module wherever it lies, as a Gradle script can
     *        configure any project of its build; a Maven pom configures only its own module and those naming it as
     *        their parent, which {@link ModuleBuild#isParent} already says
     */
    public CompileFailure checked(List<ModuleBuild> modules, FailableBiFunction<String, Path, Optional<List<CompileErrorModel>>, IOException> parser,
            Predicate<Path> configuresEveryModule, Repository git, String commitId) throws IOException {
        Path workTree = git.getWorkTree().toPath().toAbsolutePath().normalize();
        Path root = workTree.toRealPath();
        Optional<List<CompileErrorModel>> errors = errors(modules, parser, root);
        if (errors.isPresent()) {
            return new CompileFailure(errors.get(), changesCompiled(modules, configuresEveryModule, workTree, root, JGit.changedPaths(git, commitId)));
        }
        return CompileFailure.none();
    }
    /**
     * The error at a file's line, by its path relative to the work tree, its message the lines of the compiler's entry
     * stripped, or none when it cannot be placed: a file outside the work tree, or a line that does not fit an
     * {@code int}, which is no position javac reports. An error cannot be sent without its line, which the API requires,
     * while its column is optional, so such a column is left out instead.
     */
    public Optional<CompileErrorModel> error(String file, String line, Optional<String> column, List<String> message, Path root) throws IOException {
        Path path;
        try {
            path = Paths.get(file);
        } catch (InvalidPathException err) {
            /**
             * plexus-compiler-javac names a file by its URI's path, which on Windows is {@code /C:/w/A.java} and no path
             * there: the error cannot be placed, so the list is not sent, as for any error outside the work tree.
             */
            return Optional.empty();
        }
        Integer number = Ints.tryParse(line);
        if (Objects.nonNull(number) && Files.isRegularFile(path) && path.toRealPath().startsWith(root)) {
            CompileErrorModel toReturn = new CompileErrorModel()
                    .path(FilenameUtils.separatorsToUnix(root.relativize(path.toRealPath()).toString()))
                    .line(number)
                    .message(message.stream().map(String::strip).filter(StringUtils::isNotEmpty).collect(Collectors.joining(StringUtils.LF)));
            column.map(Ints::tryParse).ifPresent(toReturn::setColumn);
            return Optional.of(toReturn);
        }
        return Optional.empty();
    }
    /** every failed module's errors, or none when a module failed on anything but compile errors read in full */
    private Optional<List<CompileErrorModel>> errors(List<ModuleBuild> modules, FailableBiFunction<String, Path, Optional<List<CompileErrorModel>>, IOException> parser,
            Path root) throws IOException {
        List<ModuleBuild> failed = modules.stream().filter(module -> ModuleBuild.Result.FAILED == module.getResult()).toList();

        List<CompileErrorModel> toReturn = Lists.newArrayList();
        for (ModuleBuild module : failed) {
            if (CollectionUtils.isEmpty(module.getCompilerOutputs())) {
                return Optional.empty();
            }
            for (String output : module.getCompilerOutputs()) {
                Optional<List<CompileErrorModel>> errors = parser.apply(output, root);
                if (errors.isEmpty()) {
                    return Optional.empty();
                }
                toReturn.addAll(errors.get());
            }
        }
        return Optional.of(toReturn).filter(CollectionUtils::isNotEmpty);
    }
    /**
     * Whether every module that can see a changed file built, as {@link #checked} describes. A directory or a path a module
     * reads outside the work tree holds no changed file, and is left out before anything is resolved on disk: a configured
     * {@code /} (a web context path) would count as reading every file, and a configured {@code /dev/stdout} has no real
     * path to resolve. The work tree itself still counts, by either of its names. A Gradle module's directory can be any
     * source directory the project configured (one its build did not compile), so it is resolved as a path it reads is.
     */
    private boolean changesCompiled(List<ModuleBuild> modules, Predicate<Path> configuresEveryModule, Path workTree, Path root, List<String> changed) {
        Map<String, ModuleBuild> byId = Maps.uniqueIndex(modules, ModuleBuild::getId);
        SetMultimap<Path, ModuleBuild> byDirectory = MultimapBuilder.hashKeys().linkedHashSetValues().build();
        SetMultimap<Path, ModuleBuild> byInput = MultimapBuilder.hashKeys().linkedHashSetValues().build();
        for (ModuleBuild module : modules) {
            inWorkTree(module.getBasedir(), workTree, root).ifPresent(directory -> place(directory, module, byDirectory, byInput, root));
            for (String input : module.getInputs()) {
                inWorkTree(input, workTree, root).ifPresent(path -> place(path, module, byInput, byInput, root));
            }
        }

        /**
         * A module reading a path inside another module's directory consumes that module, as a dependent does: a path
         * under {@code ../api/target/generated-sources} holds no changed file, while a change to api's sources changes
         * what is generated there.
         */
        SetMultimap<String, ModuleBuild> readers = MultimapBuilder.hashKeys().linkedHashSetValues().build();
        for (Map.Entry<Path, ModuleBuild> input : byInput.entries()) {
            owners(input.getKey(), byDirectory).stream()
                    .filter(not(input.getValue()::equals))
                    .forEach(owner -> readers.put(owner.getId(), input.getValue()));
        }

        boolean seenByBuiltModulesOnly = changed.stream()
                .map(root::resolve)
                .allMatch(file -> seers(file, configuresEveryModule, root, modules, byDirectory, byInput).stream().allMatch(module -> built(module, byId, readers)));
        return BooleanUtils.and(new boolean[] { CollectionUtils.isNotEmpty(changed), seenByBuiltModulesOnly });
    }
    /**
     * Every module that can see a changed file: the modules of the deepest module directory that holds it, and every
     * module whose build reads it from outside that directory (a source root, a resource directory or a plugin input in
     * a sibling, such as build-helper's {@code add-source}). A file no nested module holds, a file of a module that
     * configures others ({@link ModuleBuild#isParent}) and a file the build tool lets configure every module can be seen
     * by every module: the top of the work tree holds {@code .mvn/}, {@code lombok.config}, Gradle's version catalog and
     * the shared inputs of source generators, a BOM is imported where the build tool's module graph shows no edge, and a
     * Gradle build script configures the projects below it whether or not its own project compiles code.
     */
    private Collection<ModuleBuild> seers(Path file, Predicate<Path> configuresEveryModule, Path root, List<ModuleBuild> modules,
            SetMultimap<Path, ModuleBuild> byDirectory, SetMultimap<Path, ModuleBuild> byInput) {
        Optional<Path> owner = owner(file, byDirectory);
        Set<ModuleBuild> owners = owner.map(byDirectory::get).orElseGet(Set::of);
        if (BooleanUtils.or(new boolean[] {
                owner.filter(not(root::equals)).isEmpty(), owners.stream().anyMatch(ModuleBuild::isParent), configuresEveryModule.test(file) })) {
            return modules;
        }

        Set<ModuleBuild> toReturn = Sets.newLinkedHashSet(owners);
        byInput.entries().stream().filter(entry -> file.startsWith(entry.getKey())).map(Map.Entry::getValue).forEach(toReturn::add);
        return toReturn;
    }
    /**
     * Whether the module, and every module that can see it or reads a path inside it, built with a compiler able to fail.
     * A module that compiles nothing of its own and that the build never reached is taken to compile nothing (a parent, a
     * coverage {@code report-aggregate}, a distribution), so it hides nothing, and the modules it leads to are still
     * walked: one that depends on every module is not built whenever any module fails, and would otherwise leave no
     * commit of the project held. One that failed or could not fail counts as any module does, since a pom module can bind
     * a compiler itself (maven-compiler-plugin, kotlin-maven-plugin).
     */
    private boolean built(ModuleBuild module, Map<String, ModuleBuild> byId, SetMultimap<String, ModuleBuild> readers) {
        Set<String> consumers = Sets.newLinkedHashSet();
        Deque<String> pending = Queues.newArrayDeque(List.of(module.getId()));
        for (String next = pending.poll(); Objects.nonNull(next); next = pending.poll()) {
            if (consumers.add(next)) {
                Optional.ofNullable(byId.get(next)).map(ModuleBuild::getDownstream).ifPresent(pending::addAll);
                readers.get(next).stream().map(ModuleBuild::getId).forEach(pending::add);
            }
        }
        return consumers.stream().map(byId::get).allMatch(build -> Objects.nonNull(build) && BooleanUtils.or(new boolean[] {
                ModuleBuild.Result.SUCCEEDED == build.getResult(),
                BooleanUtils.and(new boolean[] { ModuleBuild.Result.NOT_BUILT == build.getResult(), build.isAggregator() }) }));
    }
    /** the path, absolute and normalized, when it lies in the work tree under either of its names */
    private Optional<Path> inWorkTree(String path, Path workTree, Path root) {
        Path absolute = Paths.get(path).toAbsolutePath().normalize();
        return Optional.of(absolute).filter(candidate -> BooleanUtils.or(new boolean[] { candidate.startsWith(workTree), candidate.startsWith(root) }));
    }
    /**
     * The module under the real path. A path whose real path cannot be read (a symbolic link loop, a directory the build
     * cannot enter) could hold anything: the module counts as reading the whole work tree instead. Failing here would halt
     * the project over a build its author broke.
     */
    private void place(Path path, ModuleBuild module, SetMultimap<Path, ModuleBuild> target, SetMultimap<Path, ModuleBuild> byInput, Path root) {
        try {
            target.put(real(path), module);
        } catch (IOException err) {
            byInput.put(root, module);
        }
    }
    /** the modules of the deepest module directory holding the path */
    private Set<ModuleBuild> owners(Path path, SetMultimap<Path, ModuleBuild> byDirectory) {
        return owner(path, byDirectory).map(byDirectory::get).orElseGet(Set::of);
    }
    private Optional<Path> owner(Path path, SetMultimap<Path, ModuleBuild> byDirectory) {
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
