package io.codiqo.maven;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.apache.maven.artifact.Artifact;
import org.apache.maven.artifact.DefaultArtifact;
import org.apache.maven.artifact.handler.DefaultArtifactHandler;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.logging.SystemStreamLog;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.codiqo.api.RunArgs;

/**
 * the source jars the language server hangs on are purged from the repository it reads: on a commit the time machine
 * pinned, the fork's private repository, which the session does not resolve from
 */
class SourceJarPurgeTest {
    private static final String SOURCES_JAR = "org/scala-lang/scala-library/2.13.16/scala-library-2.13.16-sources.jar";

    @TempDir
    Path tempDir;

    @Test
    void theSourceJarIsPurgedFromTheRepositoryTheLanguageServerReads() throws Exception {
        Path sessionRepository = tempDir.resolve("session");
        Path privateRepository = tempDir.resolve("private");
        Path inSession = sourceJar(sessionRepository);
        Path inPrivate = sourceJar(privateRepository);

        MavenSession session = mock(MavenSession.class, RETURNS_DEEP_STUBS);
        when(session.getRepositorySession().getLocalRepositoryManager().getRepository().getBasedir()).thenReturn(sessionRepository.toFile());
        when(session.getRepositorySession().getLocalRepositoryManager().getPathForLocalArtifact(any())).thenReturn(SOURCES_JAR);

        MavenProject project = new MavenProject();
        project.setArtifacts(Set.of(new DefaultArtifact("org.scala-lang", "scala-library", "2.13.16", Artifact.SCOPE_COMPILE, "jar", null, new DefaultArtifactHandler("jar"))));

        /** a purge drops the JDT shared index of the version it names: a version of its own keeps this machine's index */
        RunArgs args = mock(RunArgs.class);
        when(args.effectiveJdtlsVersion()).thenReturn("source-jar-purge-test-" + UUID.randomUUID());

        MavenProjects.purgeNonJavaSourceJars(new SystemStreamLog(), session, privateRepository.toFile(), "org.scala-lang", args, List.of(project));

        assertFalse(Files.exists(inPrivate), "the source jar the language server would read is gone");
        assertTrue(Files.exists(inSession), "the session's repository, which the language server does not read, is left alone");
    }
    private static Path sourceJar(Path repository) throws Exception {
        Path toReturn = repository.resolve(SOURCES_JAR);
        Files.createDirectories(toReturn.getParent());
        Files.writeString(toReturn, "sources");
        return toReturn;
    }
}
