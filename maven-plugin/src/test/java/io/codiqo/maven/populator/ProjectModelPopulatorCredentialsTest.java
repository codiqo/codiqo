package io.codiqo.maven.populator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.apache.maven.artifact.Artifact;
import org.apache.maven.artifact.DefaultArtifact;
import org.apache.maven.artifact.handler.DefaultArtifactHandler;
import org.apache.maven.artifact.repository.ArtifactRepositoryPolicy;
import org.apache.maven.artifact.repository.MavenArtifactRepository;
import org.apache.maven.artifact.repository.layout.DefaultRepositoryLayout;
import org.apache.maven.plugin.logging.SystemStreamLog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.common.collect.Lists;

import io.codiqo.api.ModuleSet;
import io.codiqo.api.RunArgs;
import io.codiqo.client.model.DependencyModel;
import io.codiqo.maven.MavenProjectWrapper;
import io.codiqo.submit.SubmissionContext;

class ProjectModelPopulatorCredentialsTest {
    private static final String SECRET = "glcbt-secret";

    @TempDir
    Path tempDir;

    @Test
    void aDependencysRepositoryAndHomepageAreSentWithoutTheirCredentials() {
        DefaultArtifact artifact = new DefaultArtifact("com.example", "billing", "1.0", Artifact.SCOPE_COMPILE, "jar", null, new DefaultArtifactHandler("jar"));
        artifact.setRepository(new MavenArtifactRepository("private", "https://deployer:" + SECRET + "@repo.example/releases", new DefaultRepositoryLayout(),
                new ArtifactRepositoryPolicy(), new ArtifactRepositoryPolicy()));
        artifact.setDownloadUrl("https://deployer:" + SECRET + "@downloads.example/billing.jar");

        MavenProjectWrapper module = new MavenProjectWrapper();
        module.setId("demo:app");
        module.setBaseDirectory(tempDir.toFile());
        module.getArtifacts().put(artifact, tempDir.resolve("billing.jar").toFile());

        SubmissionContext ctx = context(new RunArgs(), ModuleSet.of(module));
        new ProjectModelPopulator(new SystemStreamLog(), Optional.empty()).accept(ctx);

        DependencyModel sent = ctx.getDependencyRegistryModel().getArtifacts().get(artifact.getId());
        assertEquals(URI.create("https://repo.example/releases"), sent.getRepositoryUrl());
        assertEquals(URI.create("https://downloads.example/billing.jar"), sent.getHomepage());
    }
    /** a remote URL that cannot be parsed is not cleaned by the parse, so the log line cleans it itself */
    @Test
    void aRemoteUrlThatCannotBeParsedIsLoggedWithoutItsCredentials() {
        RunArgs args = new RunArgs();
        args.setRemoteUrls(Set.of("https://ci-token:" + SECRET + "@git.example.com/%zz"));
        List<String> errors = Lists.newArrayList();
        SystemStreamLog log = new SystemStreamLog() {
            @Override
            public void error(CharSequence content) {
                errors.add(content.toString());
            }
            @Override
            public void error(CharSequence content, Throwable error) {
                errors.add(content + " " + error);
            }
        };

        SubmissionContext ctx = context(args, ModuleSet.of());
        new ProjectModelPopulator(log, Optional.empty()).accept(ctx);

        assertEquals(1, errors.size());
        assertTrue(errors.iterator().next().contains("https://git.example.com/%zz"), errors.toString());
        assertFalse(errors.iterator().next().contains(SECRET), errors.toString());
        assertTrue(ctx.getProjectModel().getRepositoryUrls().isEmpty());
    }
    private SubmissionContext context(RunArgs args, ModuleSet modules) {
        return SubmissionContext.create(args, modules, null, null, tempDir, null, "demo:app", "app", null, List.of());
    }
}
