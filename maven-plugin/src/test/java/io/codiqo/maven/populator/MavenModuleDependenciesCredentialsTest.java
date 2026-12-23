package io.codiqo.maven.populator;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.net.URI;
import java.nio.file.Path;
import java.util.Optional;

import org.apache.maven.artifact.Artifact;
import org.apache.maven.artifact.DefaultArtifact;
import org.apache.maven.artifact.handler.DefaultArtifactHandler;
import org.apache.maven.artifact.repository.ArtifactRepositoryPolicy;
import org.apache.maven.artifact.repository.MavenArtifactRepository;
import org.apache.maven.artifact.repository.layout.DefaultRepositoryLayout;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.codiqo.client.model.DependencyModel;
import io.codiqo.maven.MavenProjectWrapper;

class MavenModuleDependenciesCredentialsTest {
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
        module.getArtifacts().put(artifact, tempDir.resolve("billing.jar").toFile());

        DependencyModel sent = new MavenModuleDependencies(Optional.empty()).of(module).iterator().next().getDependency();
        assertEquals(URI.create("https://repo.example/releases"), sent.getRepositoryUrl());
        assertEquals(URI.create("https://downloads.example/billing.jar"), sent.getHomepage());
    }
}
