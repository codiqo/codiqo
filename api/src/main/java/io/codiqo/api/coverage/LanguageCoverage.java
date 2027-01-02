package io.codiqo.api.coverage;

import java.io.File;
import java.util.List;
import java.util.Map;

import org.apache.commons.lang3.tuple.ImmutablePair;

/** What a language's coverage tool measured in the whole build: the covered files, and the classes it cannot speak for. */
public final class LanguageCoverage extends ImmutablePair<Map<File, FileCoverage>, List<ExcludedCoverageClass>> {
    public LanguageCoverage(Map<File, FileCoverage> files, List<ExcludedCoverageClass> excludedClasses) {
        super(files, excludedClasses);
    }
    public Map<File, FileCoverage> getFiles() {
        return getLeft();
    }
    public List<ExcludedCoverageClass> getExcludedClasses() {
        return getRight();
    }
}
