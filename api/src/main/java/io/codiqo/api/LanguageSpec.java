package io.codiqo.api;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

import com.google.common.collect.Multimap;

import io.codiqo.api.code.CodeBlockInfo;
import io.codiqo.api.code.Finding;
import io.codiqo.api.code.ParsedSources;
import io.codiqo.api.code.PreviousRevision;
import io.codiqo.api.coverage.LanguageCoverage;
import io.codiqo.api.diff.AffectedSymbolInfo;
import io.codiqo.api.diff.CommitAnalysis;
import io.codiqo.api.review.CodeNavigation;
import net.sourceforge.pmd.lang.Language;

public interface LanguageSpec extends Closeable {
    /** the language as PMD knows it, which its copy-paste detection reads */
    Language lang();
    boolean supportsCpd();
    /**
     * The files the copy-paste detection has to read to find every clone that touches a changed unit, or empty when it has
     * to read them all. A language that names them gives up the project's duplication percentage, which only a run over
     * every file can state, and must name every file that holds a copy of changed code.
     */
    default Optional<List<Path>> copyPasteScope(List<Path> files, CommitAnalysis analysis) throws IOException {
        return Optional.empty();
    }
    /**
     * Imports the work tree into the language's model of the code, which {@link #navigation} answers from. It reads only
     * the work tree, so a build can run it before its tests, and {@link #load} then reuses the import.
     */
    default void importWorkTree() {}
    /** everything the analysis asks the language: the import, unless {@link #importWorkTree} already ran, then the projects the build described */
    default void load(ModuleSet modules) {}
    /** the language's answers about its symbols, once the work tree was imported; empty for a language without them */
    default Optional<CodeNavigation> navigation() {
        return Optional.empty();
    }
    ParsedSources parse(ProjectSpec owner, Collection<File> files) throws IOException;
    Multimap<File, CodeBlockInfo> parseRemoved(ProjectSpec owner, Collection<PreviousRevision> revisions) throws IOException;
    /**
     * The unit a block becomes in the commit's analysis, one the commit changed or removed. The block is one this
     * language's {@link #parse} or {@link #parseRemoved} returned. Each call makes a new unit, which the analysis keeps:
     * the callers found later are added to that one.
     */
    AffectedSymbolInfo symbol(CodeBlockInfo block);
    /**
     * What the language's coverage tool measured in the build, by file and line, with no file when nothing was measured.
     * The analysis gives the lines to the units.
     *
     * @param changed the commit's files, which the language may name when it warns of coverage it cannot give
     */
    LanguageCoverage coverage(IndexingSummary summary, Collection<File> changed) throws IOException;
    /**
     * What the language's static-analysis tools found in the project's files, each file's findings in the order the
     * submission lists them. The analysis gives each to the units that hold it ({@link Finding#getLastAttributedLine}).
     */
    Multimap<File, Finding> findings(IndexingSummary summary) throws IOException;
    void captureIncomingCalls(IndexingSummary summary, CommitAnalysis analysis) throws IOException;
}
