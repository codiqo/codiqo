package io.codiqo.core.java;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.event.Level;

import io.codiqo.api.BuildTool;
import io.codiqo.api.ModuleSet;
import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.Log;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.api.review.CodeNavigation;
import io.codiqo.util.Fetch;

/**
 * A commit's run imports the work tree before its tests and keeps jdt.ls beside the test JVMs, where it can be killed.
 * The analysis then starts it again, as it did when it imported only after the tests, and the review's navigation,
 * handed out at the first import, answers from the new one.
 */
class JavaLanguageSpecRestartTest {
    private static final String POM = """
            <project xmlns="http://maven.apache.org/POM/4.0.0">
                <modelVersion>4.0.0</modelVersion>
                <groupId>com.example</groupId>
                <artifactId>shop</artifactId>
                <version>1</version>
                <properties>
                    <maven.compiler.release>21</maven.compiler.release>
                    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
                </properties>
            </project>
            """;
    private static final String ORDERS = """
            package com.example;

            public class Orders {
                public int cancel(int cents) {
                    return refund(cents);
                }
                public int refund(int cents) {
                    return cents;
                }
            }
            """;
    private static final String PATH = "src/main/java/com/example/Orders.java";
    private static final long EXIT_SECONDS = 30;

    @TempDir
    Path root;

    @Test
    void aServerKilledAfterTheImportIsStartedAgainAndAnswersTheReview() throws Exception {
        Files.writeString(root.resolve("pom.xml"), POM);
        Files.writeString(Files.createDirectories(root.resolve(PATH).getParent()).resolve("Orders.java"), ORDERS);

        RunArgs args = new RunArgs();
        args.setBuildTool(BuildTool.MAVEN);
        args.setJavaHome(new File(System.getProperty("java.home")));
        try (Git git = Git.init().setDirectory(root.toFile()).call(); Fetch fetch = new Fetch(args)) {
            args.setGit(git.getRepository());
            try (JavaLanguageSpec spec = new JavaLanguageSpec(NoopLog.FACTORY, args, fetch)) {
                spec.importWorkTree();
                CodeNavigation navigation = spec.navigation().orElseThrow();
                assertEquals(List.of(PATH + ":7"), places(navigation));

                for (ProcessHandle server : ProcessHandle.current().descendants().filter(JavaLanguageSpecRestartTest::isLanguageServer).toList()) {
                    server.destroyForcibly();
                    server.onExit().get(EXIT_SECONDS, TimeUnit.SECONDS);
                }

                spec.load(ModuleSet.of());
                assertEquals(List.of(PATH + ":7"), places(navigation));
            }
        }
    }
    /** where the call on line 5 is declared */
    private static List<String> places(CodeNavigation navigation) throws Exception {
        return navigation.definitions(PATH, 5, "refund").getPlaces().stream().map(place -> place.getPlace() + ":" + place.getLine()).toList();
    }
    private static boolean isLanguageServer(ProcessHandle process) {
        return process.info().commandLine().filter(command -> command.contains("org.eclipse.jdt.ls.core.id1")).isPresent();
    }

    private static final class NoopLog implements Log {
        private static final LogFactory FACTORY = _ -> new NoopLog();

        @Override
        public boolean isLoggable(Level level) {
            return false;
        }
        @Override
        public void logEx(Level level, String message, Object[] formatArgs, Throwable error) {
        }
        @Override
        public int numErrors() {
            return 0;
        }
    }
}
