package io.codiqo.submit.outcome;

import java.util.List;

import org.apache.commons.lang3.tuple.ImmutablePair;

import com.google.common.collect.Lists;

import io.codiqo.client.model.CompileErrorModel;

/**
 * What a failed build's compilation tells the server: every compile error of the commit's own build attempt, empty
 * unless the build failed on nothing but errors the build tool could read in full, and whether every module that can see
 * a file the commit changed built, so the commit's changes compiled wherever they are visible. The errors go to the
 * server either way, since a commit's errors are what a later commit's are compared with, the commit that broke the build
 * included; only a commit whose changes compiled can be held as one that inherited its break.
 */
public final class CompileFailure extends ImmutablePair<List<CompileErrorModel>, Boolean> {
    private static final long serialVersionUID = 1L;

    public CompileFailure(List<CompileErrorModel> errors, boolean changesCompiled) {
        super(errors, changesCompiled);
    }
    public List<CompileErrorModel> getErrors() {
        return getLeft();
    }
    public boolean isChangesCompiled() {
        return getRight();
    }
    /** a failure that tells nothing about compilation: Gradle's, a timeout, a test run, or a list that is not whole */
    public static CompileFailure none() {
        return new CompileFailure(Lists.newArrayList(), false);
    }
}
