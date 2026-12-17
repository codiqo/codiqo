package io.codiqo.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

import org.apache.commons.lang3.BooleanUtils;
import org.apache.maven.plugin.logging.SystemStreamLog;
import org.apache.maven.project.DefaultProjectBuildingRequest;
import org.apache.maven.project.MavenProject;
import org.apache.maven.project.ProjectBuilder;
import org.apache.maven.project.ProjectBuildingException;
import org.apache.maven.project.ProjectBuildingRequest;
import org.apache.maven.project.ProjectBuildingResult;
import org.eclipse.aether.DefaultRepositorySystemSession;
import org.eclipse.aether.RepositoryCache;
import org.eclipse.aether.RepositorySystemSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.common.collect.Lists;

import io.codiqo.api.RunArgs;

/**
 * After the test run the host builds every module of the reactor with its dependencies, each on a fresh cache, so no
 * module's models reach the next module's build, and all on one session's data, which records the remote checks the
 * session made. With the data renewed per module as well, every module of a 184-module reactor fetched each
 * repository's prefix file and each snapshot's metadata again, which kept the host minutes from the language server.
 */
class ModuleWalkSessionTest {
    @TempDir
    Path dir;

    @Test
    void theModulesShareTheWalksSessionDataButNotItsCache() throws Exception {
        MavenProject root = project(pom(dir, "root", "<modules><module>a</module><module>b</module></modules>"), List.of("a", "b"));
        pom(dir.resolve("a"), "a", "");
        pom(dir.resolve("b"), "b", "");

        List<RepositorySystemSession> moduleSessions = Lists.newArrayList();
        List<RepositoryCache> moduleCaches = Lists.newArrayList();
        ProjectBuilder projectBuilder = mock(ProjectBuilder.class);
        when(projectBuilder.build(any(File.class), any(ProjectBuildingRequest.class))).thenAnswer(call -> {
            ProjectBuildingRequest request = call.getArgument(1);
            if (request.isResolveDependencies()) {
                moduleSessions.add(request.getRepositorySession());
                moduleCaches.add(request.getRepositorySession().getCache());
            }
            ProjectBuildingResult result = mock(ProjectBuildingResult.class);
            when(result.getProject()).thenReturn(project(call.getArgument(0), List.of()));
            return result;
        });

        DefaultRepositorySystemSession testRun = new DefaultRepositorySystemSession(_ -> false);
        ProjectBuildingRequest request = new DefaultProjectBuildingRequest();
        request.setRepositorySession(testRun);
        request.setResolveDependencies(true);

        List<MavenProject> collected = Lists.newArrayList();
        assertTrue(new MavenReactorWalk(projectBuilder, null, null, new SystemStreamLog()).buildAndCollectModules(root, dir.toFile(), request, new RunArgs(), Optional.empty(), Optional.empty(), collected).isEmpty());

        assertEquals(2, collected.size());
        assertEquals(2, moduleSessions.size());
        assertSame(moduleSessions.get(0).getData(), moduleSessions.get(1).getData(), "a remote check one module made is not made again for the next");
        assertNotNull(moduleCaches.get(0));
        assertNotNull(moduleCaches.get(1));
        assertNotSame(moduleCaches.get(0), moduleCaches.get(1), "no module's models reach the next module's build");
        assertNotSame(testRun.getData(), moduleSessions.get(0).getData(), "the walk records nothing in the test run's session");
        assertNotSame(testRun.getCache(), moduleCaches.get(0), "the walk reads no model the test run's session cached");
        assertSame(testRun, request.getRepositorySession(), "the walk leaves the caller's session as it was");
    }
    /**
     * A {@code <module>} entry may name the module's POM file rather than its directory, as Maven allows: the walk builds
     * that file, and an aggregator named that way has its own modules read from the file's directory
     */
    @Test
    void aModuleNamedByItsPomFileIsBuiltAndWalked() throws Exception {
        MavenProject root = project(pom(dir, "root", "<modules><module>tools/pom-java21.xml</module></modules>"), List.of("tools/pom-java21.xml"));
        Path tools = Files.createDirectories(dir.resolve("tools"));
        File toolsPom = Files.writeString(tools.resolve("pom-java21.xml"), "<project/>", StandardCharsets.UTF_8).toFile();
        pom(tools.resolve("cli"), "cli", "");

        List<File> built = Lists.newArrayList();
        ProjectBuilder projectBuilder = mock(ProjectBuilder.class);
        when(projectBuilder.build(any(File.class), any(ProjectBuildingRequest.class))).thenAnswer(call -> {
            File pom = call.getArgument(0);
            built.add(pom);
            ProjectBuildingResult result = mock(ProjectBuildingResult.class);
            when(result.getProject()).thenReturn(project(pom, pom.equals(toolsPom) ? List.of("cli") : List.of()));
            return result;
        });

        ProjectBuildingRequest request = new DefaultProjectBuildingRequest();
        request.setRepositorySession(new DefaultRepositorySystemSession(_ -> false));
        request.setResolveDependencies(true);

        List<MavenProject> collected = Lists.newArrayList();
        assertTrue(new MavenReactorWalk(projectBuilder, null, null, new SystemStreamLog()).buildAndCollectModules(root, dir.toFile(), request, new RunArgs(), Optional.empty(), Optional.empty(), collected).isEmpty());

        assertTrue(built.contains(toolsPom), "the entry names the POM file itself");
        assertEquals(List.of(tools.resolve("cli/pom.xml").toFile()), collected.stream().map(MavenProject::getFile).toList(),
                "its own modules are read from the directory that holds it");
    }
    /**
     * An aggregator is never collected and owns no files, so a leaf named by its file in the aggregator's own directory
     * conflicts with nothing and is analysed
     */
    @Test
    void aLeafBesideItsAggregatorIsWalked() throws Exception {
        MavenProject root = project(pom(dir, "root", "<modules><module>pom-service.xml</module><module>a</module></modules>"), List.of("pom-service.xml", "a"));
        Files.writeString(dir.resolve("pom-service.xml"), "<project/>", StandardCharsets.UTF_8);
        pom(dir.resolve("a"), "a", "");

        List<MavenProject> collected = walk(root, _ -> List.of(), Lists.newArrayList());
        assertEquals(List.of(dir.resolve("pom-service.xml").toFile(), dir.resolve("a/pom.xml").toFile()), collected.stream().map(MavenProject::getFile).toList());
    }
    /**
     * Two leaves in one directory would claim each other's files: whatever order the aggregator lists them in, the
     * directory's own pom.xml is analysed and the variant named by its file is left out
     */
    @Test
    void aVariantListedFirstLeavesTheDirectorysOwnModuleWalked() throws Exception {
        MavenProject root = project(pom(dir, "root", "<modules><module>tools/pom-java21.xml</module><module>tools</module></modules>"),
                List.of("tools/pom-java21.xml", "tools"));
        pom(dir.resolve("tools"), "tools", "");
        File variant = Files.writeString(dir.resolve("tools/pom-java21.xml"), "<project/>", StandardCharsets.UTF_8).toFile();

        List<File> built = Lists.newArrayList();
        List<MavenProject> collected = walk(root, _ -> List.of(), built);
        assertEquals(List.of(dir.resolve("tools/pom.xml").toFile()), collected.stream().map(MavenProject::getFile).toList());
        assertEquals(2, Collections.frequency(built, variant),
                "the reactor pre-read reads the variant, so a sibling depending on it resolves its classes, and the walk builds it before leaving it out");
    }
    /**
     * Which modules share a directory is decided from the walk's own models, so an aggregator the reactor pre-read could
     * not build (a reactor BOM it imports was not registered yet) is still an aggregator: a leaf it lists by file in its
     * own directory is analysed, and two leaves it lists by file in that directory are both left out
     */
    @Test
    void sharingIgnoresWhatThePreReadCouldNotBuild() throws Exception {
        MavenProject root = project(pom(dir, "root", "<modules><module>sub</module><module>pair</module></modules>"), List.of("sub", "pair"));
        File subPom = pom(dir.resolve("sub"), "sub", "<modules><module>pom-impl.xml</module><module>api</module></modules>");
        Files.writeString(dir.resolve("sub/pom-impl.xml"), "<project/>", StandardCharsets.UTF_8);
        pom(dir.resolve("sub/api"), "api", "");
        File pairPom = pom(dir.resolve("pair"), "pair", "<modules><module>pom-a.xml</module><module>pom-b.xml</module></modules>");
        Files.writeString(dir.resolve("pair/pom-a.xml"), "<project/>", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("pair/pom-b.xml"), "<project/>", StandardCharsets.UTF_8);

        Map<File, List<String>> modules = Map.of(subPom, List.of("pom-impl.xml", "api"), pairPom, List.of("pom-a.xml", "pom-b.xml"));
        List<MavenProject> collected = walk(root, pom -> modules.getOrDefault(pom, List.of()), Lists.newArrayList(), Set.of(subPom, pairPom)::contains, _ -> false);
        assertEquals(List.of(dir.resolve("sub/pom-impl.xml").toFile(), dir.resolve("sub/api/pom.xml").toFile()), collected.stream().map(MavenProject::getFile).toList());
    }
    /** a pom-packaged leaf owns no files either, so a code variant beside it is analysed */
    @Test
    void aVariantBesideAPomPackagedLeafIsWalked() throws Exception {
        MavenProject root = project(pom(dir, "root", "<modules><module>tools</module><module>tools/pom-java21.xml</module></modules>"),
                List.of("tools", "tools/pom-java21.xml"));
        File toolsPom = pom(dir.resolve("tools"), "tools", "<packaging>pom</packaging>");
        Files.writeString(dir.resolve("tools/pom-java21.xml"), "<project/>", StandardCharsets.UTF_8);

        List<MavenProject> collected = walk(root, _ -> List.of(), Lists.newArrayList(), _ -> false, toolsPom::equals);
        assertEquals(List.of(toolsPom, dir.resolve("tools/pom-java21.xml").toFile()), collected.stream().map(MavenProject::getFile).toList());
    }
    /** a symlinked spelling of a directory, or a POM file that is a symlink, is still the directory it is listed in */
    @Test
    void sharingComparesRealDirectories() throws Exception {
        MavenProject root = project(pom(dir, "root", "<modules><module>tools</module><module>tools-link/pom-java21.xml</module><module>tools/pom-x.xml</module></modules>"),
                List.of("tools", "tools-link/pom-java21.xml", "tools/pom-x.xml"));
        pom(dir.resolve("tools"), "tools", "");
        Files.writeString(dir.resolve("tools/pom-java21.xml"), "<project/>", StandardCharsets.UTF_8);
        Files.createSymbolicLink(dir.resolve("tools-link"), dir.resolve("tools"));
        Files.createDirectories(dir.resolve("build"));
        Files.writeString(dir.resolve("build/pom-x.xml"), "<project/>", StandardCharsets.UTF_8);
        Files.createSymbolicLink(dir.resolve("tools/pom-x.xml"), dir.resolve("build/pom-x.xml"));

        List<MavenProject> collected = walk(root, _ -> List.of(), Lists.newArrayList());
        assertEquals(List.of(dir.resolve("tools/pom.xml").toFile()), collected.stream().map(MavenProject::getFile).toList());
    }
    /** an aggregator variant beside a leaf owns no files, so it is walked into and its own modules are analysed */
    @Test
    void anAggregatorVariantIsWalkedInto() throws Exception {
        MavenProject root = project(pom(dir, "root", "<modules><module>tools</module><module>tools/pom-aggregate.xml</module></modules>"),
                List.of("tools", "tools/pom-aggregate.xml"));
        pom(dir.resolve("tools"), "tools", "");
        File aggregate = Files.writeString(dir.resolve("tools/pom-aggregate.xml"), "<project/>", StandardCharsets.UTF_8).toFile();
        pom(dir.resolve("tools/cli"), "cli", "");

        List<MavenProject> collected = walk(root, pom -> pom.equals(aggregate) ? List.of("cli") : List.of(), Lists.newArrayList());
        assertEquals(List.of(dir.resolve("tools/pom.xml").toFile(), dir.resolve("tools/cli/pom.xml").toFile()), collected.stream().map(MavenProject::getFile).toList());
    }
    /**
     * Maven turns both separators into the platform's and normalizes the path before it builds a module, so a backslash
     * entry names the same module on Unix, and a module reached through x/.. has the basedir the fork's build gives it
     */
    @Test
    void moduleEntriesAreNormalizedAsMavenNormalizesThem() throws Exception {
        MavenProject root = project(pom(dir, "root", "<modules><module>tools\\pom-java21.xml</module><module>x/../core</module></modules>"),
                List.of("tools\\pom-java21.xml", "x/../core"));
        Files.createDirectories(dir.resolve("tools"));
        Files.writeString(dir.resolve("tools/pom-java21.xml"), "<project/>", StandardCharsets.UTF_8);
        Files.createDirectories(dir.resolve("x"));
        pom(dir.resolve("core"), "core", "");

        List<MavenProject> collected = walk(root, _ -> List.of(), Lists.newArrayList());
        assertEquals(List.of(dir.resolve("tools/pom-java21.xml").toFile(), dir.resolve("core/pom.xml").toFile()), collected.stream().map(MavenProject::getFile).toList());
    }
    /** a pom.xml only an inactive profile lists is not built by Maven, so it does not displace the variant Maven builds */
    @Test
    void theActiveVariantIsWalkedBesideAPomXmlMavenDoesNotBuild() throws Exception {
        pom(dir, "root", "<modules><module>tools/pom-java21.xml</module></modules><profiles><profile><id>old</id><modules><module>tools</module></modules></profile></profiles>");
        MavenProject root = project(dir.resolve("pom.xml").toFile(), List.of("tools/pom-java21.xml"));
        pom(dir.resolve("tools"), "tools", "");
        Files.writeString(dir.resolve("tools/pom-java21.xml"), "<project/>", StandardCharsets.UTF_8);

        List<MavenProject> collected = walk(root, _ -> List.of(), Lists.newArrayList());
        assertEquals(List.of(dir.resolve("tools/pom-java21.xml").toFile()), collected.stream().map(MavenProject::getFile).toList());
    }
    /** a leaf a sub-module names by a file beside another leaf (../tools/pom-x.xml beside tools/pom.xml) is left out too */
    @Test
    void aVariantASubModuleNamesBesideALeafIsLeftOut() throws Exception {
        MavenProject root = project(pom(dir, "root", "<modules><module>sub</module><module>tools</module></modules>"), List.of("sub", "tools"));
        File subPom = pom(dir.resolve("sub"), "sub", "<modules><module>../tools/pom-x.xml</module><module>lib</module></modules>");
        pom(dir.resolve("tools"), "tools", "");
        Files.writeString(dir.resolve("tools/pom-x.xml"), "<project/>", StandardCharsets.UTF_8);
        pom(dir.resolve("sub/lib"), "lib", "");

        List<MavenProject> collected = walk(root, pom -> pom.equals(subPom) ? List.of("../tools/pom-x.xml", "lib") : List.of(), Lists.newArrayList());
        assertEquals(List.of(dir.resolve("sub/lib/pom.xml").toFile(), dir.resolve("tools/pom.xml").toFile()), collected.stream().map(MavenProject::getFile).toList());
    }
    /**
     * The host may activate a profile the fork did not, so a module entry can name a POM already walked, the listing POM
     * itself included: the pre-read and the walk each build it once and stop
     */
    @Test
    void aPomListingItselfIsWalkedOnce() throws Exception {
        MavenProject root = project(pom(dir, "root", "<modules><module>tools/pom-shade.xml</module></modules>"), List.of("tools/pom-shade.xml"));
        Path tools = Files.createDirectories(dir.resolve("tools"));
        File shadePom = Files.writeString(tools.resolve("pom-shade.xml"), "<project/>", StandardCharsets.UTF_8).toFile();

        List<File> built = Lists.newArrayList();
        List<MavenProject> collected = walk(root, pom -> pom.equals(shadePom) ? List.of("pom-shade.xml") : List.of(), built);

        assertEquals(List.of(), collected);
        assertEquals(List.of(shadePom, shadePom), built, "once by the reactor pre-read, once by the walk");
    }
    /** an entry naming the root POM from a module is the root, already walked, and is not built again */
    @Test
    void anEntryNamingTheRootPomIsNotWalkedAgain() throws Exception {
        MavenProject root = project(pom(dir, "root", "<modules><module>a</module><module>b</module></modules>"), List.of("a", "b"));
        File aPom = pom(dir.resolve("a"), "a", "<modules><module>../pom.xml</module></modules>");
        File bPom = pom(dir.resolve("b"), "b", "");

        List<File> built = Lists.newArrayList();
        List<MavenProject> collected = walk(root, pom -> pom.equals(aPom) ? List.of("../pom.xml") : List.of(), built);

        assertEquals(List.of(bPom), collected.stream().map(MavenProject::getFile).toList());
        assertEquals(List.of(aPom, bPom, aPom, bPom), built, "the reactor pre-read and the walk each build a and b, and never the root");
    }
    /** the module walk over a mocked model builder, each built POM's modules given by the caller and recorded in built */
    private List<MavenProject> walk(MavenProject root, Function<File, List<String>> modules, List<File> built) throws Exception {
        return walk(root, modules, built, _ -> false, _ -> false);
    }
    /**
     * the same walk, the reactor pre-read failing to build the POMs failsPreRead accepts, as an unregistered reactor BOM
     * makes it, and the POMs pomPackaged accepts having pom packaging
     */
    private List<MavenProject> walk(MavenProject root, Function<File, List<String>> modules, List<File> built, Predicate<File> failsPreRead, Predicate<File> pomPackaged)
            throws Exception {
        ProjectBuilder projectBuilder = mock(ProjectBuilder.class);
        when(projectBuilder.build(any(File.class), any(ProjectBuildingRequest.class))).thenAnswer(call -> {
            File pom = call.getArgument(0);
            ProjectBuildingRequest request = call.getArgument(1);
            if (BooleanUtils.and(new boolean[] { failsPreRead.test(pom), BooleanUtils.negate(request.isResolveDependencies()) })) {
                throw new ProjectBuildingException("com.example:" + pom.getParentFile().getName() + ":1.0", "a reactor BOM it imports is not registered yet", pom);
            }
            built.add(pom);
            MavenProject project = project(pom, modules.apply(pom));
            if (pomPackaged.test(pom)) {
                project.setPackaging("pom");
            }

            ProjectBuildingResult result = mock(ProjectBuildingResult.class);
            when(result.getProject()).thenReturn(project);
            return result;
        });

        ProjectBuildingRequest request = new DefaultProjectBuildingRequest();
        request.setRepositorySession(new DefaultRepositorySystemSession(_ -> false));
        request.setResolveDependencies(true);

        List<MavenProject> toReturn = Lists.newArrayList();
        assertTrue(new MavenReactorWalk(projectBuilder, null, null, new SystemStreamLog()).buildAndCollectModules(root, dir.toFile(), request, new RunArgs(), Optional.empty(), Optional.empty(), toReturn).isEmpty());
        return toReturn;
    }
    private static File pom(Path moduleDir, String artifactId, String modules) throws Exception {
        Files.createDirectories(moduleDir);
        Path toReturn = moduleDir.resolve("pom.xml");
        Files.writeString(toReturn, String.format("<project><modelVersion>4.0.0</modelVersion><groupId>com.example</groupId><artifactId>%s</artifactId><version>1.0</version>%s</project>",
                artifactId,
                modules), StandardCharsets.UTF_8);
        return toReturn.toFile();
    }
    private static MavenProject project(File pom, List<String> modules) {
        MavenProject toReturn = new MavenProject();
        toReturn.setFile(pom);
        toReturn.setGroupId("com.example");
        toReturn.setArtifactId(pom.getParentFile().getName());
        toReturn.setVersion("1.0");
        toReturn.getModel().setModules(Lists.newArrayList(modules));
        return toReturn;
    }
}
