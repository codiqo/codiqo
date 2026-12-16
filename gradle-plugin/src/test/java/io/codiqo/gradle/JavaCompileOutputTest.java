package io.codiqo.gradle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.common.base.Joiner;

import io.codiqo.client.model.CompileErrorModel;

class JavaCompileOutputTest {
    private static final String APP = "app/src/main/java/p/app/App.java";
    private static final String HEADER = "Compilation failed; see the compiler output below.";
    private static final String FILE = "{file}";

    @TempDir
    Path workTree;

    @TempDir
    Path elsewhere;

    private Path app;
    private Path root;

    @BeforeEach
    void createSources() throws IOException {
        app = workTree.resolve(APP);
        Files.createDirectories(app.getParent());
        Files.writeString(app, "package p.app;\n", StandardCharsets.UTF_8);
        root = workTree.toRealPath();
    }
    /** javac's output as Gradle 9.9.3 reported it for a JavaCompile run with -Xlint:all, with a note javac adds to some */
    @Test
    void readsEveryErrorWithoutItsSourceLineAndLeavesTheWarningsOut() throws IOException {
        String message = output(app,
                "{file}:23: error: cannot find symbol",
                "class Broken extends Missing {}",
                "                     ^",
                "  symbol: class Missing",
                "{file}:9: error: cannot find symbol",
                "        return Api.missing() + undefined;",
                "                  ^",
                "  symbol:   method missing()",
                "  location: class Api",
                "{file}:9: error: cannot find symbol",
                "        return Api.missing() + undefined;",
                "                               ^",
                "  symbol:   variable undefined",
                "  location: class App",
                "{file}:15: warning: [rawtypes] found raw type: List",
                "        List raw = Arrays.asList(1);",
                "        ^",
                "  missing type arguments for generic class List<E>",
                "  where E is a type-variable:",
                "    E extends Object declared in interface List",
                "{file}:17: error: incompatible types: inference variable T has incompatible bounds",
                "        List<Integer> l = Arrays.asList(\"a\");",
                "                                       ^",
                "    equality constraints: Integer",
                "    lower bounds: String",
                "  where T is a type-variable:",
                "    T extends Object declared in method <T>asList(T...)",
                "{file}:18: error: method take in class App cannot be applied to given types;",
                "        take(1, 2);",
                "        ^",
                "  required: String",
                "  found:    int,int",
                "  reason: actual and formal argument lists differ in length",
                "Note: Some messages have been simplified; recompile with -Xdiags:verbose to get full output",
                "5 errors",
                "1 warning");

        List<CompileErrorModel> errors = JavaCompileOutput.parse(message, root).orElseThrow();
        assertEquals(List.of(23, 9, 9, 17, 18), errors.stream().map(CompileErrorModel::getLine).toList());
        assertTrue(errors.stream().map(CompileErrorModel::getPath).allMatch(APP::equals), errors.toString());
        assertEquals(List.of(
                "cannot find symbol\nsymbol: class Missing",
                "cannot find symbol\nsymbol:   method missing()\nlocation: class Api",
                "cannot find symbol\nsymbol:   variable undefined\nlocation: class App",
                "incompatible types: inference variable T has incompatible bounds\nequality constraints: Integer\nlower bounds: String\n"
                        + "where T is a type-variable:\nT extends Object declared in method <T>asList(T...)",
                "method take in class App cannot be applied to given types;\nrequired: String\nfound:    int,int\n"
                        + "reason: actual and formal argument lists differ in length"),
                errors.stream().map(CompileErrorModel::getMessage).toList());
        assertNull(errors.iterator().next().getColumn(), "javac's output gives no column, only a caret under the source line");
    }
    /** a labelled statement reads like a warning, but the caret under it says it is the error's source line */
    @Test
    void aSourceLineIsReadAsOneWhateverItSays() throws IOException {
        String message = output(app,
                "{file}:4: error: cannot find symbol",
                "warning: for (;;) { use(missing); }",
                "                        ^",
                "  symbol:   variable missing",
                "1 error");

        List<CompileErrorModel> errors = JavaCompileOutput.parse(message, root).orElseThrow();
        assertEquals(List.of("cannot find symbol\nsymbol:   variable missing"), errors.stream().map(CompileErrorModel::getMessage).toList());
    }
    /** an annotation processor's note placed in a file has a source line and a caret too, and is left out with them */
    @Test
    void aNoteAnAnnotationProcessorPlacedInAFileIsLeftOut() throws IOException {
        String message = output(app,
                "{file}:3: Note: generated a builder for App",
                "public class App {",
                "       ^",
                "{file}:4: error: cannot find symbol",
                "    Missing missing;",
                "    ^",
                "  symbol:   class Missing",
                "Note: Some input files use unchecked or unsafe operations.",
                "1 error");

        List<CompileErrorModel> errors = JavaCompileOutput.parse(message, root).orElseThrow();
        assertEquals(List.of("cannot find symbol\nsymbol:   class Missing"), errors.stream().map(CompileErrorModel::getMessage).toList());
    }
    /** javac places a warning about a class file in a jar in that file alone, with no line, as javac 25 prints it */
    @Test
    void aWarningAboutAClassFileIsLeftOut() throws IOException {
        String message = output(app,
                "/repo/b.jar(/p/B.class): warning: [classfile] Cannot find annotation method 'value()' in type 'A': class file for p.A not found",
                "{file}:5: error: incompatible types: String cannot be converted to int",
                "    int broken = \"x\";",
                "                 ^",
                "1 error",
                "1 warning");

        List<CompileErrorModel> errors = JavaCompileOutput.parse(message, root).orElseThrow();
        assertEquals(List.of("incompatible types: String cannot be converted to int"), errors.stream().map(CompileErrorModel::getMessage).toList());
    }
    /** an annotation processor's message can hold a blank line, which is left out, as Maven's reader leaves it out */
    @Test
    void aBlankLineIsLeftOut() throws IOException {
        String message = output(app,
                "{file}:5: error: [Mapper] Unmapped target property: \"name\".",
                StringUtils.EMPTY,
                "  Occurs in the mapping of type A to B.",
                "1 error");

        List<CompileErrorModel> errors = JavaCompileOutput.parse(message, root).orElseThrow();
        assertEquals(List.of("[Mapper] Unmapped target property: \"name\".\nOccurs in the mapping of type A to B."), errors.stream().map(CompileErrorModel::getMessage).toList());
    }
    /** a source line of whitespace is still the line above its caret, so neither error takes in the caret */
    @Test
    void aBlankSourceLineKeepsItsCaret() throws IOException {
        String message = output(app,
                "{file}:5: error: ';' expected",
                StringUtils.SPACE.repeat(4),
                "    ^",
                "{file}:9: error: cannot find symbol",
                "    x();",
                "    ^",
                "2 errors");

        List<CompileErrorModel> errors = JavaCompileOutput.parse(message, root).orElseThrow();
        assertEquals(List.of("';' expected", "cannot find symbol"), errors.stream().map(CompileErrorModel::getMessage).toList());
    }
    /** Gradle 8.9 names no error in the failure, so the build sends none */
    @Test
    void aFailureThatOnlyPointsAtTheConsoleHasNoErrors() throws IOException {
        assertTrue(JavaCompileOutput.parse("Compilation failed; see the compiler error output for details.", root).isEmpty());
        assertTrue(JavaCompileOutput.parse(StringUtils.EMPTY, root).isEmpty());
    }
    /** a count that is not the number of errors read, or none at all, means the list was not read in full */
    @Test
    void anOutputWhoseCountDiffersFromTheErrorsReadHasNoErrors() throws IOException {
        assertTrue(JavaCompileOutput.parse(output(app, "{file}:4: error: cannot find symbol", "  symbol:   variable missing", "2 errors"), root).isEmpty());
        assertTrue(JavaCompileOutput.parse(output(app, "{file}:4: error: cannot find symbol", "  symbol:   variable missing"), root).isEmpty());
    }
    /** an error that cannot be compared by its file, or a line in no form javac prints in English, leaves the output unread */
    @Test
    void anErrorThatCannotBePlacedLeavesTheOutputUnread() throws IOException {
        assertTrue(JavaCompileOutput.parse(output(app, "error: warnings found and -Werror specified", "1 error"), root).isEmpty());
        assertTrue(JavaCompileOutput.parse(output(app, "{file}:4: Fehler: Symbol nicht gefunden", "1 Fehler"), root).isEmpty());

        Path outside = elsewhere.resolve("Outside.java");
        Files.writeString(outside, "class Outside {}\n", StandardCharsets.UTF_8);
        assertTrue(JavaCompileOutput.parse(output(outside, "{file}:1: error: cannot find symbol", "1 error"), root).isEmpty());
    }
    private static String output(Path file, String... lines) {
        return Joiner.on(StringUtils.LF).join(Stream.concat(Stream.of(HEADER), Stream.of(lines).map(line -> Strings.CS.replace(line, FILE, file.toString()))).toList());
    }
}
