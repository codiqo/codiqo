package io.codiqo.gradle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import io.codiqo.gradle.model.DependencyData;
import io.codiqo.submit.ModuleDependencies.ModuleDependency;

class GradleModuleDependenciesTest {
    @Test
    void aDependencyKeepsItsCoordinateScopeAndWhetherItIsTransitive() {
        DependencyData guava = new DependencyData();
        guava.setGroupId("com.google.guava");
        guava.setArtifactId("guava");
        guava.setVersion("33.0");
        guava.setType("jar");
        guava.setCoordinate("com.google.guava:guava:jar:33.0");
        guava.setScope("runtime");
        guava.setTransitive(true);
        guava.setFilePath("guava-33.0.jar");
        GradleProjectWrapper module = new GradleProjectWrapper();
        module.setDependencies(List.of(guava));

        ModuleDependency sent = new GradleModuleDependencies().of(module).iterator().next();

        assertEquals(List.of("com.google.guava:guava:jar:33.0", "33.0"), List.of(sent.getDependency().getName(), sent.getDependency().getVersion()));
        assertEquals("guava", sent.getDependency().getMavenInfo().getArtifactId());
        assertEquals(List.of("com.google.guava:guava:jar:33.0", "runtime"), List.of(sent.getUsage().getId(), sent.getUsage().getScope()));
        assertTrue(sent.getUsage().getTransitive());
    }
}
