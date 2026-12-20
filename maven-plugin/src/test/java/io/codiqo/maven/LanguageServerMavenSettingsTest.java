package io.codiqo.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.File;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.Strings;
import org.apache.maven.execution.DefaultMavenExecutionRequest;
import org.apache.maven.execution.DefaultMavenExecutionResult;
import org.apache.maven.execution.MavenExecutionRequest;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Activation;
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
     * a fork's settings reach the server with the local repository named, online, without the repositories it cannot
     * transport (a wagon a build extension registers is never loaded by m2e), and with every settings profile as the
     * user's settings define it: the fork evaluated them itself, without the host's -P !corp
     */
    @Test
    void aForkedBuildsSettingsKeepTheProfilesTheForkEvaluated() throws Exception {
        File localRepository = tempDir.resolve("repository").toFile();

        Settings read = written(LanguageServerMavenSettings.ofForkedBuild(session(request()), localRepository, new SystemStreamLog()));

        assertEquals(localRepository.getAbsolutePath(), read.getLocalRepository());
        assertFalse(read.isOffline());
        assertEquals(List.of(NEXUS), read.getMirrors().stream().map(Mirror::getUrl).toList());
        assertEquals("deployer", read.getServer("nexus").getUsername());

        assertEquals(List.of("registry", "corp", "property", "proto"), profileIds(read));
        assertEquals(List.of("registry", "corp", "it"), read.getActiveProfiles());

        org.apache.maven.settings.Profile registry = read.getProfiles().iterator().next();
        assertEquals(List.of(NEXUS), registry.getRepositories().stream().map(org.apache.maven.settings.Repository::getUrl).toList());
        assertEquals(List.of(), registry.getPluginRepositories());
    }
    /**
     * the session's settings reach the server without the profile the run deactivated with -P !corp and without the
     * POM profile id it deactivated with -P !it, while every other profile keeps its conditions for the server to
     * evaluate per module
     */
    @Test
    void aSessionsSettingsLeaveOutWhatTheRunDeactivated() throws Exception {
        File localRepository = tempDir.resolve("repository").toFile();

        Settings read = written(LanguageServerMavenSettings.ofSession(session(request()), localRepository, new SystemStreamLog()));

        assertEquals(localRepository.getAbsolutePath(), read.getLocalRepository());
        assertFalse(read.isOffline());
        assertEquals(List.of("registry", "property", "proto"), profileIds(read));
        assertEquals(List.of("registry"), read.getActiveProfiles());
        assertEquals("useMirror", read.getProfilesAsMap().get("property").getActivation().getProperty().getName());
        assertEquals("proto/.marker", read.getProfilesAsMap().get("proto").getActivation().getFile().getExists());
    }
    /** a copy is written: the running session still resolves with every mirror and repository it was started with */
    @Test
    void theRunningSessionIsLeftAsItWas() throws Exception {
        MavenExecutionRequest request = request();
        MavenSession session = session(request);

        FileUtils.forceDelete(LanguageServerMavenSettings.ofForkedBuild(session, tempDir.resolve("repository").toFile(), new SystemStreamLog()));
        FileUtils.forceDelete(LanguageServerMavenSettings.ofSession(session, tempDir.resolve("repository").toFile(), new SystemStreamLog()));

        assertEquals(List.of(REGISTRY, NEXUS), request.getMirrors().stream().map(Mirror::getUrl).toList());
        assertEquals(List.of(REGISTRY, NEXUS), request.getProfiles().iterator().next().getRepositories().stream().map(Repository::getUrl).toList());
        assertEquals(List.of(REGISTRY), request.getProfiles().iterator().next().getPluginRepositories().stream().map(Repository::getUrl).toList());
        assertEquals(List.of("registry", "corp", "property", "proto"), request.getProfiles().stream().map(Profile::getId).toList());
        assertEquals(List.of("registry", "corp", "it"), request.getActiveProfiles());
        assertEquals(List.of("corp", "it"), request.getInactiveProfiles());
        assertEquals(List.of("useMirror"), request.getProfiles().stream()
                .filter(profile -> profile.getId().equals("property"))
                .map(profile -> profile.getActivation().getProperty().getName())
                .toList());
        assertTrue(request.isOffline());
    }
    /** the bytes are UTF-8, so the declaration says UTF-8 whatever encoding the settings were read in */
    @Test
    void theFileDeclaresTheEncodingItIsWrittenIn() throws Exception {
        Settings readAsUtf16 = new Settings();
        readAsUtf16.setModelEncoding(StandardCharsets.UTF_16.name());
        MavenSession session = mock(MavenSession.class);
        when(session.getSettings()).thenReturn(readAsUtf16);

        File written = LanguageServerMavenSettings.ofForkedBuild(session, tempDir.resolve("repository").toFile(), new SystemStreamLog());
        try {
            assertTrue(Strings.CS.startsWith(Files.readString(written.toPath(), StandardCharsets.UTF_8), "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"));
        } finally {
            FileUtils.forceDelete(written);
        }
    }
    private static Settings written(File written) throws Exception {
        try (Reader reader = Files.newBufferedReader(written.toPath(), StandardCharsets.UTF_8)) {
            return new SettingsXpp3Reader().read(reader);
        } finally {
            FileUtils.forceDelete(written);
        }
    }
    private static List<String> profileIds(Settings settings) {
        return settings.getProfiles().stream().map(org.apache.maven.settings.Profile::getId).toList();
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

        Profile registry = new Profile();
        registry.setId("registry");
        registry.addRepository(repository("registry", REGISTRY));
        registry.addRepository(repository("nexus", NEXUS));
        registry.addPluginRepository(repository("registry-plugins", REGISTRY));
        toReturn.addProfile(registry);
        toReturn.addActiveProfile("registry");

        /** a profile the settings activate and the run switched off with -P !corp */
        Profile corp = new Profile();
        corp.setId("corp");
        corp.addRepository(repository("corp", "https://corp.example.test/maven"));
        toReturn.addProfile(corp);
        toReturn.addActiveProfile("corp");
        toReturn.addInactiveProfile("corp");

        /** a POM profile the settings activate by name and the run switched off with -P !it */
        toReturn.addActiveProfile("it");
        toReturn.addInactiveProfile("it");

        /** a profile activated by a property the session was started with (-DuseMirror), which the server does not see */
        Activation byProperty = new Activation();
        byProperty.setProperty(new org.apache.maven.model.ActivationProperty());
        byProperty.getProperty().setName("useMirror");
        Profile property = new Profile();
        property.setId("property");
        property.setActivation(byProperty);
        property.addRepository(repository("mirror", "https://mirror.example.test/maven"));
        toReturn.addProfile(property);

        /** a profile with a file condition, which Maven evaluates per module */
        toReturn.addProfile(byFile("proto"));

        toReturn.setOffline(true);
        return toReturn;
    }
    private static Profile byFile(String id) {
        Activation activation = new Activation();
        activation.setFile(new org.apache.maven.model.ActivationFile());
        activation.getFile().setExists(id + "/.marker");

        Profile toReturn = new Profile();
        toReturn.setId(id);
        toReturn.setActivation(activation);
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
