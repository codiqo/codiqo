package io.codiqo.lang.config;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import lombok.experimental.UtilityClass;

/**
 * Whether a file says, in the comments above its first line of code, that a tool wrote it. Only those comments count: a
 * script that writes such a header into other files holds the same words in a string, and it is somebody's work.
 */
@UtilityClass
public class GeneratedHeader {
    private static final Pattern LEADING_COMMENTS = Pattern.compile("\\A\\uFEFF?(?:#![^\\n]*\\n)?(?:\\s++|//[^\\n]*+|/\\*(?:[^*]|\\*(?!/))*+\\*/)*+");
    /**
     * The words must state that this file is generated: the marker tools agreed on, a line that begins with it or says it
     * of the file, or one that also forbids editing. A comment describing a generator ("Generates the barrel files") or a generated value
     * ("Auto-generated ids are negative", "Auto-generated API keys expire") is not a header, and neither is a package named {@code @generated/client}: taken for
     * one, it would leave a whole file somebody wrote out of the score.
     */
    private static final Pattern MARKER = Pattern.compile(
            "@generated(?![\\w/-])"
                    + "|^\\W*this (?:file|code|module) (?:is|was|has been) (?:auto-?|automatically )generated\\b"
                    + "|^\\W*(?:auto-?|automatically )generated(?: (?:by|from|using|with|on \\d+|(?:(?:api|graphql|typescript) )*(?:files?|code|types?|typings|definitions?|clients?|schemas?|bindings?))\\b|[ \\t]*(?:[^\\w\\s]|$))"
                    + "|\\bgenerated\\b.*\\bdo not (?:edit|modify|change)\\b",
            Pattern.CASE_INSENSITIVE | Pattern.MULTILINE);

    public boolean isPresent(String content) {
        Matcher comments = LEADING_COMMENTS.matcher(content);
        return comments.find() && MARKER.matcher(comments.group()).find();
    }
}
