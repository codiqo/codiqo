package io.codiqo.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.apache.commons.io.FileUtils;
import org.apache.maven.execution.DefaultMavenExecutionRequest;
import org.apache.maven.execution.DefaultMavenExecutionResult;
import org.apache.maven.execution.MavenExecutionRequest;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Profile;
import org.apache.maven.model.Repository;
import org.apache.maven.plugin.logging.SystemStreamLog;
import org.apache.maven.settings.Mirror;
import org.apache.maven.settings.Server;
import org.apache.maven.settings.Settings;
import org.apache.maven.settings.io.xpp3.SettingsXpp3Reader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * the settings file the language server's Maven import reads in place of ~/.m2/settings.xml, written from the settings
 * a Maven session hands a plugin: on Maven 3 an adapter over the running request, whose profiles are rebuilt on every
 * read and whose mirrors are the request's own list
 */
class LanguageServerMavenSettingsTest {
    private static final String REGISTRY = "artifactregistry://europe-maven.pkg.dev/example/maven";
    private static final String NEXUS = "https://nexus.example.test/repository/maven-public";

    @TempDir
    Path tempDir;

    /**
     * the session's settings reach the server as the build used them, with the local repository named, online, and
     * without the repositories it cannot transport (a wagon a build extension registers is never loaded by m2e) or the
     * settings profiles the run deactivated
     */
    @Test
    void theSessionsSettingsAreWrittenWithTheLocalRepositoryAndWithoutWhatM2eCannotTransport() throws Exception {
        File localRepository = tempDir.resolve("repository").toFile();

        File written = LanguageServerMavenSettings.write(session(request()), localRepository, new SystemStreamLog());
        try {
            Settings read;
            try (Reader reader = Files.newBufferedReader(written.toPath(), StandardCharsets.UTF_8)) {
                read = new SettingsXpp3Reader().read(reader);
            }

            assertEquals(localRepository.getAbsolutePath(), read.getLocalRepository());
            assertFalse(read.isOffline());
            assertEquals(List.of(NEXUS), read.getMirrors().stream().map(Mirror::getUrl).toList());
            assertEquals("deployer", read.getServer("nexus").getUsername());

            assertEquals(List.of("registry"), read.getProfiles().stream().map(org.apache.maven.settings.Profile::getId).toList());
            org.apache.maven.settings.Profile profile = read.getProfiles().iterator().next();
            assertEquals(List.of(NEXUS), profile.getRepositories().stream().map(org.apache.maven.settings.Repository::getUrl).toList());
            assertEquals(List.of(), profile.getPluginRepositories());
            assertEquals(List.of("registry"), read.getActiveProfiles());
        } finally {
            FileUtils.forceDelete(written);
        }
    }
    /** a copy is written: the running session still resolves with every mirror and repository it was started with */
    @Test
    void theRunningSessionIsLeftAsItWas() throws Exception {
        MavenExecutionRequest request = request();

        File written = LanguageServerMavenSettings.write(session(request), tempDir.resolve("repository").toFile(), new SystemStreamLog());
        FileUtils.forceDelete(written);

        assertEquals(List.of(REGISTRY, NEXUS), request.getMirrors().stream().map(Mirror::getUrl).toList());
        assertEquals(List.of(REGISTRY, NEXUS), request.getProfiles().iterator().next().getRepositories().stream().map(Repository::getUrl).toList());
        assertEquals(List.of(REGISTRY), request.getProfiles().iterator().next().getPluginRepositories().stream().map(Repository::getUrl).toList());
        assertEquals(List.of("registry", "corp"), request.getActiveProfiles());
        assertEquals(List.of("corp"), request.getInactiveProfiles());
        assertTrue(request.isOffline());
    }
    @SuppressWarnings("deprecation")
    private static MavenSession session(MavenExecutionRequest request) {
        return new MavenSession(null, null, request, new DefaultMavenExecutionResult());
    }
    private static MavenExecutionRequest request() {
        MavenExecutionRequest toReturn = new DefaultMavenExecutionRequest();
        toReturn.addMirror(mirror("registry-mirror", REGISTRY));
        toReturn.addMirror(mirror("nexus", NEXUS));

        Server server = new Server();
        server.setId("nexus");
        server.setUsername("deployer");
        server.setPassword("secret");
        toReturn.addServer(server);

        Profile profile = new Profile();
        profile.setId("registry");
        profile.addRepository(repository("registry", REGISTRY));
        profile.addRepository(repository("nexus", NEXUS));
        profile.addPluginRepository(repository("registry-plugins", REGISTRY));
        toReturn.addProfile(profile);
        toReturn.addActiveProfile("registry");

        /** a profile the settings activate and the run switched off with -P !corp */
        Profile corp = new Profile();
        corp.setId("corp");
        corp.addRepository(repository("corp", "https://corp.example.test/maven"));
        toReturn.addProfile(corp);
        toReturn.addActiveProfile("corp");
        toReturn.addInactiveProfile("corp");

        toReturn.setOffline(true);
        return toReturn;
    }
    private static Mirror mirror(String id, String url) {
        Mirror toReturn = new Mirror();
        toReturn.setId(id);
        toReturn.setUrl(url);
        toReturn.setMirrorOf("*");
        return toReturn;
    }
    private static Repository repository(String id, String url) {
        Repository toReturn = new Repository();
        toReturn.setId(id);
        toReturn.setUrl(url);
        return toReturn;
    }
}
