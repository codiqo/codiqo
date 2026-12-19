package io.codiqo.api;

import java.io.Closeable;
import java.io.IOException;
import java.util.Collection;
import java.util.Optional;

import io.codiqo.api.diff.CommitAnalysis;
import io.codiqo.api.review.CodeNavigation;

public interface LanguageProcessors extends LanguageServerProjectImporter, Iterable<LanguageSpec>, Closeable {
    Collection<String> extensions();
    /** each language's {@link LanguageSpec#importWorkTree} */
    void importWorkTree();
    /** each loaded language's {@link LanguageSpec#navigation}, asked by the extension of the file a question names; empty when none has one */
    Optional<CodeNavigation> navigation();
    IndexingSummary index(ModuleSet modules, CommitAnalysis analysis) throws IOException;
    void identifyAffectedSymbols(IndexingSummary summary, CommitAnalysis analysis) throws IOException;
    void collectAndCapture(IndexingSummary summary, CommitAnalysis analysis) throws IOException;

    void captureCopyPaste(IndexingSummary summary, CommitAnalysis analysis) throws IOException;
    void captureCoverage(IndexingSummary summary, CommitAnalysis analysis) throws IOException;
    void captureViolations(IndexingSummary summary, CommitAnalysis analysis) throws IOException;
    void captureIncomingCalls(IndexingSummary summary, CommitAnalysis analysis) throws IOException;
    void captureComplexity(IndexingSummary summary, CommitAnalysis analysis) throws IOException;
}
