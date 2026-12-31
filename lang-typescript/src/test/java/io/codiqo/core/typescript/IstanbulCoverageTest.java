package io.codiqo.core.typescript;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.eclipse.collections.api.map.primitive.IntObjectMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.codiqo.api.coverage.LineCoverage;
import io.codiqo.api.coverage.LineCoverage.Status;

class IstanbulCoverageTest {
    @Test
    void aLineHasTheHitsOfTheStatementThatStartsOnItAndItsBranches(@TempDir Path directory) throws IOException {
        Path report = Files.writeString(directory.resolve("coverage-final.json"), """
                {"/w/a.ts": {
                  "statementMap": {"0": {"start": {"line": 2}}, "1": {"start": {"line": 3}}, "2": {"start": {"line": 3}}, "3": {"start": {"line": 5}}},
                  "s": {"0": 4, "1": 0, "2": 2, "3": 0},
                  "branchMap": {"0": {"loc": {"start": {"line": 2}}}, "1": {"loc": {"start": {"line": 4}}}},
                  "b": {"0": [4, 0], "1": [0, 2]}}}
                """);

        IntObjectMap<LineCoverage> lines = IstanbulCoverage.read(report.toFile()).get("/w/a.ts");

        assertEquals(new LineCoverage(Status.PARTIAL, 4, 1, 1), lines.get(2));
        assertEquals(new LineCoverage(Status.COVERED, 2, 0, 0), lines.get(3));
        assertEquals(new LineCoverage(Status.EMPTY, 0, 1, 1), lines.get(4), "a condition inside a component's markup is a branch of no line of its own");
        assertEquals(new LineCoverage(Status.MISSED, 0, 0, 0), lines.get(5));
        assertEquals(4, lines.size());
    }
}
