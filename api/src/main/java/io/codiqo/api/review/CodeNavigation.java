package io.codiqo.api.review;

import java.io.IOException;

/**
 * What a language's own model of the code answers about one symbol, where a text search can only guess: who calls a
 * method, what refers to a type, a field or a constant, what implements or overrides it, and where it is declared, a
 * library's code at the version the build resolves included. The review's agents ask it through tools beside their shell, so the review knows no language;
 * a language module supplies it once its language server has imported the work tree.
 *
 * <p>
 * A symbol is named the way an agent sees it: the path of a file relative to the work tree, a line of that file
 * counted from 1, and the symbol's name as written on that line, alone or after its dotted qualifier, at its
 * declaration or at one of its uses. Each method throws {@link IllegalArgumentException} with a message the agent can
 * act on when the file, the line or the name on it cannot be placed.
 */
public interface CodeNavigation {
    /** the code units that call the method or constructor, each at the line of its call */
    CodeAnswer callers(String path, int line, String symbol) throws IOException;
    /** every place that refers to the symbol, a type, a field, a constant, a constructor or a method */
    CodeAnswer references(String path, int line, String symbol) throws IOException;
    /** the types and methods that implement or override the type or method */
    CodeAnswer implementations(String path, int line, String symbol) throws IOException;
    /**
     * Where the symbol is declared, each with the source around its declaration. A symbol the file does not hold is
     * looked for by its name on the classpath of the file's module, its libraries and test code included: a type by its name, a type's member
     * as {@code Type.member} ({@link CodeAnswer#isByName}). An agent that has read one declaration asks for the next one
     * from there, a supertype or another member of a library's class, which no line of the repository writes.
     */
    CodeAnswer definitions(String path, int line, String symbol) throws IOException;
}
