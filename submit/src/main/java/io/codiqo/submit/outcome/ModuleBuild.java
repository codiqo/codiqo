package io.codiqo.submit.outcome;

import java.util.List;

import lombok.EqualsAndHashCode;
import lombok.Value;

/**
 * How one module's build went, as the build tool reported it: its id and directory, whether it compiles nothing of its
 * own (a Maven module of pom or bom packaging; a configured Gradle project that schedules no task that compiles and
 * leaves no JVM compile task out, a JVM project the build does not reach included, whose source directories are modules
 * of their own), whether its files configure other modules (a parent POM or a BOM, a Gradle project with subprojects,
 * an included build), the absolute paths its build reads, every module that builds on it, how its build ended, and the
 * output of each compilation of it that failed on compile errors its compiler reported in full, which is empty when it
 * failed in any other way.
 *
 * <p>
 * A module is one by its id, which is unique in its build: the paths a Gradle project reads can run to thousands, and a
 * set of modules that hashed them all on every insert took time growing with their square.
 */
@Value
@EqualsAndHashCode(onlyExplicitlyIncluded = true)
public class ModuleBuild {
    @EqualsAndHashCode.Include
    String id;

    String basedir;
    boolean aggregator;
    boolean parent;
    List<String> inputs;
    List<String> downstream;
    Result result;
    List<String> compilerOutputs;

    /** how a module's build ended; UNCHECKED built without its compiler being able to fail */
    public enum Result {
        SUCCEEDED,
        UNCHECKED,
        FAILED,
        NOT_BUILT
    }
}
