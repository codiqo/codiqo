package io.codiqo.maven;

import java.io.File;
import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Set;

import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.logging.Log;
import org.apache.maven.settings.Settings;
import org.apache.maven.settings.SettingsUtils;
import org.apache.maven.settings.io.xpp3.SettingsXpp3Writer;
import org.eclipse.aether.repository.RemoteRepository;

import lombok.experimental.UtilityClass;

/**
 * The settings.xml the language server's Maven import (m2e) is started with. m2e resolves in a process of its own and
 * reads ~/.m2/settings.xml unless it is handed a file, so neither a -s or -gs file nor -Dmaven.repo.local reaches it.
 *
 * <p>The file must EXTEND the session's settings rather than replace them: jdt.ls treats userSettings as the whole user
 * configuration, and the mirrors, servers and registry properties in them exist precisely because m2e is a separate
 * process — drop them and a project whose POMs declare ${artifact.registry.url} has no way to interpolate or reach that
 * repository, which leaves the work tree without Java projects and every caller lookup empty. The session's effective
 * settings are already the merge of global and user files, so they are copied and the local repository overridden.
 *
 * <p>On Maven 3 the settings a session hands a plugin are an adapter over the running request: its local repository is
 * read from the request, its mirrors are the request's own list and its profiles are rebuilt on every read, and a clone
 * of it is the same adapter. Edited directly, the file named the session's local repository in place of the one given,
 * kept every repository m2e cannot transport, and the mirrors removed went missing from the running build too.
 * SettingsUtils.copySettings makes plain settings of it, and their clone is a deep copy.
 */
@UtilityClass
public class LanguageServerMavenSettings {
    /**
     * protocols the language server's resolver can actually transport, read off the two transporters Maven ships:
     * FileTransporter accepts "file", HttpTransporter accepts "http" and "https", both by equalsIgnoreCase on
     * RemoteRepository.getProtocol(). WagonTransporter would accept more, but only for wagons registered in that
     * process — which is precisely what m2e lacks, so it cannot be counted on.
     */
    private static final Set<String> M2E_TRANSPORTABLE_PROTOCOLS = Set.of("file", "http", "https");

    /**
     * The settings for the language server of a commit's forked build, naming the local repository the fork built into:
     * its private one when the time machine pinned the commit's snapshots, the session's otherwise. The fork reads the
     * user's settings in a process of its own and evaluates their profiles itself, without the host's -P or -D, so the
     * profiles are copied as they are and the language server evaluates them as the fork did.
     */
    public File ofForkedBuild(MavenSession session, File localRepository, Log log) throws IOException {
        return write(SettingsUtils.copySettings(session.getSettings()).clone(), localRepository, log);
    }
    /**
     * The settings for the language server of a session that is itself the analysed build (analyze-uncommitted-changes).
     * The run's -P !id reaches the language server only through this file, so the ids it deactivated are taken off the
     * active ones and the settings profiles of those ids are left out; a POM profile of such an id that its POM
     * activates by default cannot be switched off from a settings file. Every other profile keeps its conditions, which
     * the language server evaluates per module as Maven does, in its own process: a condition on a -D property of the
     * session's command line or on the JDK can come out differently there.
     *
     * <p>Maven's own decisions cannot be written instead. A settings file states a profile active for every module or
     * for none, while Maven decides per module (a file condition, the packaging property), so a profile active in some
     * modules either reached the others with its properties and repositories or was missing where the build had it.
     */
    public File ofSession(MavenSession session, File localRepository, Log log) throws IOException {
        Settings settings = SettingsUtils.copySettings(session.getSettings()).clone();

        List<String> deactivated = session.getRequest().getInactiveProfiles();
        settings.getActiveProfiles().removeAll(deactivated);
        settings.getProfiles().removeIf(profile -> deactivated.contains(profile.getId()));
        return write(settings, localRepository, log);
    }
    private File write(Settings settings, File localRepository, Log log) throws IOException {
        File settingsFile = Files.createTempFile("codiqo-m2-settings-", ".xml").toFile();
        settingsFile.deleteOnExit();

        /**
         * m2e gets the settings with the local repository redirected, and online even when the session ran offline (-o)
         * since the language server keeps its import online (JdtLspClient), because it must be able to fetch what the
         * build did not happen to leave behind — plugin descriptors read for lifecycle mapping, a parent reached before
         * the POM's own <repositories>. Denying it that produces a workspace with no Java project at all, which is the
         * zero-callers failure this file exists to remove. Snapshot pinning does not depend on the network being closed:
         * a pinned private repository holds one timestamp per snapshot in freshly written maven-metadata, and
         * updateSnapshots stays off, so m2e resolves the pins the fork built against.
         *
         * Repositories m2e cannot transport are dropped rather than passed through. Aether ships http/https/file
         * only, and a URL like artifactregistry:// is served by a .mvn/extensions.xml wagon that m2e never loads;
         * left in, every resolution through it fails and the import collapses. Dropping them costs nothing it
         * could have used, and the copy keeps the mirrors and credentials for the ones it can.
         */
        settings.setLocalRepository(localRepository.getAbsolutePath());
        settings.setOffline(false);
        settings.getMirrors().removeIf(mirror -> isUntransportableByM2e(mirror.getUrl()));
        settings.getProfiles().forEach(profile -> {
            profile.getRepositories().removeIf(repository -> isUntransportableByM2e(repository.getUrl()));
            profile.getPluginRepositories().removeIf(repository -> isUntransportableByM2e(repository.getUrl()));
        });

        /**
         * the writer declares the copy's model encoding, which is that of the file the settings were read from, while
         * the bytes below are always UTF-8: a settings file read as UTF-16 would be declared UTF-16 and unreadable to m2e
         */
        settings.setModelEncoding(StandardCharsets.UTF_8.name());
        try (Writer writer = Files.newBufferedWriter(settingsFile.toPath(), StandardCharsets.UTF_8)) {
            new SettingsXpp3Writer().write(writer, settings);
        }
        /**
         * the copy carries the session's server credentials, so the file is restricted to this user. On POSIX
         * Files.createTempFile creates it owner-only before anything is written (File.createTempFile follows the umask,
         * which left the credentials readable by every local user until the permissions below were set). The owner
         * grant is attempted whatever the deny returned: leaving the file unreadable by its owner too would stop the
         * language server reading its own settings. Warned rather than thrown because Windows and FAT/CIFS mounts
         * cannot deny read at all.
         */
        boolean deniedForAll = settingsFile.setReadable(false, false);
        if (BooleanUtils.negate(settingsFile.setReadable(true, true))) {
            log.warn("could not grant owner read on " + settingsFile.getAbsolutePath()
                    + ", which the language server has to read — its permissions are whatever the filesystem left");
        } else if (BooleanUtils.negate(deniedForAll)) {
            log.warn("could not restrict permissions on " + settingsFile.getAbsolutePath()
                    + ", which carries the session's server credentials — the filesystem does not support it");
        }
        return settingsFile;
    }
    /**
     * Aether parses the protocol with a regex that also understands compound schemes such as dav:http, so the
     * repository is built and asked rather than the URL being split on "://" — a naive split misreads those and
     * returns the whole string for a URL with no scheme at all.
     */
    private boolean isUntransportableByM2e(String url) {
        String protocol = new RemoteRepository.Builder("probe", "default", url).build().getProtocol();
        return BooleanUtils.negate(M2E_TRANSPORTABLE_PROTOCOLS.contains(StringUtils.lowerCase(protocol)));
    }
}
