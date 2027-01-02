package io.codiqo.core;

import java.io.File;
import java.util.Collection;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.Optional;

import com.google.common.collect.Multimap;

import io.codiqo.api.IndexingSummary;
import io.codiqo.api.SourceLanguage;
import io.codiqo.api.code.CodeBlockInfo;
import io.codiqo.api.code.Finding;
import io.codiqo.api.code.SourceLocation;
import io.codiqo.api.coverage.FileCoverage;
import io.codiqo.api.coverage.LanguageCoverage;
import io.codiqo.api.coverage.LineCoverage;
import io.codiqo.api.diff.CommitAnalysis;
import io.codiqo.api.diff.FileAnalysis;
import io.codiqo.api.logging.Log;
import lombok.RequiredArgsConstructor;

/**
 * Gives what a language's tools reported, by file and line, to the units and files of the analysis. A language only
 * reads its tools' reports; which unit a line or a finding belongs to is decided here, the same way for each of them.
 */
@RequiredArgsConstructor
public class UnitAttribution {
    private final Log log;
    private final IndexingSummary summary;
    private final CommitAnalysis analysis;

    /**
     * Covers every unit of the project, not just those the commit changed, so quality gates and reporting can speak for
     * the whole project, and each file the commit changed.
     */
    public void attachCoverage(SourceLanguage language, LanguageCoverage coverage) {
        analysis.excludedCoverageClasses().addAll(coverage.getExcludedClasses());

        Map<File, FileCoverage> files = coverage.getFiles();
        int units = 0;
        int coveredUnits = 0;
        for (Entry<File, FileCoverage> entry : files.entrySet()) {
            for (CodeBlockInfo block : summary.getBlocks().get(entry.getKey())) {
                units++;
                if (attachLines(block, entry.getValue())) {
                    coveredUnits++;
                }
            }
        }

        int matched = 0;
        int unmatched = 0;
        for (FileAnalysis file : analysis) {
            FileCoverage covered = files.get(file.getFile());
            if (Objects.nonNull(covered)) {
                matched++;
                covered.lines().forEach(number -> covered.line(number).ifPresent(line -> file.lineCoverage(number, line)));
            } else if (file.isExtension(language)) {
                unmatched++;
            }
        }

        log.info("%s coverage: %d files, %d/%d of their code blocks have covered lines; %d of the commit's files matched, %d unmatched",
                language.getWireId(), files.size(), coveredUnits, units, matched, unmatched);
    }
    /** attaches each finding to every unit that holds its lines, a nested unit and the units around it alike, in the order the language reported them */
    public void attachFindings(SourceLanguage language, Multimap<File, Finding> findings) {
        int attached = 0;
        for (Entry<File, Collection<Finding>> entry : findings.asMap().entrySet()) {
            File file = entry.getKey();
            for (Finding finding : entry.getValue()) {
                SourceLocation reported = finding.getLocation();
                int lastLine = finding.getLastAttributedLine();
                for (CodeBlockInfo block : summary.getBlocks().get(file)) {
                    SourceLocation unit = block.getLocation();
                    if (unit.getStartLine() <= reported.getStartLine() && lastLine <= unit.getEndLine()) {
                        block.getFindings().add(finding);
                        attached++;
                        if (analysis.isPresent(file, block)) {
                            log.info("detected %s finding for %s : line(%d:%d-%d:%d)  %s ( %s )",
                                    finding.getTool(),
                                    block,
                                    reported.getStartLine(),
                                    reported.getStartColumn(),
                                    reported.getEndLine(),
                                    reported.getEndColumn(),
                                    finding.getRuleId(),
                                    finding.getMessage());
                        }
                    }
                }
            }
        }
        log.info("%s findings: %d reported, %d attached to code blocks", language.getWireId(), findings.size(), attached);
    }
    /** whether any line of the unit ran */
    private static boolean attachLines(CodeBlockInfo block, FileCoverage coverage) {
        SourceLocation location = block.getLocation();

        boolean toReturn = false;
        for (int number = location.getStartLine(); number <= location.getEndLine(); number++) {
            Optional<LineCoverage> line = coverage.line(number);
            if (line.isPresent()) {
                block.lineCoverage(number, line.get());
                toReturn |= line.get().getHits() > 0;
            }
        }
        return toReturn;
    }
}
