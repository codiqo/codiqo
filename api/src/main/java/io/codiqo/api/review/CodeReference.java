package io.codiqo.api.review;

import org.apache.commons.lang3.StringUtils;

import lombok.AllArgsConstructor;
import lombok.Value;
import lombok.With;

/**
 * One place {@link CodeNavigation} found: a file relative to the work tree, or a library's class for code the build
 * reads from a dependency, with the line counted from 1, the code unit the place lies in when the language names it,
 * and the source there, one line for a call or the lines around a declaration. The note says what a reader of the place
 * must know, such as that the declaration itself was not found; it is empty for a place that is what was asked for.
 */
@Value
@AllArgsConstructor
public class CodeReference {
    String place;
    int line;
    String member;
    String excerpt;

    @With
    String note;

    public CodeReference(String place, int line, String member, String excerpt) {
        this(place, line, member, excerpt, StringUtils.EMPTY);
    }
}
