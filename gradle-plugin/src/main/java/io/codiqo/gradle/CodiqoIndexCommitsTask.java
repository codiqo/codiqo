package io.codiqo.gradle;

import java.io.File;
import java.io.IOException;
import java.util.Optional;

import org.apache.commons.lang3.StringUtils;
import org.eclipse.jgit.lib.Repository;
import org.gradle.api.DefaultTask;
import org.gradle.api.Project;
import org.gradle.api.tasks.TaskAction;

import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.Log;
import io.codiqo.submit.CommitIndexRun;
import io.codiqo.submit.HttpCodiqoServer;
import io.codiqo.submit.SourceHiding;
import io.codiqo.submit.auth.CodiqoCredential;
import io.codiqo.submit.auth.CodiqoCredentials;
import io.codiqo.util.JGit;

/**
 * The Gradle entry point of the commit index ({@link CommitIndexRun}); the output file drives the per-commit submit loop.
 * Without an API key or a stored browser login there is no server to ask, and every commit of the window is written.
 */
public class CodiqoIndexCommitsTask extends DefaultTask {
    private static final String INDEX_OUTPUT_RELATIVE_PATH = "codiqo/indexed-commits.txt";

    @TaskAction
    public void index() throws Exception {
        Project root = getProject().getRootProject();
        CodiqoExtension ext = getProject().getExtensions().getByType(CodiqoExtension.class);

        /**
         * The commits are chosen by the same settings the analysis reads (branches, author emails, first parent), from
         * the extension as well as -P, so the index never lists a commit the analysis would then filter out.
         */
        RunArgs args = GradleSettings.runArgs(GradleSettings.of(getProject(), ext));
        Log log = new GradleLifecycleLog(getLogger());
        String projectCode = root.getGroup() + ":" + root.getName();

        try (Repository repo = JGit.openRepository(root.getProjectDir())) {
            CommitIndexRun.builder()
                    .repository(repo)
                    .args(args)
                    .projectCode(projectCode)
                    .projectName(root.getName())
                    .server(resolveCredential(ext, log).map(credential -> new HttpCodiqoServer(GradleSettings.text(getProject(), "codiqo.apiUrl", ext.getApiUrl()),
                            GradleSettings.text(getProject(), "codiqo.resourceUrl", ext.getResourceUrl()), () -> credential, args.getConnectTimeout().toSeconds(),
                            args.getReadTimeout().toSeconds(), projectCode, sourceHiding(root, ext), log)))
                    .outputFile(resolveOutputFile(root, ext).toPath())
                    .metadataFile(resolveMetadataFile(root, ext).toPath())
                    .log(log)
                    .build()
                    .run();
        }
    }
    /** a configured key, else the stored browser login; never the browser, which an index run has nobody to answer */
    private Optional<CodiqoCredential> resolveCredential(CodiqoExtension ext, Log log) throws IOException {
        return CodiqoCredentials.resolve(
                GradleSettings.text(getProject(), "codiqo.apiKey", ext.getApiKey()),
                GradleSettings.text(getProject(), "codiqo.authUrl", ext.getAuthUrl()),
                GradleSettings.text(getProject(), "codiqo.resourceUrl", ext.getResourceUrl()),
                false,
                log);
    }
    private File resolveMetadataFile(Project root, CodiqoExtension ext) {
        String override = GradleSettings.text(getProject(), "codiqo.indexMetadataFile", ext.getIndexMetadataFile());
        if (StringUtils.isNotBlank(override)) {
            return new File(override);
        }
        return new File(root.getLayout().getBuildDirectory().getAsFile().get(), "codiqo/index-metadata.properties");
    }
    private File resolveOutputFile(Project root, CodiqoExtension ext) {
        String override = GradleSettings.text(getProject(), "codiqo.indexOutputFile", ext.getIndexOutputFile());
        if (StringUtils.isNotBlank(override)) {
            return new File(override);
        }
        return new File(root.getLayout().getBuildDirectory().getAsFile().get(), INDEX_OUTPUT_RELATIVE_PATH);
    }
    /** read as the analysis reads it ({@link GradleModelCollector}): only a hidden run needs the key */
    private static SourceHiding sourceHiding(Project root, CodiqoExtension ext) {
        if (GradleSettings.flag(root, "codiqo.sourceHidden", ext.isSourceHidden())) {
            return SourceHiding.of(true, GradleModelCollector.resolveSourceHashKey(root, ext));
        }
        return SourceHiding.NONE;
    }
}
