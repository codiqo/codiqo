package io.codiqo.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.File;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.IntFunction;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import com.google.common.collect.ArrayListMultimap;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.Multimap;

import io.codiqo.api.IndexingSummary;
import io.codiqo.api.SourceLanguage;
import io.codiqo.api.code.CodeBlockInfo;
import io.codiqo.api.code.Finding;
import io.codiqo.api.code.SourceLocation;
import io.codiqo.api.coverage.CoverageExclusionReason;
import io.codiqo.api.coverage.ExcludedCoverageClass;
import io.codiqo.api.coverage.FileCoverage;
import io.codiqo.api.coverage.LanguageCoverage;
import io.codiqo.api.coverage.LineCoverage;
import io.codiqo.api.coverage.LineCoverage.Status;
import io.codiqo.api.diff.CommitAnalysis;
import io.codiqo.api.diff.FileAnalysis;
import io.codiqo.api.logging.Log;

class UnitAttributionTest {
    private static final SourceLanguage LANGUAGE = new SourceLanguage("go", List.of("fake"));
    private static final LineCoverage RAN = new LineCoverage(Status.COVERED, 3, 0, 0);
    private static final LineCoverage NO_CODE = new LineCoverage(Status.EMPTY, 0, 0, 0);

    private final File source = new File("a.fake");
    private final Map<Object, Map<Integer, LineCoverage>> lines = Maps.newHashMap();
    private final List<ExcludedCoverageClass> excluded = Lists.newArrayList();
    private final List<FileAnalysis> changed = Lists.newArrayList();
    private final IndexingSummary summary = IndexingSummary.builder().build();
    private final CommitAnalysis analysis = mock(CommitAnalysis.class);
    private final UnitAttribution attribution = new UnitAttribution(mock(Log.class), summary, analysis);

    @Test
    void aFindingGoesToEveryUnitThatHoldsAllItsLines() {
        CodeBlockInfo outer = unit(1, 20);
        CodeBlockInfo inner = unit(5, 10);
        CodeBlockInfo next = unit(21, 30);
        Finding within = finding(6, 7, 7);
        Finding acrossTheInner = finding(9, 11, 11);
        Finding acrossBoth = finding(20, 21, 21);
        Finding withoutLines = finding(-1, -1, -1);

        attachFindings(within, acrossTheInner, acrossBoth, withoutLines);

        assertEquals(List.of(within, acrossTheInner), outer.getFindings());
        assertEquals(List.of(within), inner.getFindings());
        assertEquals(List.of(), next.getFindings());
    }
    @Test
    void aFindingOwnedByItsFirstLineMayReachPastTheUnit() {
        CodeBlockInfo unit = unit(1, 10);
        Finding toTheEndOfTheFile = finding(10, 99, 10);

        attachFindings(toTheEndOfTheFile);

        assertEquals(List.of(toTheEndOfTheFile), unit.getFindings());
    }
    @Test
    void aUnitKeepsTheOrderTheLanguageReported() {
        CodeBlockInfo unit = unit(1, 10);
        Finding last = finding(8, 8, 8);
        Finding first = finding(2, 2, 2);

        attachFindings(last, first);

        assertEquals(List.of(last, first), unit.getFindings());
    }
    /** JaCoCo answers for every line, so a unit that reaches past the file's last line with code has those as empty */
    @Test
    void aUnitTakesEveryLineTheToolAnswersForAndAFileOnlyItsOwn() {
        CodeBlockInfo unit = unit(2, 4);
        FileAnalysis file = changed();

        attachCoverage(IntStream.rangeClosed(2, 3), number -> Optional.of(number == 2 ? RAN : NO_CODE));

        assertEquals(Map.of(2, RAN, 3, NO_CODE, 4, NO_CODE), lines.get(unit));
        assertEquals(Map.of(2, RAN, 3, NO_CODE), lines.get(file));
    }
    @Test
    void aLineTheToolSaysNothingOfStaysWithoutCoverage() {
        CodeBlockInfo unit = unit(2, 4);

        attachCoverage(IntStream.of(3, 9), number -> Optional.of(RAN).filter(_ -> number == 3 || number == 9));

        assertEquals(Map.of(3, RAN), lines.get(unit));
    }
    @Test
    void theClassesTheToolCannotSpeakForReachTheAnalysis() {
        ExcludedCoverageClass twice = new ExcludedCoverageClass("p.Twice", CoverageExclusionReason.DUPLICATE_FULLY_QUALIFIED_NAME);
        when(analysis.excludedCoverageClasses()).thenReturn(excluded);
        when(analysis.iterator()).thenAnswer(_ -> changed.iterator());

        attribution.attachCoverage(LANGUAGE, new LanguageCoverage(Map.of(), List.of(twice)));

        assertEquals(List.of(twice), excluded);
    }
    private void attachFindings(Finding... findings) {
        Multimap<File, Finding> reported = ArrayListMultimap.create();
        reported.putAll(source, List.of(findings));
        attribution.attachFindings(LANGUAGE, reported);
    }
    private void attachCoverage(IntStream reported, IntFunction<Optional<LineCoverage>> line) {
        when(analysis.excludedCoverageClasses()).thenReturn(excluded);
        when(analysis.iterator()).thenAnswer(_ -> changed.iterator());

        attribution.attachCoverage(LANGUAGE, new LanguageCoverage(Map.of(source, new FileCoverage() {
            @Override
            public IntStream lines() {
                return reported;
            }
            @Override
            public Optional<LineCoverage> line(int number) {
                return line.apply(number);
            }
        }), List.of()));
    }
    private CodeBlockInfo unit(int startLine, int endLine) {
        CodeBlockInfo toReturn = mock(CodeBlockInfo.class);
        when(toReturn.getLocation()).thenReturn(location(startLine, endLine));
        when(toReturn.getFindings()).thenReturn(Lists.newArrayList());
        doAnswer(call -> lines.computeIfAbsent(toReturn, _ -> Maps.newHashMap()).put(call.getArgument(0), call.getArgument(1))).when(toReturn).lineCoverage(anyInt(), any());
        summary.getBlocks().put(source, toReturn);
        return toReturn;
    }
    private FileAnalysis changed() {
        FileAnalysis toReturn = mock(FileAnalysis.class);
        when(toReturn.getFile()).thenReturn(source);
        doAnswer(call -> lines.computeIfAbsent(toReturn, _ -> Maps.newHashMap()).put(call.getArgument(0), call.getArgument(1))).when(toReturn).lineCoverage(anyInt(), any());
        changed.add(toReturn);
        return toReturn;
    }
    private static Finding finding(int startLine, int endLine, int lastAttributedLine) {
        Finding toReturn = mock(Finding.class);
        when(toReturn.getLocation()).thenReturn(location(startLine, endLine));
        when(toReturn.getLastAttributedLine()).thenReturn(lastAttributedLine);
        return toReturn;
    }
    private static SourceLocation location(int startLine, int endLine) {
        return SourceLocation.builder().startLine(startLine).endLine(endLine).build();
    }
}
