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
    /** a field a parameter of the same name hides, and a constructor called and referred to */
    private static final String TALLY = """
            package com.example;

            import java.util.function.Supplier;

            public class Tally {
                private int value;

                public Tally() {
                }
                public int plus(int value) {
                    return value + this.value;
                }
                public Supplier<Tally> fresh() {
                    Tally direct = new Tally();
                    return Tally::new;
                }
                public String label() {
                    return "tally";
                }
                public void set(int value) {
                    this.value = value;
                }
            }
            """;
    /**
     * lines calling two methods of one name, one of them through a longer name or qualifier that ends in the same text
     * ({@code other.tally} is a Shelf, {@code other.held} a Tally), and a method whose own line has neither
     */
    private static final String SHELF = """
            package com.example;

            public class Shelf {
                public String label() {
                    return "shelf";
                }
                public boolean sameAsSub(Shelf subtally, Tally tally) {
                    return subtally.label().equals(tally.label());
                }
                public boolean sameAsOther(Shelf other, Tally tally) {
                    return other.tally.label().equals(tally.label());
                }
                public boolean otherOnly(Shelf other) {
                    return label().equals(other.held.label());
                }
                public String ownLabel(Tally tally) {
                    String label = label();
                    return label + tally.label();
                }
                public boolean subOnly(Shelf subtally, Tally tally) {
                    boolean sub = subtally.label().isEmpty();
                    return sub && tally.label().isEmpty();
                }
                private Shelf tally;
                private Tally held;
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
        Files.writeString(pkg.resolve("Tally.java"), TALLY);
        Files.writeString(pkg.resolve("Shelf.java"), SHELF);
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
        List<CodeReference> declared = navigation.definitions(SOURCES + "Orders.java", 5, "refunds.refund").getPlaces();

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
    /** the name on the line asked about answers before the same name further away, which is another overload */
    @Test
    void theNameOnTheLineAskedAboutAnswersBeforeOneFurtherAway() throws Exception {
        CodeAnswer answer = navigation.definitions(SOURCES + "Prices.java", 4, "format");

        assertEquals(4, answer.getLine());
        assertEquals(List.of(SOURCES + "Prices.java:4"), places(answer.getPlaces()));
    }
    /**
     * a symbol that is no name, alone or qualified, is refused with how to ask: the text of a call or a condition does not
     * say which of its names the agent means
     */
    @Test
    void aSymbolThatIsNoNameIsRefusedWithHowToAsk() {
        for (String symbol : List.of("String.valueOf(value).trim", "Tally::new", "new Tally", "at < tallies.length && tallies[at].plus(1) > 0")) {
            IllegalArgumentException err = assertThrows(IllegalArgumentException.class, () -> navigation.definitions(SOURCES + "Chain.java", 5, symbol));
            assertEquals("`" + symbol + "` is no name: give the symbol's name as written on the line, alone (`save`) or after its qualifier"
                    + " (`order.total`), without arguments, brackets or operators", err.getMessage());
        }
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
    /** jdt.ls gives a keyword no semantic token, so a name qualified with this is still the field, not the parameter before it */
    @Test
    void aNameQualifiedWithThisIsTheField() throws Exception {
        assertEquals(List.of(SOURCES + "Tally.java:6"), places(navigation.definitions(SOURCES + "Tally.java", 11, "this.value").getPlaces()));
    }
    /**
     * a qualified name is taken where the line asked about writes it, as a whole expression before as the end of a longer
     * qualifier and never inside a longer name, and from the nearest line that writes it only when the line asked about
     * does not have the name; a name asked alone is taken where it comes first
     */
    @Test
    void aQualifiedNameIsTakenWhereALineWritesIt() throws Exception {
        assertEquals(List.of(SOURCES + "Tally.java:17"), places(navigation.definitions(SOURCES + "Shelf.java", 8, "tally.label").getPlaces()));
        assertEquals(List.of(SOURCES + "Tally.java:17"), places(navigation.definitions(SOURCES + "Shelf.java", 11, "tally.label").getPlaces()));
        assertEquals(List.of(SOURCES + "Tally.java:17"), places(navigation.definitions(SOURCES + "Shelf.java", 14, "held.label").getPlaces()));
        assertEquals(List.of(SOURCES + "Tally.java:6"), places(navigation.definitions(SOURCES + "Tally.java", 21, "value").getPlaces()));

        CodeAnswer moved = navigation.definitions(SOURCES + "Shelf.java", 16, "tally.label");
        assertEquals(18, moved.getLine());
        assertEquals(List.of(SOURCES + "Tally.java:17"), places(moved.getPlaces()));
    }
    /**
     * a qualified name the line asked about has only in another form is refused with the forms it writes, rather than
     * answered for the parameter there or for the farther line that writes it, which can be another overload
     */
    @Test
    void aQualifiedNameTheLineWritesOtherwiseIsRefusedWithItsForms() {
        String ask = ": ask about it as that line writes it";
        assertEquals("`Prices.format` is not written on line 4 of " + SOURCES + "Prices.java, which has `format`" + ask,
                assertThrows(IllegalArgumentException.class, () -> navigation.definitions(SOURCES + "Prices.java", 4, "Prices.format")).getMessage());
        assertEquals("`this.value` is not written on line 10 of " + SOURCES + "Tally.java, which has `value`" + ask,
                assertThrows(IllegalArgumentException.class, () -> navigation.definitions(SOURCES + "Tally.java", 10, "this.value")).getMessage());
        assertEquals("`tally.label` is not written on line 21 of " + SOURCES + "Shelf.java, which has `subtally.label`" + ask,
                assertThrows(IllegalArgumentException.class, () -> navigation.definitions(SOURCES + "Shelf.java", 21, "tally.label")).getMessage());
        assertEquals("`Tally.label` is not written on line 8 of " + SOURCES + "Shelf.java, which has `subtally.label` and `tally.label`" + ask,
                assertThrows(IllegalArgumentException.class, () -> navigation.definitions(SOURCES + "Shelf.java", 8, "Tally.label")).getMessage());
    }
    /** a qualified name no line writes is refused with how to ask, and a line before the file's first is no line */
    @Test
    void aNameNoLineHasIsRefused() {
        IllegalArgumentException err = assertThrows(IllegalArgumentException.class, () -> navigation.definitions(SOURCES + "Shelf.java", 16, "nowhere.label"));
        assertEquals("`nowhere.label` is no name the compiler resolves in " + SOURCES + "Shelf.java; line 16 reads: public String ownLabel(Tally tally) {:"
                + " no line writes it so; ask on a line that has the name, as that line writes it, or grep the repository for it", err.getMessage());

        err = assertThrows(IllegalArgumentException.class, () -> navigation.definitions(SOURCES + "Shelf.java", 0, "nowhere"));
        assertEquals("`nowhere` is no name the compiler resolves in " + SOURCES + "Shelf.java; it has 26 lines: grep the repository for it instead", err.getMessage());
    }
    /** a constructor is asked about by its class's name where it is declared, and its callers include a reference to it */
    @Test
    void aConstructorsCallersIncludeAReferenceToIt() throws Exception {
        assertEquals(List.of(SOURCES + "Tally.java:14", SOURCES + "Tally.java:15"), places(navigation.callers(SOURCES + "Tally.java", 8, "Tally").getPlaces()));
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
        assertEquals("`leftPad` is no name the compiler resolves in " + SOURCES + "Orders.java; line 4 reads: public void cancel(Refunds refunds) {: grep the repository for it instead",
                err.getMessage());

        err = assertThrows(IllegalArgumentException.class, () -> navigation.callers(SOURCES + "Orders.java", 60, "leftPad"));
        assertEquals("`leftPad` is no name the compiler resolves in " + SOURCES + "Orders.java; it has 7 lines: grep the repository for it instead", err.getMessage());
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
