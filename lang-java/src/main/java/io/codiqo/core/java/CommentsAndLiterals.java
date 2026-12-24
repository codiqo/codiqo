package io.codiqo.core.java;

import java.util.Set;

import org.apache.commons.lang3.CharUtils;

import lombok.RequiredArgsConstructor;

/**
 * Blanks the comments and the literals of a source text, so that what is left is code. Every line keeps its length, and
 * so every offset its meaning. The languages differ in what they allow:
 * <ul>
 * <li>Kotlin and Scala nest block comments, Java and Groovy end one at the first <code>*&#47;</code>;</li>
 * <li>a string can hold code in <code>${...}</code>, with quotes and braces of its own, in Kotlin, in Groovy's double
 * quotes and in a Scala string with a prefix such as {@code s"..."};</li>
 * <li>in such a Scala string {@code $$} is a dollar sign, and opens no code;</li>
 * <li>a single quote opens a string in Groovy, a character elsewhere, and in Scala a symbol without a closing quote.</li>
 * </ul>
 *
 * Groovy's strings between slashes are not told apart from divisions, and stay.
 */
@RequiredArgsConstructor
public class CommentsAndLiterals {
    private static final Set<String> NESTING_COMMENTS = Set.of(SourceTextDeclarations.KOTLIN, SourceTextDeclarations.SCALA);
    private static final int TRIPLE = 3;
    /** the shortest escaped character, <code>'\n'</code>, closes here; the quote of <code>'\''</code> comes before */
    private static final int ESCAPED_CHARACTER_END = 3;

    private final String text;
    private final String language;

    public String blanked() {
        StringBuilder toReturn = new StringBuilder(text);
        int at = 0;
        while (at < text.length()) {
            int end = skipped(at);
            if (text.charAt(at) != '`') {
                for (int blank = at; blank < end; blank++) {
                    if (text.charAt(blank) != CharUtils.LF) {
                        toReturn.setCharAt(blank, ' ');
                    }
                }
            }
            at = Math.max(end, at + 1);
        }
        return toReturn.toString();
    }
    /** the end of the comment, the literal or the name in backticks that starts here; the same offset for any other code */
    private int skipped(int at) {
        if (text.startsWith("//", at)) {
            return orEnd(text.indexOf(CharUtils.LF, at));
        }
        if (text.startsWith("/*", at)) {
            return commentEnd(at);
        }
        return switch (text.charAt(at)) {
            case '"' -> stringEnd(at);
            case '\'' -> SourceTextDeclarations.GROOVY.equals(language) ? stringEnd(at) : characterEnd(at);
            case '`' -> Math.max(at, text.indexOf('`', at + 1) + 1);
            default -> at;
        };
    }
    private int commentEnd(int start) {
        int open = 1;
        int at = start + 2;
        while (at < text.length()) {
            if (text.startsWith("*/", at)) {
                open--;
                at += 2;
                if (open == 0) {
                    return at;
                }
            } else if (NESTING_COMMENTS.contains(language) && text.startsWith("/*", at)) {
                open++;
                at += 2;
            } else {
                at++;
            }
        }
        return at;
    }
    private int stringEnd(int start) {
        String quote = text.substring(start, start + 1);
        String three = quote.repeat(TRIPLE);
        boolean triple = text.startsWith(three, start);
        String closing = triple ? three : quote;
        boolean escapes = !triple || SourceTextDeclarations.GROOVY.equals(language);
        boolean holdsCode = holdsCode(start);

        int at = start + closing.length();
        while (at < text.length()) {
            if (text.startsWith(closing, at)) {
                at += closing.length();
                /** quotes in front of the closing three belong to the string: {@code """say "hi""""} */
                while (triple && text.startsWith(quote, at)) {
                    at++;
                }
                return at;
            }
            if (!triple && text.charAt(at) == CharUtils.LF) {
                return at;
            }

            if (escapes && text.charAt(at) == '\\') {
                at += 2;
            } else if (holdsCode && SourceTextDeclarations.SCALA.equals(language) && text.startsWith("$$", at)) {
                at += 2;
            } else if (holdsCode && text.startsWith("${", at)) {
                at = embeddedCodeEnd(at + 2);
            } else {
                at++;
            }
        }
        return text.length();
    }
    private boolean holdsCode(int quote) {
        return switch (language) {
            case SourceTextDeclarations.KOTLIN -> true;
            case SourceTextDeclarations.GROOVY -> text.charAt(quote) == '"';
            case SourceTextDeclarations.SCALA -> quote > 0 && Character.isJavaIdentifierPart(text.charAt(quote - 1));
            default -> false;
        };
    }
    private int embeddedCodeEnd(int start) {
        int open = 1;
        int at = start;
        while (at < text.length() && open > 0) {
            int end = skipped(at);
            if (end > at) {
                at = end;
                continue;
            }
            if (text.charAt(at) == '{') {
                open++;
            } else if (text.charAt(at) == '}') {
                open--;
            }
            at++;
        }
        return at;
    }
    private int characterEnd(int start) {
        if (text.startsWith("\\", start + 1)) {
            return orEnd(text.indexOf('\'', start + ESCAPED_CHARACTER_END) + 1);
        }
        if (text.startsWith("'", start + 2)) {
            return start + ESCAPED_CHARACTER_END;
        }
        return start;
    }
    private int orEnd(int offset) {
        return offset <= 0 ? text.length() : offset;
    }
}
