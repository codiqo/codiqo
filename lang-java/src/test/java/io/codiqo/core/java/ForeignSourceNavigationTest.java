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
 */
class ForeignSourceNavigationTest {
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
                    new com.lib.Binder() {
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
            Map.entry("com/lib/Ticket.java", "package com.lib; public class Ticket { public void stamp(String by) {} public String code() { return null; } }"),
            Map.entry("com/lib/TicketBook.java", "package com.lib; public class TicketBook { public void stamp(String by) {} public static class Page { public int number() { return 0; } } }"),
            Map.entry("com/lib/Ledger.java", "package com.lib; public class Ledger { public void total() {} }"),
            Map.entry("com/lib/Journal.java", "package com.lib; public class Journal { public void total() {} }"),
            Map.entry("com/lib/Entry.java", "package com.lib; public class Entry { public void total() {} }"),
            Map.entry("com/lib/Binder.java", "package com.lib; public interface Binder { void total(); }"),
            Map.entry("com/lib/Quire.java", "package com.lib; public class Quire<T> { public Quire(String of) {} }"),
            Map.entry("com/lib/Shelf.java", "package com.lib; public class Shelf { public void put(String item) {} public void put(String item, int at) {} }"),
            Map.entry("com/lib/ShelfKt.java", "package com.lib; public class ShelfKt { public static void tidy(Shelf shelf) {} }"),
            Map.entry("com/lib/Renamed.java", "package com.lib; public class Renamed { }"),
            Map.entry("com/lib/Folio.java", "package com.lib; public class Folio { }"));
    /** the file each class was written in, the others in Ticket.scala */
    private static final Map<String, String> SOURCES = Map.of("Shelf", "Shelf.kt", "ShelfKt", "Shelf.kt", "Ledger", "Ledger.scala", "Journal", "Journal.scala", "Entry", "Entry.scala", "Binder", "Binder.scala",
            "Folio", "Folio.scala", "Quire", "Quire.scala");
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
            for (String unreadable : List.of("Ledger", "Journal", "Entry", "Binder", "Folio", "Quire")) {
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
    /** nothing else asks about Folio and Quire: jdt.ls reads the source of a class whose constructor it selects */
    @Test
    void aConstructorIsFoundAtItsClass() throws Exception {
        IllegalArgumentException err = assertThrows(IllegalArgumentException.class, () -> navigation.callers("src/com/example/Counter.java", 14, "Folio"));
        assertEquals("`Folio` is declared in com.lib.Folio (desk-1.jar), not in the repository: grep the repository for its name instead", err.getMessage());

        assertEquals(1, shown(15, "Quire").size());
        assertEquals(List.of("class Quire[A, C](head: Option[A], rest: List[Either[_, C]]) {"), shown(15, "Quire"));

        assertEquals(List.of("open class Shelf {"), shown(15, "Shelf"));
        assertEquals(1, shown(16, "Binder").size());
        assertEquals(List.of("class Binder[A, C](head: Option[A], rest: List[Either[_, C]]) {"), shown(16, "Binder"));
    }
    /** each class is asked about once before its text is read, since only the first request for its source failed */
    @Test
    void aClassWhoseSourceTheJavaParserFailsOnIsFound() throws Exception {
        assertEquals(1, shown(1, "Ledger.total").size());
        assertEquals(List.of("def total(cs: List[_, C]*): Either[A, C] = {"), shown(1, "Ledger.total"));

        assertEquals(1, shown(9, "Journal").size());
        assertEquals(List.of("class Journal[A, C](head: Option[A], rest: List[Either[_, C]]) {"), shown(9, "Journal"));
    }
    @Test
    void aTypeIsShownWhereItsOwnLanguageDeclaresIt() throws Exception {
        assertEquals(List.of("class Ticket(val code: String) extends Serializable {", "object Ticket {"), shown(8, "Ticket"));
        assertEquals(List.of("abstract class TicketBook[C](implicit pages: Int = 1) {"), shown(1, "TicketBook"));
        assertEquals(List.of("class Page {"), shown(1, "TicketBook.Page"));
        assertEquals(List.of("open class Shelf {"), shown(10, "Shelf"));
    }
    @Test
    void aMemberIsShownWhereItsOwnLanguageDeclaresIt() throws Exception {
        assertEquals(List.of("def stamp(by: String): Unit = stamps.foreach(_ => println(by))"), shown(11, "ticket.stamp"));
        assertEquals(List.of("def stamp(by: String): Unit = {"), shown(1, "TicketBook.stamp"));
        assertEquals(List.of("fun put(item: String) = put(item, items.size)", "fun put(item: String, at: Int) {"), shown(12, "shelf.put"));
        assertEquals(List.of("fun Shelf.tidy() = println(\"tidy\")"), shown(1, "ShelfKt.tidy"));
    }
    /** the header of a file that writes no such type would be shown as its declaration */
    @Test
    void aTypeItsSourceDoesNotNameIsRefused() {
        IllegalArgumentException err = assertThrows(IllegalArgumentException.class, () -> shown(1, "Renamed"));
        assertTrue(err.getMessage().startsWith("It is declared in com.lib.Ticket (desk-1.jar), whose source is not Java and does not declare it by that name"), err.getMessage());
    }
    /** Entry and Binder are asked about nowhere else, so jdt.ls has not read their sources before */
    @Test
    void whatTheRepositoryDoesWithTheLibraryIsFound() throws Exception {
        assertEquals(List.of("src/com/example/Counter.java:13"), places(navigation.callers("src/com/example/Counter.java", 13, "total").getPlaces()));
        assertTrue(places(navigation.implementations("src/com/example/Desk.java", 3, "Binder").getPlaces()).contains("src/com/example/Desk.java:3"));

        IllegalArgumentException err = assertThrows(IllegalArgumentException.class, () -> navigation.callers("src/com/example/Counter.java", 9, "Journal"));
        assertEquals("`Journal` is declared in com.lib.Journal (desk-1.jar), not in the repository: grep the repository for its name instead", err.getMessage());
        err = assertThrows(IllegalArgumentException.class, () -> navigation.references("src/com/example/Desk.java", 3, "Binder"));
        assertEquals("`Binder` is declared in com.lib.Binder (desk-1.jar), not in the repository: grep the repository for its name instead", err.getMessage());
    }
    private static List<String> places(List<CodeReference> found) {
        return found.stream().map(place -> place.getPlace() + ":" + place.getLine()).toList();
    }
    private static List<String> shown(int line, String symbol) throws IOException {
        return navigation.definitions("src/com/example/Counter.java", line, symbol).getPlaces().stream().map(ForeignSourceNavigationTest::shownLine).toList();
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
                String source = SOURCES.getOrDefault(FilenameUtils.getBaseName(compiled.getName()), "Ticket.scala");
                ClassWriter written = new ClassWriter(0);
                new ClassReader(FileUtils.readFileToByteArray(compiled)).accept(new ClassVisitor(Opcodes.ASM9, written) {
                    @Override
                    public void visitSource(String file, String debug) {
                        super.visitSource(source, debug);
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
