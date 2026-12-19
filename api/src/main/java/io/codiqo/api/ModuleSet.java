package io.codiqo.api;

import java.io.File;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The modules of a commit's build that its analysis reads, one {@link ProjectSpec} each in the order the build lists
 * them, the directories of the modules {@code codiqo.excludeProjects} left out, and the rule that gives each file of the
 * work tree its module. The build that compiled the commit makes it ({@code CommitBuild.projects()}), and a failed
 * build's source-only index makes one of the single project that owns the whole work tree and the same modules left
 * out ({@code CommitBuild.sourceOnlyModules()}). The modules hold nothing of their own to release; closing the set
 * closes the class graph they share, once the commit is analysed.
 */
public final class ModuleSet implements AutoCloseable {
    private final List<ProjectSpec> projects;
    private final List<File> excludedDirectories;
    private final AutoCloseable classGraph;

    public ModuleSet(List<ProjectSpec> projects, List<File> excludedDirectories, AutoCloseable classGraph) {
        this.projects = List.copyOf(projects);
        this.excludedDirectories = List.copyOf(excludedDirectories);
        this.classGraph = Objects.requireNonNull(classGraph);
    }
    public List<ProjectSpec> getProjects() {
        return projects;
    }
    /**
     * The build tool's declared source roots decide ownership; the directory only decides it for a file no root holds,
     * such as a pom.xml or a resource. Ranked, first module in the order the build lists them within each rank: a module
     * that both contains and declares the file, then one that only declares it, then one that only contains it. That
     * order is Maven's reactor order, but Gradle's getAllprojects() is a TreeSet, so on Gradle it is project-path
     * order. A declaration never reaches into a module removed with excludeProjects.
     */
    public Optional<ProjectSpec> owner(File filePath) {
        Optional<ProjectSpec> declaring = Optional.empty();
        Optional<ProjectSpec> containing = Optional.empty();
        for (ProjectSpec proj : projects) {
            if (proj.contains(filePath)) {
                if (proj.declaresSource(filePath)) {
                    return Optional.of(proj);
                }
                if (containing.isEmpty()) {
                    containing = Optional.of(proj);
                }
            } else if (declaring.isEmpty() && proj.declaresSource(filePath)) {
                declaring = Optional.of(proj);
            }
        }

        if (isExcluded(filePath)) {
            return containing;
        }
        return declaring.isPresent() ? declaring : containing;
    }
    /** whether the file lies in a module {@code codiqo.excludeProjects} left out */
    public boolean isExcluded(File file) {
        return excludedDirectories.stream().anyMatch(dir -> PathContainment.isUnder(dir, file));
    }
    @Override
    public void close() throws Exception {
        classGraph.close();
    }
    /**
     * The one project that owns the whole work tree and the directories of the modules {@code codiqo.excludeProjects}
     * left out, for the source-only index of a commit whose build failed. It has no class graph, so it has nothing to
     * close.
     */
    public static ModuleSet ofWorkTree(ProjectSpec workTree, List<File> excludedDirectories) {
        return new ModuleSet(List.of(workTree), excludedDirectories, () -> { });
    }
    /**
     * The given projects, with no module left out and no class graph, so the set has nothing to close: a commit not yet
     * built, or scored from its diff alone, has none.
     */
    public static ModuleSet of(ProjectSpec... projects) {
        return new ModuleSet(List.of(projects), List.of(), () -> { });
    }
}
