package io.codiqo.core.java;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import javax.tools.ToolProvider;

import org.apache.commons.lang3.StringUtils;
import org.eclipse.jgit.api.Git;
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
 * Asks a real jdt.ls for declarations in libraries that have a source jar, which must be shown decompiled. Maven's is
 * commons-lang3, whose source writes {@code final} in front of its parameters while the decompiled class does not. Its
 * source jar is either in the local repository, where the import attaches it, or on Maven Central, where jdt.ls would
 * download it from. Gradle's library is made here, with a Scala source JDT's parser fails on.
 */
class LibrarySourcesTest {
    private static final String FILE = "src/main/java/com/example/Counter.java";
    private static final String LEDGER = "package com.lib; public class Ledger { public void total() {} }";
    /** the parser jdt.ls reads a source with fails on a type argument written {@code _} (jdt.ls 1.63.0, Java 22 and newer) */
    private static final String LEDGER_SCALA = """
            package com.lib

            class Ledger[A, C](head: Option[A], rest: List[Either[_, C]]) {
              def total(cs: List[_, C]*): Either[A, C] = {
                val options = cs.toList.flatMap(_.toList)
              }
            }
            """;

    @TempDir
    Path root;

    @Test
    void aMavenLibraryIsShownDecompiled() throws Exception {
        Path jar = Path.of(StringUtils.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        write("pom.xml", """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>com.example</groupId>
                    <artifactId>counter</artifactId>
                    <version>1</version>
                    <properties>
                        <maven.compiler.release>17</maven.compiler.release>
                        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
                    </properties>
                    <dependencies>
                        <dependency>
                            <groupId>org.apache.commons</groupId>
                            <artifactId>commons-lang3</artifactId>
                            <version>%s</version>
                        </dependency>
                    </dependencies>
                </project>
                """.formatted(jar.getParent().getFileName()));
        write(FILE, "package com.example; class Counter { boolean count(String of) { return org.apache.commons.lang3.StringUtils.isBlank(of); } }");

        assertShown(BuildTool.MAVEN, "StringUtils.isBlank", "public static boolean isBlank(CharSequence cs) {");
    }
    /** a file repository's jars are used in place, so nothing is left in Gradle's cache */
    @Test
    void aGradleLibraryIsShownDecompiled() throws Exception {
        writeLibrary();
        write("settings.gradle", "rootProject.name = 'counter'");
        write("build.gradle", """
                plugins {
                    id 'java'
                }
                repositories {
                    maven {
                        url = uri('repository')
                    }
                }
                dependencies {
                    implementation 'com.lib:ledger:1'
                }
                """);
        write("gradle/wrapper/gradle-wrapper.properties", "distributionUrl=https\\://services.gradle.org/distributions/gradle-8.9-bin.zip");
        write(FILE, "package com.example; class Counter { void count(com.lib.Ledger ledger) { ledger.total(); } }");

        assertShown(BuildTool.GRADLE, "ledger.total", "public void total() {");
    }
    /** asked twice, since jdt.ls used to give the decompiled class first and its source from then on */
    private void assertShown(BuildTool buildTool, String symbol, String declaration) throws Exception {
        RunArgs args = new RunArgs();
        args.setBuildTool(buildTool);
        args.setJavaHome(new File(System.getProperty("java.home")));

        try (Git git = Git.init().setDirectory(root.toFile()).call();
                Fetch fetch = new Fetch(args);
                JdtLspProjectImporter importer = new JdtLspProjectImporter(StdoutLog.FACTORY, args, fetch)) {
            args.setGit(git.getRepository());
            importer.load(ModuleSet.of());

            JdtCodeNavigation navigation = new JdtCodeNavigation(importer, root, args.getLspQueryTimeout(), new ReentrantLock());
            assertEquals(List.of(declaration), shown(navigation, symbol));
            assertEquals(List.of(declaration), shown(navigation, symbol));
        }
    }
    private static List<String> shown(JdtCodeNavigation navigation, String symbol) throws IOException {
        return navigation.definitions(FILE, 1, symbol).getPlaces().stream().map(LibrarySourcesTest::shownLine).toList();
    }
    private static String shownLine(CodeReference place) {
        String line = place.getLine() + ": ";
        return place.getExcerpt().lines().filter(shown -> shown.startsWith(line)).map(shown -> StringUtils.removeStart(shown, line).strip()).findFirst().orElseThrow();
    }
    private void writeLibrary() throws IOException {
        write("library/com/lib/Ledger.java", LEDGER);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "--release", "17", root.resolve("library/com/lib/Ledger.java").toString()));

        String versionDirectory = "repository/com/lib/ledger/1/";
        write(versionDirectory + "ledger-1.pom", "<project><modelVersion>4.0.0</modelVersion><groupId>com.lib</groupId><artifactId>ledger</artifactId><version>1</version></project>");
        writeJar(versionDirectory + "ledger-1.jar", "com/lib/Ledger.class", writtenInScala(Files.readAllBytes(root.resolve("library/com/lib/Ledger.class"))));
        writeJar(versionDirectory + "ledger-1-sources.jar", "com/lib/Ledger.scala", LEDGER_SCALA.getBytes());
    }
    /** the class with the source file its compiler would name, by which JDT looks for it in the source jar */
    private static byte[] writtenInScala(byte[] compiled) {
        ClassWriter toReturn = new ClassWriter(0);
        new ClassReader(compiled).accept(new ClassVisitor(Opcodes.ASM9, toReturn) {
            @Override
            public void visitSource(String file, String debug) {
                super.visitSource("Ledger.scala", debug);
            }
        }, 0);
        return toReturn.toByteArray();
    }
    private void writeJar(String file, String entry, byte[] content) throws IOException {
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(root.resolve(file)))) {
            out.putNextEntry(new JarEntry(entry));
            out.write(content);
            out.closeEntry();
        }
    }
    private void write(String file, String text) throws IOException {
        Path path = root.resolve(file);
        Files.createDirectories(path.getParent());
        Files.writeString(path, text);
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
