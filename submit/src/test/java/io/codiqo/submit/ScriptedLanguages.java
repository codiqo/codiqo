package io.codiqo.submit;

import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.apache.commons.lang3.time.StopWatch;

import com.google.common.collect.HashMultimap;

import io.codiqo.api.IndexingSummary;
import io.codiqo.api.LanguageProcessors;
import io.codiqo.api.LanguageSpec;
import io.codiqo.api.ModuleSet;
import io.codiqo.api.diff.CommitAnalysis;
import io.codiqo.api.review.CodeNavigation;

/**
 * The language processors of a run that starts no language server. They read none of the code, so a commit is indexed
 * empty and its submission carries its changed files and their diffs without a code unit. Each step a run asks of them
 * is appended to the steps the test reads, beside the steps its other fakes append, so a test sees the order of the run.
 */
public final class ScriptedLanguages implements LanguageProcessors {
    private final List<String> steps;
    private final Collection<String> extensions;
    private Optional<RuntimeException> importFailure = Optional.empty();

    /** @param extensions the files the processors read, which the exclusion gate after the delta looks for */
    public ScriptedLanguages(List<String> steps, Collection<String> extensions) {
        this.steps = Objects.requireNonNull(steps);
        this.extensions = List.copyOf(extensions);
    }
    /** the import of the work tree throws this, as a language server that could not import it does */
    public void failImport(RuntimeException failure) {
        importFailure = Optional.of(failure);
    }
    @Override
    public void load(ModuleSet modules) {
        steps.add("load");
    }
    @Override
    public void importWorkTree() {
        steps.add("import");
        if (importFailure.isPresent()) {
            throw importFailure.get();
        }
    }
    @Override
    public Optional<CodeNavigation> navigation() {
        return Optional.empty();
    }
    @Override
    public Collection<String> extensions() {
        return extensions;
    }
    @Override
    public IndexingSummary index(ModuleSet modules, CommitAnalysis analysis) {
        steps.add("index");
        return IndexingSummary.builder()
                .modules(modules)
                .blocks(HashMultimap.create())
                .totalFiles(List.of())
                .skippedFiles(List.of())
                .ignoredFiles(List.of())
                .took(StopWatch.create())
                .build();
    }
    @Override
    public void identifyAffectedSymbols(IndexingSummary summary, CommitAnalysis analysis) {
        steps.add("identify");
    }
    @Override
    public void collectAndCapture(IndexingSummary summary, CommitAnalysis analysis) {
        steps.add("capture");
    }
    @Override
    public void captureCopyPaste(IndexingSummary summary, CommitAnalysis analysis) {
    }
    @Override
    public void captureCoverage(IndexingSummary summary, CommitAnalysis analysis) {
    }
    @Override
    public void captureViolations(IndexingSummary summary, CommitAnalysis analysis) {
    }
    @Override
    public void captureIncomingCalls(IndexingSummary summary, CommitAnalysis analysis) {
    }
    @Override
    public void captureComplexity(IndexingSummary summary, CommitAnalysis analysis) {
    }
    @Override
    public Iterator<LanguageSpec> iterator() {
        return Collections.emptyIterator();
    }
    @Override
    public void close() {
        steps.add("close languages");
    }
}
