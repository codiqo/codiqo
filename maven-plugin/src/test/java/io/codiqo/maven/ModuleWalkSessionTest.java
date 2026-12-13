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
import java.util.List;
import java.util.function.Function;

import org.apache.maven.project.DefaultProjectBuildingRequest;
import org.apache.maven.project.MavenProject;
import org.apache.maven.project.ProjectBuilder;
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
        SubmitCommitAnalysisMojo mojo = new SubmitCommitAnalysisMojo();
        mojo.projectBuilder = mock(ProjectBuilder.class);
        when(mojo.projectBuilder.build(any(File.class), any(ProjectBuildingRequest.class))).thenAnswer(call -> {
            ProjectBuildingRequest request = call.getArgument(1);
            if (request.isResolveDependencies()) {
                moduleSessions.add(request.getRepositorySession());
                moduleCaches.add(request.getRepositorySession().getCache());
            }
            ProjectBuildingResult result = mock(ProjectBuildingResult.class);
            when(result.getProject()).thenReturn(project(call.getArgument(0), List.of()));
            return result;
        });

        DefaultRepositorySystemSession testRun = new DefaultRepositorySystemSession(handler -> false);
        ProjectBuildingRequest request = new DefaultProjectBuildingRequest();
        request.setRepositorySession(testRun);
        request.setResolveDependencies(true);

        List<MavenProject> collected = Lists.newArrayList();
        assertTrue(mojo.buildAndCollectModules(root, dir.toFile(), request, new RunArgs(), collected).isEmpty());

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
        SubmitCommitAnalysisMojo mojo = new SubmitCommitAnalysisMojo();
        mojo.projectBuilder = mock(ProjectBuilder.class);
        when(mojo.projectBuilder.build(any(File.class), any(ProjectBuildingRequest.class))).thenAnswer(call -> {
            File pom = call.getArgument(0);
            built.add(pom);
            ProjectBuildingResult result = mock(ProjectBuildingResult.class);
            when(result.getProject()).thenReturn(project(pom, pom.equals(toolsPom) ? List.of("cli") : List.of()));
            return result;
        });

        ProjectBuildingRequest request = new DefaultProjectBuildingRequest();
        request.setRepositorySession(new DefaultRepositorySystemSession(handler -> false));
        request.setResolveDependencies(true);

        List<MavenProject> collected = Lists.newArrayList();
        assertTrue(mojo.buildAndCollectModules(root, dir.toFile(), request, new RunArgs(), collected).isEmpty());

        assertTrue(built.contains(toolsPom), "the entry names the POM file itself");
        assertEquals(List.of(tools.resolve("cli/pom.xml").toFile()), collected.stream().map(MavenProject::getFile).toList(),
                "its own modules are read from the directory that holds it");
    }
    /**
     * Codiqo tells modules apart by their directories, so a module named by a POM file in its aggregator's directory
     * would claim the aggregator's files, and excluding it would exclude them all: it is left out, and its siblings are not
     */
    @Test
    void aModuleSharingItsAggregatorsDirectoryIsLeftOut() throws Exception {
        MavenProject root = project(pom(dir, "root", "<modules><module>pom-shade.xml</module><module>a</module></modules>"), List.of("pom-shade.xml", "a"));
        Files.writeString(dir.resolve("pom-shade.xml"), "<project/>", StandardCharsets.UTF_8);
        pom(dir.resolve("a"), "a", "");

        List<MavenProject> collected = walk(root, pom -> List.of(), Lists.newArrayList());
        assertEquals(List.of(dir.resolve("a/pom.xml").toFile()), collected.stream().map(MavenProject::getFile).toList());
    }
    /**
     * Which of two modules in one directory is analysed does not depend on the order the aggregator lists them in: the
     * directory's own pom.xml is walked, its modules included, and the variant named by its file is left out
     */
    @Test
    void aVariantListedFirstLeavesTheDirectorysOwnModuleWalked() throws Exception {
        MavenProject root = project(pom(dir, "root", "<modules><module>tools/pom-java21.xml</module><module>tools</module></modules>"),
                List.of("tools/pom-java21.xml", "tools"));
        File toolsPom = pom(dir.resolve("tools"), "tools", "<modules><module>cli</module></modules>");
        Files.writeString(dir.resolve("tools/pom-java21.xml"), "<project/>", StandardCharsets.UTF_8);
        pom(dir.resolve("tools/cli"), "cli", "");

        List<File> built = Lists.newArrayList();
        List<MavenProject> collected = walk(root, pom -> pom.equals(toolsPom) ? List.of("cli") : List.of(), built);
        assertEquals(List.of(dir.resolve("tools/cli/pom.xml").toFile()), collected.stream().map(MavenProject::getFile).toList());
        assertTrue(built.contains(dir.resolve("tools/pom-java21.xml").toFile()),
                "the reactor still reads the variant left out of the analysis, so a sibling depending on it resolves its classes");
    }
    /** a pom.xml only an inactive profile lists is not built by Maven, so it does not displace the variant Maven builds */
    @Test
    void theActiveVariantIsWalkedBesideAPomXmlMavenDoesNotBuild() throws Exception {
        pom(dir, "root", "<modules><module>tools/pom-java21.xml</module></modules><profiles><profile><id>old</id><modules><module>tools</module></modules></profile></profiles>");
        MavenProject root = project(dir.resolve("pom.xml").toFile(), List.of("tools/pom-java21.xml"));
        pom(dir.resolve("tools"), "tools", "");
        Files.writeString(dir.resolve("tools/pom-java21.xml"), "<project/>", StandardCharsets.UTF_8);

        List<MavenProject> collected = walk(root, pom -> List.of(), Lists.newArrayList());
        assertEquals(List.of(dir.resolve("tools/pom-java21.xml").toFile()), collected.stream().map(MavenProject::getFile).toList());
    }
    /** a module named by a file outside its aggregator's directory can land in another POM's directory, the root's included */
    @Test
    void aModuleNamedByAFileInTheRootsDirectoryFromASubModuleIsLeftOut() throws Exception {
        MavenProject root = project(pom(dir, "root", "<modules><module>sub</module></modules>"), List.of("sub"));
        File subPom = pom(dir.resolve("sub"), "sub", "<modules><module>../pom-tools.xml</module><module>lib</module></modules>");
        Files.writeString(dir.resolve("pom-tools.xml"), "<project/>", StandardCharsets.UTF_8);
        pom(dir.resolve("sub/lib"), "lib", "");

        List<MavenProject> collected = walk(root, pom -> pom.equals(subPom) ? List.of("../pom-tools.xml", "lib") : List.of(), Lists.newArrayList());
        assertEquals(List.of(dir.resolve("sub/lib/pom.xml").toFile()), collected.stream().map(MavenProject::getFile).toList());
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
        SubmitCommitAnalysisMojo mojo = new SubmitCommitAnalysisMojo();
        mojo.projectBuilder = mock(ProjectBuilder.class);
        when(mojo.projectBuilder.build(any(File.class), any(ProjectBuildingRequest.class))).thenAnswer(call -> {
            File pom = call.getArgument(0);
            built.add(pom);
            ProjectBuildingResult result = mock(ProjectBuildingResult.class);
            when(result.getProject()).thenReturn(project(pom, modules.apply(pom)));
            return result;
        });

        ProjectBuildingRequest request = new DefaultProjectBuildingRequest();
        request.setRepositorySession(new DefaultRepositorySystemSession(handler -> false));
        request.setResolveDependencies(true);

        List<MavenProject> toReturn = Lists.newArrayList();
        assertTrue(mojo.buildAndCollectModules(root, dir.toFile(), request, new RunArgs(), toReturn).isEmpty());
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
