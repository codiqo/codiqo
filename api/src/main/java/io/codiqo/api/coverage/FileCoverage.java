package io.codiqo.api.coverage;

import java.util.Optional;
import java.util.stream.IntStream;

/** One source file's coverage, as the language's coverage tool measured it. */
public interface FileCoverage {
    /** the lines the tool's report on the file spans or lists, which become the file's own coverage */
    IntStream lines();
    /**
     * Any line of the file, one outside {@link #lines} included, since a unit can reach past the last line that ran.
     * Empty when the tool says nothing of the line, as Istanbul does of a line no statement starts on. JaCoCo answers
     * for every line, and one without code is {@link LineCoverage.Status#EMPTY}.
     */
    Optional<LineCoverage> line(int number);
}
