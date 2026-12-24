package io.codiqo.core.java;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import javax.tools.ToolProvider;

import org.apache.commons.io.FileUtils;
import org.apache.commons.io.FilenameUtils;
import org.apache.commons.lang3.StringUtils;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import org.slf4j.event.Level;
import io.codiqo.api.BuildTool;
import io.codiqo.api.ModuleSet;
import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.Log;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.api.review.CodeReference;
import io.codiqo.jdtls.JdtLspProjectImporter;
import io.codiqo.util.Fetch;

/**
 * Asks a real jdt.ls for declarations in a library written in Scala and Kotlin whose source jar is attached. The
 * library's classes are compiled from Java and name the Scala and Kotlin files as their sources, as those compilers do,
 * so the test needs neither compiler.
 *
 * <p>
 * All tests share one server, which takes seconds to start. jdt.ls fails on a source it cannot read only when it is
 * first asked for the class, so every test that depends on such a failure asks about classes no other test names. The
 * tests can then run in any order.
 */
class ForeignSourceNavigationTest {
    private static final String COUNTER_FILE = "src/com/example/Counter.java";
    private static final String DESK_FILE = "src/com/example/Desk.java";
    private static final int DESK_LINE = 3;
    /** for a name Counter does not hold, which is looked for on the classpath from whatever line is asked */
    private static final int ANY_LINE = 1;
    private static final String CLASSPATH = """
            <?xml version="1.0" encoding="UTF-8"?>
            <classpath>
                <classpathentry kind="src" path="src"/>
                <classpathentry kind="con" path="org.eclipse.jdt.launching.JRE_CONTAINER"/>
                <classpathentry kind="lib" path="lib/desk-1.jar" sourcepath="lib/desk-1-sources.jar"/>
                <classpathentry kind="output" path="bin"/>
            </classpath>
            """;
    private static final String PROJECT = """
            <?xml version="1.0" encoding="UTF-8"?>
            <projectDescription>
                <name>counter</name>
                <buildSpec><buildCommand><name>org.eclipse.jdt.core.javabuilder</name></buildCommand></buildSpec>
                <natures><nature>org.eclipse.jdt.core.javanature</nature></natures>
            </projectDescription>
            """;
    private static final String COUNTER = """
            package com.example;

            import com.lib.Journal;
            import com.lib.Shelf;
            import com.lib.Ticket;

            public class Counter {
                private Ticket ticket;
                private Journal journal;
                public void open(Shelf shelf) {
                    ticket.stamp("a");
                    shelf.put("b");
                    new com.lib.Entry().total();
                    new com.lib.Folio();
                    new com.lib.Quire<Shelf>("c");
                    new com.lib.Album() {
                        @Override
                        public void total() {
                        }
                    }.total();
                }
            }
            """;
    private static final String DESK = """
            package com.example;

            public class Desk implements com.lib.Binder {
                @Override
                public void total() {
                }
            }
            """;
    /** what the compiled library declares, by the file each class names as its source */
    private static final Map<String, String> CLASSES = Map.ofEntries(
            Map.entry("com/lib/Ticket.java", "package com.lib; public class Ticket { public void stamp(String by) {} public String code() { return null; } public int price; public void sold() {} }"),
            Map.entry("com/lib/TicketBook.java", "package com.lib; public class TicketBook { public void stamp(String by) {} public static class Page { public int number() { return 0; } } }"),
            Map.entry("com/lib/Ledger.java", "package com.lib; public class Ledger { public void total() {} }"),
            Map.entry("com/lib/Journal.java", "package com.lib; public class Journal { public void total() {} }"),
            Map.entry("com/lib/Entry.java", "package com.lib; public class Entry { public void total() {} }"),
            Map.entry("com/lib/Binder.java", "package com.lib; public interface Binder { void total(); }"),
            Map.entry("com/lib/Album.java", "package com.lib; public interface Album { void total(); }"),
            Map.entry("com/lib/Quire.java", "package com.lib; public class Quire<T> { public Quire(String of) {} }"),
            Map.entry("com/lib/Shelf.java", "package com.lib; public class Shelf { public void put(String item) {} public void put(String item, int at) {} }"),
            Map.entry("com/lib/ShelfKt.java", "package com.lib; public class ShelfKt { public static void tidy(Shelf shelf) {} }"),
            Map.entry("com/lib/Renamed.java", "package com.lib; public class Renamed { }"),
            Map.entry("com/lib/Folio.java", "package com.lib; public class Folio { }"));
    /** the file each class was written in, the others in Ticket.scala */
    private static final Map<String, String> SOURCES = Map.of("Shelf", "Shelf.kt", "ShelfKt", "Shelf.kt", "Ledger", "Ledger.scala", "Journal", "Journal.scala", "Entry", "Entry.scala", "Binder", "Binder.scala",
            "Folio", "Folio.scala", "Quire", "Quire.scala", "Album", "Album.scala");
    /** what a compiler generates can have the line 0 */
    private static final String NO_CODE = "";
    /** where the compilers of those languages place the code of each method: at its first expression */
    private static final Map<String, String> CODE = Map.of(
            "Ticket.stamp(Ljava/lang/String;)V", "stamps.foreach",
            "Ticket.sold()V", NO_CODE,
            "Ticket.code()Ljava/lang/String;", "class Ticket(val code",
            "TicketBook.stamp(Ljava/lang/String;)V", "run(_ =>",
            "TicketBook$Page.number()I", "def number",
            "Shelf.put(Ljava/lang/String;)V", "put(item, items.size)",
            "Shelf.put(Ljava/lang/String;I)V", "items.add",
            "ShelfKt.tidy(Lcom/lib/Shelf;)V", "fun Shelf.tidy");
    private static final String UNREADABLE_CODE = "val options";
    private static final String TICKET_SCALA = """
            /*
             * The class Ticket is licensed to whoever reads this header.
             */
            package com.lib

            import scala.collection.mutable.{Buffer, ListBuffer}

            /** a class Ticket is sold once */
            class Ticket(val code: String) extends Serializable {
              private val stamps = ListBuffer[String]()

              def stamp(by: String): Unit = stamps.foreach(_ => println(by))
              def fold[A](zero: A)(f: (A, String) => A): A = stamps.foldLeft(zero)(f(_, _))
            }

            object Ticket {
              def apply(code: String): Ticket = new Ticket(code)
            }

            abstract class TicketBook[C](implicit pages: Int = 1) {
              def stamp(by: String): Unit = {
                run(_ => (), (_: Int, c: C) => c)
              }
              class Page {
                def number: Int = 0
              }
              def run(a: Int => Unit, b: (Int, C) => C): Unit
            }
            """;
    /** the parser jdt.ls reads a source with fails on a type argument written {@code _} (jdt.ls 1.63.0, Java 22 and newer) */
    private static final String UNREADABLE_SCALA = """
            /*
             * Licensed to whoever reads this header.
             */
            package com.lib

            class %s[A, C](head: Option[A], rest: List[Either[_, C]]) {
              def total(cs: List[_, C]*): Either[A, C] = {
                val options = cs.toList.flatMap(_.toList)
              }
            }
            """;
    private static final String SHELF_KT = """
            /*
             * Licensed to whoever reads this header.
             */
            package com.lib

            open class Shelf {
              private val items = mutableListOf<String>()

              fun put(item: String) = put(item, items.size)
              fun put(item: String, at: Int) {
                items.add(at, item)
              }
            }

            fun Shelf.tidy() = println("tidy")
            """;

    @TempDir
    static Path root;

    private static Git git;
    private static Fetch fetch;
    private static JdtLspProjectImporter importer;
    private static JdtCodeNavigation navigation;

    @BeforeAll
    static void importProject() throws Exception {
        Files.writeString(root.resolve(".project"), PROJECT);
        Files.writeString(root.resolve(".classpath"), CLASSPATH);
        Files.writeString(Files.createDirectories(root.resolve("src/com/example")).resolve("Counter.java"), COUNTER);
        Files.writeString(root.resolve("src/com/example/Desk.java"), DESK);
        Path lib = Files.createDirectories(root.resolve("lib"));
        library(lib.resolve("desk-1.jar"));
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(lib.resolve("desk-1-sources.jar")))) {
            add(out, "com/lib/Ticket.scala", TICKET_SCALA.getBytes());
            for (String unreadable : List.of("Ledger", "Journal", "Entry", "Binder", "Folio", "Quire", "Album")) {
                add(out, "com/lib/" + unreadable + ".scala", UNREADABLE_SCALA.formatted(unreadable).getBytes());
            }
            add(out, "com/lib/Shelf.kt", SHELF_KT.getBytes());
        }

        RunArgs args = new RunArgs();
        args.setBuildTool(BuildTool.MAVEN);
        args.setJavaHome(new File(System.getProperty("java.home")));
        git = Git.init().setDirectory(root.toFile()).call();
        args.setGit(git.getRepository());
        fetch = new Fetch(args);
        importer = new JdtLspProjectImporter(StdoutLog.FACTORY, args, fetch);
        importer.load(ModuleSet.of());
        navigation = new JdtCodeNavigation(importer, root.normalize(), args.getLspQueryTimeout(), new ReentrantLock());
    }
    @AfterAll
    static void stop() throws Exception {
        importer.close();
        fetch.close();
        git.close();
    }
    /** jdt.ls reads the source of a class whose constructor it selects: Folio, Quire and Album are this test's own */
    @Test
    void aConstructorIsFoundAtItsClass() throws Exception {
        IllegalArgumentException err = assertThrows(IllegalArgumentException.class, () -> navigation.callers(COUNTER_FILE, line("new com.lib.Folio()"), "Folio"));
        assertEquals("`Folio` is declared in com.lib.Folio (desk-1.jar), not in the repository: grep the repository for its name instead", err.getMessage());

        assertFound("public class Quire<T> {", "class Quire[A, C](head: Option[A], rest: List[Either[_, C]]) {", line("new com.lib.Quire"), "Quire");
        assertEquals(List.of("open class Shelf {"), shown(line("new com.lib.Quire"), "Shelf"));
        assertFound("public interface Album {", "class Album[A, C](head: Option[A], rest: List[Either[_, C]]) {", line("new com.lib.Album()"), "Album");
    }
    /** Ledger is asked about by its name and Journal where the file uses it: both are this test's own */
    @Test
    void aClassWhoseSourceTheJavaParserFailsOnIsFound() throws Exception {
        assertFound("public void total() {", "def total(cs: List[_, C]*): Either[A, C] = {", ANY_LINE, "Ledger.total");
        assertFound("public class Journal {", "class Journal[A, C](head: Option[A], rest: List[Either[_, C]]) {", line("private Journal journal"), "Journal");

        IllegalArgumentException err = assertThrows(IllegalArgumentException.class, () -> navigation.callers(COUNTER_FILE, line("private Journal journal"), "Journal"));
        assertEquals("`Journal` is declared in com.lib.Journal (desk-1.jar), not in the repository: grep the repository for its name instead", err.getMessage());
    }
    @Test
    void aTypeIsShownWhereItsOwnLanguageDeclaresIt() throws Exception {
        assertEquals(List.of("class Ticket(val code: String) extends Serializable {", "object Ticket {"), shown(line("private Ticket ticket"), "Ticket"));
        assertEquals(List.of("abstract class TicketBook[C](implicit pages: Int = 1) {"), shown(ANY_LINE, "TicketBook"));
        assertEquals(List.of("class Page {"), shown(ANY_LINE, "TicketBook.Page"));
        assertEquals(List.of("open class Shelf {"), shown(line("open(Shelf shelf)"), "Shelf"));
    }
    @Test
    void aMemberIsShownWhereItsOwnLanguageDeclaresIt() throws Exception {
        assertEquals(List.of("def stamp(by: String): Unit = stamps.foreach(_ => println(by))"), shown(line("ticket.stamp"), "ticket.stamp"));
        assertEquals(List.of("def stamp(by: String): Unit = {"), shown(ANY_LINE, "TicketBook.stamp"));
        assertEquals(List.of("fun put(item: String) = put(item, items.size)"), shown(line("shelf.put"), "shelf.put"), "the overload the compiler chose");
        assertEquals(List.of("fun put(item: String) = put(item, items.size)", "fun put(item: String, at: Int) {"), shown(ANY_LINE, "Shelf.put"));
        assertEquals(List.of("fun Shelf.tidy() = println(\"tidy\")"), shown(ANY_LINE, "ShelfKt.tidy"));
    }
    @Test
    void aMemberTheSourceDoesNotDeclareIsShownAtItsClassWithANote() throws Exception {
        CodeReference generated = navigation.definitions(COUNTER_FILE, ANY_LINE, "Ticket.price").getPlaces().iterator().next();
        assertEquals("class Ticket(val code: String) extends Serializable {", shownLine(generated));
        assertTrue(generated.getNote().startsWith("no declaration of `price` was found in the source, so this is the class around it"), generated.getNote());

        CodeReference sold = navigation.definitions(COUNTER_FILE, ANY_LINE, "Ticket.sold").getPlaces().iterator().next();
        assertEquals("class Ticket(val code: String) extends Serializable {", shownLine(sold));
        assertTrue(sold.getNote().startsWith("no declaration of `sold`"), sold.getNote());

        CodeReference code = navigation.definitions(COUNTER_FILE, ANY_LINE, "Ticket.code").getPlaces().iterator().next();
        assertEquals("class Ticket(val code: String) extends Serializable {", shownLine(code), "a constructor's parameter, where the compiler places its accessor");
        assertEquals("", code.getNote());

        CodeReference stamp = navigation.definitions(COUNTER_FILE, ANY_LINE, "Ticket.stamp").getPlaces().iterator().next();
        assertEquals("", stamp.getNote());
    }
    /** the header of a file that writes no such type would be shown as its declaration */
    @Test
    void aTypeItsSourceDoesNotNameIsRefused() {
        IllegalArgumentException err = assertThrows(IllegalArgumentException.class, () -> shown(ANY_LINE, "Renamed"));
        assertTrue(err.getMessage().startsWith("It is declared in com.lib.Ticket (desk-1.jar), whose source is not Java and does not declare it by that name"), err.getMessage());
    }
    /** Entry and Binder are this test's own */
    @Test
    void whatTheRepositoryDoesWithTheLibraryIsFound() throws Exception {
        int call = line("new com.lib.Entry().total()");
        assertEquals(List.of(COUNTER_FILE + ":" + call), places(navigation.callers(COUNTER_FILE, call, "total").getPlaces()));
        assertTrue(places(navigation.implementations(DESK_FILE, DESK_LINE, "Binder").getPlaces()).contains(DESK_FILE + ":" + DESK_LINE));

        IllegalArgumentException err = assertThrows(IllegalArgumentException.class, () -> navigation.references(DESK_FILE, DESK_LINE, "Binder"));
        assertEquals("`Binder` is declared in com.lib.Binder (desk-1.jar), not in the repository: grep the repository for its name instead", err.getMessage());
    }
    /**
     * jdt.ls fails on the source when it is first asked for the class's text, and gives the class decompiled to Java
     * instead; from the second time on it gives the source. The declaration is found in either text.
     */
    private static void assertFound(String decompiled, String source, int line, String symbol) throws IOException {
        assertEquals(List.of(decompiled), shown(line, symbol));
        assertEquals(List.of(source), shown(line, symbol));
    }
    /** the line of Counter, counted from 1, that holds the code */
    private static int line(String code) {
        return lineIn(COUNTER, code);
    }
    private static int lineIn(String text, String code) {
        return StringUtils.countMatches(StringUtils.substringBefore(text, code), StringUtils.LF) + 1;
    }
    private static List<String> places(List<CodeReference> found) {
        return found.stream().map(place -> place.getPlace() + ":" + place.getLine()).toList();
    }
    private static List<String> shown(int line, String symbol) throws IOException {
        return navigation.definitions(COUNTER_FILE, line, symbol).getPlaces().stream().map(ForeignSourceNavigationTest::shownLine).toList();
    }
    private static String shownLine(CodeReference place) {
        return place.getExcerpt().lines()
                .filter(shown -> shown.startsWith(place.getLine() + ": "))
                .map(shown -> StringUtils.substringAfter(shown, ": ").strip())
                .findFirst().orElse("nothing at line " + place.getLine());
    }
    private static void library(Path jar) throws IOException {
        Path work = Files.createDirectories(root.resolve("library"));
        for (Map.Entry<String, String> source : CLASSES.entrySet()) {
            FileUtils.forceMkdirParent(work.resolve(source.getKey()).toFile());
            Files.writeString(work.resolve(source.getKey()), source.getValue());
        }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, Stream.concat(Stream.of("--release", "21"),
                CLASSES.keySet().stream().map(file -> work.resolve(file).toString())).toArray(String[]::new)));

        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            for (File compiled : FileUtils.listFiles(work.toFile(), new String[] { "class" }, true)) {
                String type = FilenameUtils.getBaseName(compiled.getName());
                String source = SOURCES.getOrDefault(type, "Ticket.scala");
                String text = Map.of("Ticket.scala", TICKET_SCALA, "Shelf.kt", SHELF_KT).getOrDefault(source, UNREADABLE_SCALA);
                ClassWriter written = new ClassWriter(0);
                new ClassReader(FileUtils.readFileToByteArray(compiled)).accept(new ClassVisitor(Opcodes.ASM9, written) {
                    @Override
                    public void visitSource(String file, String debug) {
                        super.visitSource(source, debug);
                    }
                    @Override
                    public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                        String code = CODE.getOrDefault(type + "." + name + descriptor, UNREADABLE_CODE);
                        return new MethodVisitor(Opcodes.ASM9, super.visitMethod(access, name, descriptor, signature, exceptions)) {
                            @Override
                            public void visitLineNumber(int line, Label start) {
                                super.visitLineNumber(NO_CODE.equals(code) ? 0 : lineIn(text, code), start);
                            }
                        };
                    }
                }, 0);
                add(out, FilenameUtils.separatorsToUnix(work.relativize(compiled.toPath()).toString()), written.toByteArray());
            }
        }
        FileUtils.deleteDirectory(work.toFile());
    }
    private static void add(JarOutputStream out, String name, byte[] content) throws IOException {
        out.putNextEntry(new JarEntry(name));
        out.write(content);
        out.closeEntry();
    }
    private static class StdoutLog implements Log {
        private static final LogFactory FACTORY = _ -> new StdoutLog();

        @Override
        public boolean isLoggable(Level level) {
            return level.toInt() >= Level.INFO.toInt();
        }
        @Override
        public void logEx(Level level, String message, Object[] formatArgs, Throwable error) {
            System.out.println(level + StringUtils.SPACE + (Objects.isNull(formatArgs) ? message : String.format(message, formatArgs)) + (Objects.isNull(error) ? StringUtils.EMPTY : " " + error));
        }
        @Override
        public int numErrors() {
            return 0;
        }
    }
}
