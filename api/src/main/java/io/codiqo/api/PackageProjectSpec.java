package io.codiqo.api;

import java.io.File;
import java.util.Optional;

/** A package of a package manager's workspace (npm, pnpm, yarn): the directory of a manifest and every file below it. */
public interface PackageProjectSpec extends ProjectSpec {
    /** the report the project's own linter wrote for the commit's changed files, absent when it did not run */
    Optional<File> lintReport();
    @Override
    default String coverageTool() {
        return "istanbul";
    }
}
