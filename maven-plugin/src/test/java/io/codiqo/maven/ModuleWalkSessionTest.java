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
