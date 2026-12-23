package io.codiqo.submit.outcome;

import io.codiqo.api.ModuleSet;
import io.codiqo.submit.ModuleDependencies;
import io.codiqo.submit.SubmissionContext;

/**
 * The commit's build, as its build tool runs it: what a {@link CommitRun} needs that differs between Maven and Gradle.
 * Maven builds the commit in a fork when asked; Gradle built it before the analysis started and only reports what the
 * build did. Every method throws for a failure on Codiqo's side, which halts the project.
 */
public interface CommitBuild {
    /**
     * Checks the commit out where it is analysed, into the run's repository, and what closing it removes once the commit
     * is settled. Maven analyses a clone of the developer's repository, so their working tree stays as it was; Gradle
     * analyses the working tree its build ran in.
     */
    AutoCloseable checkout() throws Exception;
    /**
     * Builds the commit's production code. It is asked after the exclusion gates that need git alone, and a commit's
     * review starts once it passed, or once it failed on the author.
     */
    BuildVerdict compile() throws Exception;
    /**
     * The model of the commit's modules, built from the build that compiled, so the language server can import the work
     * tree before the tests run: the language server is then started once, for the review and for the analysis. A
     * failure here is the build's, as a test run's is.
     */
    BuildVerdict modules() throws Exception;
    /**
     * Readies the work tree for the language server's import until closed: what the import cannot read is set aside
     * while it imports, and given back before the tests build the work tree again.
     */
    AutoCloseable importable() throws Exception;
    /** runs the tests, beside the review; a run that measures coverage passes with the test run */
    BuildVerdict test() throws Exception;
    /**
     * The analysable modules of the built commit, the modules {@code codiqo.excludeProjects} left out, and the class
     * graph the modules share, which the run closes once the commit is analysed.
     */
    ModuleSet projects() throws Exception;
    /**
     * One project that owns every file of the work tree, for the source-only index of a commit whose build failed and
     * left no trustworthy model of its projects, and the directories of the modules {@code codiqo.excludeProjects} names,
     * which that index leaves out as the full analysis does.
     */
    ModuleSet sourceOnlyModules() throws Exception;
    /** what the build tool resolved each module's dependencies to; asked once the build has ended, whether or not it passed */
    ModuleDependencies dependencies();
    /** the assembled submission of a fully analysed commit, summarised in the build's log before it is sent */
    void printSummary(SubmissionContext ctx);
}
