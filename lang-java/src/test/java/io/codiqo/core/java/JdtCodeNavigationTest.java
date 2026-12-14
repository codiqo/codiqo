package io.codiqo.core.java;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import org.apache.commons.lang3.StringUtils;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.event.Level;

import io.codiqo.api.BuildTool;
import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.Log;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.api.review.CodeAnswer;
import io.codiqo.api.review.CodeReference;
import io.codiqo.jdtls.JdtLspProjectImporter;
import io.codiqo.util.Fetch;

/**
 * Starts a real jdt.ls on a Maven project and asks it what a review's agent asks: the callers of an interface method,
 * reached only through the interface, the callers of one overload of a method whose other overload shares its name,
 * what implements an interface, and where a project symbol, a library method and a JDK class are declared. Grep answers the first two
 * wrongly, so they are the point of asking the language server.
 */
class JdtCodeNavigationTest {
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
                <dependencies>
                    <dependency>
                        <groupId>org.apache.commons</groupId>
                        <artifactId>commons-lang3</artifactId>
                        <version>3.20.0</version>
                    </dependency>
                </dependencies>
            </project>
            """;
    private static final String REFUNDS = """
            package com.example;

            public interface Refunds {
                void refund(String order);
            }
            """;
    private static final String CARD_REFUNDS = """
            package com.example;

            public class CardRefunds implements Refunds {
                @Override
                public void refund(String order) {
                    refund(order.length());
                }
                public void refund(int cents) {
                    StringBuilder log = new StringBuilder();
                    log.append(org.apache.commons.lang3.StringUtils.leftPad("x", cents));
                }
            }
            """;
    private static final String ORDERS = """
            package com.example;

            public class Orders {
                public void cancel(Refunds refunds) {
                    refunds.refund("A-1");
                }
            }
            """;
    private static final String BATCH = """
            package com.example;

            public class Batch {
                public void run(CardRefunds card) {
                    card.refund(500);
                }
            }
            """;
    /** one line naming {@code run} in a string, in a comment, as a parameter and as a method, in that order, and a JDK interface */
    private static final String LEDGER = """
            package com.example;

            public class Ledger {
                public int settle(Batch batch, int run) {
                    String note = "run"; /* run */ int cents = run; batch.run(null);
                    Runnable later = () -> { };
                    return cents;
                }
            }
            """;
    /** a field of a type the classpath does not have */
    private static final String BROKEN = """
            package com.example;

            public class Broken {
                private Missing missing;
            }
            """;
    /** a call chain, whose last member is a JDK method */
    private static final String CHAIN = """
            package com.example;

            public class Chain {
                public int length(Object value) {
                    return String.valueOf(value).trim().length();
                }
            }
            """;
    /** two overloads, the second called with a qualifier further down */
    private static final String PRICES = """
            package com.example;

            public class Prices {
                public static String format(int cents) {
                    return format(String.valueOf(cents));
                }
                public static String format(String label) {
                    return label;
                }
                public String render(String label) {
                    return Prices.format(label);
                }
            }
            """;
    /** a test source that calls and names Orders */
    private static final String ORDERS_CHECK = """
            package com.example;

            public class OrdersCheck {
                public void cancelsOneOrder() {
                    new Orders().cancel(null);
                }
            }
            """;
    private static final String SOURCES = "src/main/java/com/example/";
    private static final String TEST_SOURCES = "src/test/java/com/example/";
    /** long enough for a question the analysis's hold failed to stop to be answered */
    private static final long HELD_MILLIS = 500;
    private static final long ANSWER_SECONDS = 60;
    /** the lock JavaLanguageSpec holds for writing while the analysis searches jdt.ls */
    private static final ReadWriteLock ASKING = new ReentrantReadWriteLock(true);
    /** the lines a definition's excerpt shows above the declaration */
    private static final int DEFINITION_CONTEXT = 3;

    @TempDir
    static Path root;

    private static Git git;
    private static Fetch fetch;
    private static JdtLspProjectImporter importer;
    private static JdtCodeNavigation navigation;

    @BeforeAll
    static void importProject() throws Exception {
        Files.writeString(root.resolve("pom.xml"), POM);
        Path pkg = Files.createDirectories(root.resolve(SOURCES));
        Files.writeString(pkg.resolve("Refunds.java"), REFUNDS);
        Files.writeString(pkg.resolve("CardRefunds.java"), CARD_REFUNDS);
        Files.writeString(pkg.resolve("Orders.java"), ORDERS);
        Files.writeString(pkg.resolve("Batch.java"), BATCH);
        Files.writeString(pkg.resolve("Ledger.java"), LEDGER);
        Files.writeString(pkg.resolve("Broken.java"), BROKEN);
        Files.writeString(pkg.resolve("Chain.java"), CHAIN);
        Files.writeString(pkg.resolve("Prices.java"), PRICES);
        Files.writeString(Files.createDirectories(root.resolve(TEST_SOURCES)).resolve("OrdersCheck.java"), ORDERS_CHECK);

        RunArgs args = new RunArgs();
        args.setBuildTool(BuildTool.MAVEN);
        args.setJavaHome(new File(System.getProperty("java.home")));
        git = Git.init().setDirectory(root.toFile()).call();
        args.setGit(git.getRepository());
        fetch = new Fetch(args);
        importer = new JdtLspProjectImporter(StdoutLog.FACTORY, args, fetch);
        importer.load();
        /** as a commit's run does: the first questions arrive the moment the import ends */
        navigation = new JdtCodeNavigation(importer, root.normalize(), args.getLspQueryTimeout(), ASKING.readLock());
    }
    @AfterAll
    static void stop() throws Exception {
        importer.close();
        fetch.close();
        git.close();
    }
    /** grep for "refund(" finds five lines; the interface method's only caller calls it through the interface */
    @Test
    void anInterfaceMethodsCallersAreThoseThatCallItThroughTheInterface() throws Exception {
        List<CodeReference> callers = navigation.callers(SOURCES + "Refunds.java", 4, "refund").getPlaces();

        assertEquals(List.of(SOURCES + "Orders.java:5"), places(callers));
        assertTrue(callers.getFirst().getExcerpt().startsWith("5: ") && callers.getFirst().getExcerpt().endsWith("refunds.refund(\"A-1\");"), callers.getFirst().getExcerpt());
        assertTrue(callers.getFirst().getMember().startsWith("cancel"), callers.getFirst().getMember());
    }
    /** asked at a call, the overload that call resolves to is the one searched, and the other overload's callers stay out */
    @Test
    void anOverloadsCallersExcludeTheOtherOverloads() throws Exception {
        assertEquals(List.of(SOURCES + "Batch.java:5", SOURCES + "CardRefunds.java:6"), places(navigation.callers(SOURCES + "Batch.java", 5, "card.refund").getPlaces()));
    }
    @Test
    void anInterfacesImplementationsAreListed() throws Exception {
        assertEquals(List.of(SOURCES + "CardRefunds.java:3"), places(navigation.implementations(SOURCES + "Refunds.java", 3, "Refunds").getPlaces()));
    }
    @Test
    void aDefinitionShowsTheCodeAroundTheDeclaration() throws Exception {
        List<CodeReference> declared = navigation.definitions(SOURCES + "Orders.java", 5, "refund(String)").getPlaces();

        assertEquals(List.of(SOURCES + "Refunds.java:4"), places(declared));
        assertTrue(declared.getFirst().getExcerpt().contains("4:     void refund(String order);"), declared.getFirst().getExcerpt());
    }
    /**
     * A library's class has no file in the work tree: it is named by its class and the jar the build resolved, and its
     * code comes from the language server, the source when a source jar sits in the local repository and the class
     * file's declarations otherwise, which both name the method.
     */
    @Test
    void aLibraryMethodsDefinitionComesWithItsCode() throws Exception {
        List<CodeReference> declared = navigation.definitions(SOURCES + "CardRefunds.java", 10, "StringUtils.leftPad").getPlaces();

        assertEquals(List.of("org.apache.commons.lang3.StringUtils (commons-lang3-3.20.0.jar)"), declared.stream().map(CodeReference::getPlace).toList());
        assertTrue(declared.getFirst().getExcerpt().contains("leftPad("), declared.getFirst().getExcerpt());
    }
    @Test
    void aJdkClassesDefinitionComesWithItsCode() throws Exception {
        List<CodeReference> declared = navigation.definitions(SOURCES + "CardRefunds.java", 9, "StringBuilder").getPlaces();

        assertEquals(1, declared.size());
        assertTrue(declared.getFirst().getPlace().startsWith("java.lang.StringBuilder ("), declared.getFirst().getPlace());
        assertTrue(declared.getFirst().getExcerpt().contains("class StringBuilder"), declared.getFirst().getExcerpt());
    }
    /** the JDK is attached without its sources, so its classes read as the compiler sees them, and a member's definition shows that member */
    @Test
    void aJdkMethodsDefinitionShowsTheMethod() throws Exception {
        List<CodeReference> declared = navigation.definitions(SOURCES + "CardRefunds.java", 10, "log.append").getPlaces();

        assertEquals(1, declared.size());
        assertTrue(declared.getFirst().getPlace().startsWith("java.lang.StringBuilder ("), declared.getFirst().getPlace());
        assertTrue(declared.getFirst().getExcerpt().lines().skip(DEFINITION_CONTEXT).findFirst().orElseThrow().contains(" append(String "), declared.getFirst().getExcerpt());
    }
    /** source and a class file's disassembly name a parameter's type alike once both are reduced to simple names */
    @Test
    void aSignaturesParameterTypesAreTheirSimpleNames() {
        assertEquals(Optional.of(List.of("String")), JdtCodeNavigation.parameterTypes("StringBuilder java.lang.StringBuilder.append(String str)", "append"));
        assertEquals(Optional.of(List.of("String")), JdtCodeNavigation.parameterTypes("public java.lang.StringBuilder append(java.lang.String arg0);", "append"));
        assertEquals(Optional.of(List.of("CharSequence", "int", "int")), JdtCodeNavigation.parameterTypes("public StringBuilder append(CharSequence s,\n int start, int end) {", "append"));
        assertEquals(Optional.of(List.of("Map", "Object[]")), JdtCodeNavigation.parameterTypes("static <K, V> void put(final @Nullable Map<K, List<V>> map, Object... values)", "put"));
        assertEquals(Optional.of(List.of()), JdtCodeNavigation.parameterTypes("java.lang.StringBuilder.StringBuilder()", "StringBuilder"));
        assertEquals(Optional.empty(), JdtCodeNavigation.parameterTypes("int length", "length"));
    }
    /** the analysis holds the language server while it searches it, and a question waits until it is done */
    @Test
    void aQuestionWaitsWhileTheAnalysisSearches() throws Exception {
        CompletableFuture<CodeAnswer> answer;
        ASKING.writeLock().lock();
        try {
            answer = CompletableFuture.supplyAsync(() -> {
                try {
                    return navigation.definitions(SOURCES + "Orders.java", 5, "refund");
                } catch (IOException err) {
                    throw new UncheckedIOException(err);
                }
            });
            assertThrows(TimeoutException.class, () -> answer.get(HELD_MILLIS, TimeUnit.MILLISECONDS));
        } finally {
            ASKING.writeLock().unlock();
        }
        assertEquals(List.of(SOURCES + "Refunds.java:4"), places(answer.get(ANSWER_SECONDS, TimeUnit.SECONDS).getPlaces()));
    }
    /** the callers come with the tests that call the method, as the analysis counts them, each named by its path */
    @Test
    void aMethodsCallersIncludeItsTests() throws Exception {
        assertEquals(List.of(TEST_SOURCES + "OrdersCheck.java:5"), places(navigation.callers(SOURCES + "Orders.java", 4, "cancel").getPlaces()));
    }
    /**
     * References leave the tests out (java.search.scope main), since a type is named in every test of it, and the
     * declaration, which would make a symbol nothing uses read as used once: only a test names Orders.
     */
    @Test
    void aTypeOnlyItsTestsNameHasNoReferences() throws Exception {
        assertEquals(List.of(), places(navigation.references(SOURCES + "Orders.java", 3, "Orders").getPlaces()));
    }
    /** a question the analysis holds back for longer than one query may take sends the agent to the files */
    @Test
    void aQuestionHeldBackTooLongIsToldToReadTheFiles() throws Exception {
        JdtCodeNavigation impatient = new JdtCodeNavigation(importer, root.normalize(), Duration.ofMillis(HELD_MILLIS), ASKING.readLock());
        CompletableFuture<Exception> refused;
        ASKING.writeLock().lock();
        try {
            refused = CompletableFuture.supplyAsync(() -> assertThrows(IOException.class, () -> impatient.definitions(SOURCES + "Orders.java", 5, "refund")));
            assertEquals("the analysis is using the language server: read the files and grep for now, and ask again later",
                    refused.get(ANSWER_SECONDS, TimeUnit.SECONDS).getMessage());
        } finally {
            ASKING.writeLock().unlock();
        }
    }
    /** jdt.ls answers a parameter's position with the method around it, whose callers are not the parameter's */
    @Test
    void aVariableHasNoCallers() {
        IllegalArgumentException err = assertThrows(IllegalArgumentException.class, () -> navigation.callers(SOURCES + "Ledger.java", 5, "run"));
        assertEquals("`run` on line 5 of " + SOURCES + "Ledger.java is no method, constructor or field, so it has no callers:"
                + " find_references lists where a type or a field is used", err.getMessage());
    }
    /** asked at a call, jdt.ls lists the concrete method's own declaration first, which overrides nothing */
    @Test
    void aMethodNothingOverridesHasNoImplementations() throws Exception {
        assertEquals(List.of(), places(navigation.implementations(SOURCES + "Batch.java", 5, "card.refund").getPlaces()));
    }
    /** the name on the line asked about answers before its qualified form further away, which is another overload */
    @Test
    void theNameOnTheLineAskedAboutAnswersBeforeAQualifiedOneFurtherAway() throws Exception {
        CodeAnswer answer = navigation.definitions(SOURCES + "Prices.java", 4, "Prices.format");

        assertEquals(4, answer.getLine());
        assertEquals(List.of(SOURCES + "Prices.java:4"), places(answer.getPlaces()));
    }
    /** a call chain copied from the diff is answered for its last member, not for the first one written */
    @Test
    void aCallChainIsAnsweredForItsLastMember() throws Exception {
        List<CodeReference> declared = navigation.definitions(SOURCES + "Chain.java", 5, "String.valueOf(value).trim").getPlaces();

        assertEquals(1, declared.size());
        assertTrue(declared.getFirst().getPlace().startsWith("java.lang.String ("), declared.getFirst().getPlace());
        assertTrue(declared.getFirst().getExcerpt().lines().skip(DEFINITION_CONTEXT).findFirst().orElseThrow().contains(" trim("), declared.getFirst().getExcerpt());
    }
    /** a name the compiler could not resolve has nothing to search from, which is not the same as nothing found */
    @Test
    void aNameThatResolvesToNothingIsLeftToGrep() {
        IllegalArgumentException err = assertThrows(IllegalArgumentException.class, () -> navigation.implementations(SOURCES + "Broken.java", 4, "Missing"));
        assertEquals("`Missing` on line 4 of " + SOURCES + "Broken.java resolves to no declaration the compiler knows, so the language server cannot search from it:"
                + " grep the repository for it instead", err.getMessage());
    }
    /** a name written with its qualifier is the member it qualifies, not a variable of the same name earlier on the line */
    @Test
    void aQualifiedNameIsTheMemberItQualifies() throws Exception {
        assertEquals(List.of(SOURCES + "Batch.java:4"), places(navigation.definitions(SOURCES + "Ledger.java", 5, "batch.run").getPlaces()));
    }
    /** the binding at a word inside a string or a comment is no binding at all, so the first word in the code answers */
    @Test
    void aNameInAStringOrACommentIsPassedOver() throws Exception {
        assertEquals(List.of(SOURCES + "Ledger.java:4"), places(navigation.definitions(SOURCES + "Ledger.java", 5, "run").getPlaces()));
    }
    /**
     * jdt.ls lists every JDK class that implements a JDK interface as well, which no answer could list or read in time,
     * so only the repository's own implementations are listed, a lambda among them
     */
    @Test
    void aJdkInterfacesImplementationsAreTheRepositorysOwn() throws Exception {
        assertEquals(List.of(SOURCES + "Ledger.java:6"), places(navigation.implementations(SOURCES + "Ledger.java", 6, "Runnable").getPlaces()));
    }
    /** a type is referred to in a declaration's header and a parameter as much as in a call, which no caller search lists */
    @Test
    void aTypesReferencesAreEveryLineThatNamesIt() throws Exception {
        assertEquals(List.of(SOURCES + "CardRefunds.java:3", SOURCES + "Orders.java:4"), places(navigation.references(SOURCES + "Refunds.java", 3, "Refunds").getPlaces()));
    }
    /** a JDK class is referred to all over the JDK, which no answer could list, so the agent is sent to grep */
    @Test
    void aLibraryClassesReferencesAreLeftToGrep() {
        IllegalArgumentException err = assertThrows(IllegalArgumentException.class, () -> navigation.references(SOURCES + "CardRefunds.java", 9, "StringBuilder"));
        assertTrue(err.getMessage().startsWith("`StringBuilder` is declared in java.lang.StringBuilder ("), err.getMessage());
        assertTrue(err.getMessage().endsWith(", not in the repository: grep the repository for its name instead"), err.getMessage());
    }
    /** an agent counts lines from a diff or an earlier listing: a name a line or two off is found next to the line asked about */
    @Test
    void aSymbolNearTheLineIsFoundAndItsLineGiven() throws Exception {
        CodeAnswer found = navigation.callers(SOURCES + "Orders.java", 3, "refund");

        assertEquals(5, found.getLine());
        assertEquals(List.of(SOURCES + "Refunds.java:4"), places(navigation.definitions(SOURCES + "Orders.java", 7, "refund").getPlaces()));
    }
    /** a line counted in another version of the file can be far from the name, or past the file's end */
    @Test
    void aSymbolFarFromTheLineIsFoundWhereverTheFileHoldsIt() throws Exception {
        assertEquals(10, navigation.definitions(SOURCES + "CardRefunds.java", 1, "leftPad").getLine());
        assertEquals(5, navigation.callers(SOURCES + "Orders.java", 60, "refund").getLine());
    }
    @Test
    void aSymbolTheFileDoesNotHoldIsNamedWithTheLine() {
        IllegalArgumentException err = assertThrows(IllegalArgumentException.class, () -> navigation.callers(SOURCES + "Orders.java", 4, "leftPad"));
        assertEquals("`leftPad` is nowhere in the code of " + SOURCES + "Orders.java; line 4 reads: public void cancel(Refunds refunds) {", err.getMessage());

        err = assertThrows(IllegalArgumentException.class, () -> navigation.callers(SOURCES + "Orders.java", 60, "leftPad"));
        assertEquals("`leftPad` is nowhere in the code of " + SOURCES + "Orders.java; it has 7 lines", err.getMessage());
    }
    @Test
    void aFileOutsideTheRepositoryIsRefused() {
        IllegalArgumentException err = assertThrows(IllegalArgumentException.class, () -> navigation.definitions("../outside/Orders.java", 1, "Orders"));
        assertEquals("../outside/Orders.java is not a file of the repository", err.getMessage());
    }
    private static List<String> places(List<CodeReference> found) {
        return found.stream().map(reference -> reference.getPlace() + ":" + reference.getLine()).sorted().toList();
    }

    private static class StdoutLog implements Log {
        private static final LogFactory FACTORY = clazz -> new StdoutLog();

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
