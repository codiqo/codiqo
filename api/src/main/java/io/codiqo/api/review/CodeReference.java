package io.codiqo.api.review;

import lombok.Value;

/**
 * One place {@link CodeNavigation} found: a file relative to the work tree, or a library's class for code the build
 * reads from a dependency, with the line counted from 1, the code unit the place lies in when the language names it,
 * and the source there, one line for a call or the lines around a declaration.
 */
@Value
public class CodeReference {
    String place;
    int line;
    String member;
    String excerpt;
}
