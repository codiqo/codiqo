package io.codiqo.core.java;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Collectors;

import javax.tools.ToolProvider;

import org.apache.commons.io.FileUtils;
import org.apache.commons.io.FilenameUtils;
import org.apache.commons.lang3.StringUtils;
import org.eclipse.jgit.api.Git;
import org.eclipse.lsp4j.CallHierarchyIncomingCall;
import org.eclipse.lsp4j.CallHierarchyItem;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.SymbolKind;
import org.eclipse.lsp4j.SymbolTag;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.event.Level;

import io.codiqo.api.BuildTool;
import io.codiqo.api.ModuleSet;
import io.codiqo.api.RunArgs;
import io.codiqo.api.logging.Log;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.api.review.CodeAnswer;
import io.codiqo.api.review.CodeReference;
import io.codiqo.jdtls.JdtLspProjectImporter;
import io.codiqo.util.Fetch;
import lombok.Getter;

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
                    <maven.compiler.release>%d</maven.compiler.release>
                    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
                </properties>
                <dependencies>
                    <dependency>
                        <groupId>org.apache.commons</groupId>
                        <artifactId>commons-lang3</artifactId>
                        <version>3.20.0</version>
                    </dependency>
                    <dependency>
                        <groupId>com.lib</groupId>
                        <artifactId>vault</artifactId>
                        <version>1</version>
                        <scope>system</scope>
                        <systemPath>${project.basedir}/lib/vault-1.jar</systemPath>
                    </dependency>
                    <dependency>
                        <groupId>org.projectlombok</groupId>
                        <artifactId>lombok</artifactId>
                        <version>1</version>
                        <scope>system</scope>
                        <systemPath>%s</systemPath>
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
    /** a field of a type the classpath does not have, and a method of Object called on an interface */
    private static final String BROKEN = """
            package com.example;

            public class Broken {
                private Missing missing;
                public int hash(Runnable later) {
                    return later.hashCode();
                }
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
    /**
     * a library built into a jar without its sources: overloads, parameters of a type variable and of a nested type, two
     * nested types of one name with the same method, a type with a constant of its own name, members whose declaration
     * no decompiled text writes (a record's accessor, an enum's values), and a method named as Kotlin compiles an internal one
     */
    private static final String VAULT = """
            package com.lib;

            import java.util.List;
            import java.util.Map;

            public class Vault<K extends Comparable<K>> {
                public static final String NAME = "vault";

                public void put(String key) {
                }
                public void put(String key, int count) {
                }
                public void put(K key, List<String> values) {
                }
                public void raw(Map.Entry<String, Integer> entry) {
                }
                public <T> T first(List<? extends T> values) {
                    return values.get(0);
                }
                public record Coin(int cents) {
                }
                public enum Mode {
                    FAST, SAFE, Mode
                }
                public static class Left {
                    public interface Callback {
                        void left();
                    }
                    public static class Builder {
                        public Builder left() {
                            return this;
                        }
                        public Builder name(String name) {
                            return this;
                        }
                    }
                }
                public static class Right {
                    public interface Callback {
                        void right();
                    }
                    public static class Builder {
                        public Builder name(String name) {
                            return this;
                        }
                        public Builder copy(Builder other) {
                            return other;
                        }
                        public void copied() {
                        }
                    }
                }
                public @interface Mark {
                }
                public String seal$vault_core() {
                    return "sealed";
                }
                private static void seal$lambda$0() {
                }
                private static void seal$local() {
                }
                public static class Annex extends Vault<String> {
                }
                public static class $Odd {
                    public static class Keyhole {
                    }
                }
            }
            """;
    private static final String PRICE = """
            package com.example;

            public record Price(int cents, String label) {
            }
            """;
    /** a class whose imports and superclass come from a library the classpath does not have, one import cut short */
    private static final String ADRIFT = """
            package com.example;

            import org.gone.StringUtils;
            import org.gone.Outer.Inner;
            import module java.sql;
            import static org.gone.Vault.seal;
            import static org.gone.Rack.Slot;
            import static com.lib.Vault.Vanished;
            import static com.lib.Vault.NAME;
            import static com.lib.Vault.Annex.Coin;
            import static com.example.Adrift.CLOSED;
            import static com.example.Account.getTotal;
            import static org.gone.Factories.Shelf;
            import static com.lib.Vault;
            import static com.example.Heir.Fields;
            import static com.example.Heir.Keys.total;
            import static com.example.Siren.Muted;
            import static com.example.Siren.Distant.Fields;
            import static Unfinished;

            public class Adrift extends org.gone.Parent {
                public int length() {
                    return StringUtils.length("a");
                }
            }
            """;
    /** one use of each of the library's declarations, a line each */
    private static final String SAFE = """
            package com.example;

            import com.lib.Vault;
            import java.util.List;
            import java.util.Map;

            public class Safe {
                @Vault.Mark
                public void fill(Vault<String> vault, Vault.Coin coin, Vault.Left.Builder left, Vault.Right.Builder right) {
                    vault.put("a", 2);
                    vault.put("a", List.of());
                    vault.raw(Map.entry("a", 1));
                    vault.first(List.of());
                    String name = Vault.NAME;
                    left.name("l");
                    right.name("r");
                    right.copy(null);
                    int cents = coin.cents();
                    Object modes = Vault.Mode.values();
                    Vault.Right.Callback callback = right::copied;
                    callback.right();
                }
            }
            """;
    /** calls two overloads of a library's method and one of its constructors, and refers to a method of its own */
    private static final String REFILL = """
            package com.example;

            import com.lib.Vault;

            public class Refill {
                public void again(Vault<String> vault) {
                    vault.put("b", 3);
                    vault.put("b");
                    new Vault.Left.Builder();
                }
                public java.util.function.Supplier<String> lazily() {
                    return this::label;
                }
                private String label() {
                    return "refill";
                }
            }
            """;
    /** a class with two constructors, the second called, by a method nothing calls */
    private static final String RECEIPT = """
            package com.example;

            public class Receipt {
                public Receipt() {
                }
                public Receipt(String order) {
                }
                public static Object of(String order) {
                    return new Receipt(order);
                }
            }
            """;
    /**
     * two fields with getters Lombok generates, the first read both ways and the second through its getter alone, an
     * interface whose method is referred to, an anonymous class that calls its own method and one of a class inside it, and
     * a class that overrides a generated getter
     */
    private static final String ACCOUNT = """
            package com.example;

            import java.nio.file.SimpleFileVisitor;

            public class Account {
                @lombok.Getter
                private final String total = "0";
                @lombok.Getter
                private final String owner = "A-1";

                public String direct() {
                    return total;
                }
                public String generated() {
                    return getTotal() + getOwner();
                }
                public interface Rate {
                    int rated(int cents);
                }
                public static class Flat implements Rate {
                    public int rated(int cents) {
                        return cents;
                    }
                }
                public Rate same(Rate rate) {
                    return rate::rated;
                }
                public Object visitor() {
                    return new SimpleFileVisitor<String>() {
                        private boolean skipped(String file) {
                            return file.isEmpty();
                        }
                        @Override
                        public String toString() {
                            return "skipped " + skipped("a") + new Helper().helped();
                        }
                        class Helper {
                            int helped() {
                                return 1;
                            }
                        }
                    };
                }
                public static class Joint extends Account {
                    @Override
                    public String getTotal() {
                        return "1";
                    }
                }
            }
            """;
    private static final String BASE = """
            package com.other;

            public class Base {
                void hidden() {
                }
                protected void shown() {
                }
                public interface Named {
                    void called();
                }
            }
            """;
    private static final String HEIR = """
            package com.example;

            @lombok.experimental.FieldNameConstants public abstract class Heir extends com.other.Base implements com.other.Base.Named {
            }
            """;
    private static final String DESK = """
            package com.example;

            public class Desk {
                @lombok.experimental.Delegate
                private final Comparable<String> name = "desk";

                public String open() {
                    return "open";
                }
                public String reopen() {
                    return open();
                }
            }
            """;
    private static final String ALARM = """
            package com.example;

            public class Alarm {
                public void ring(String why) {
                }
                interface Bell { void strike(); }
                public Bell later() {
                    return () -> {
                        ring("lambda");
                        new Bell() {
                            @Deprecated
                            public void strike() {
                                ring("anonymous class in a lambda");
                                Bell last = () -> ring("lambda in it");
                            }
                        }.strike();
                    };
                }
                public void now() {
                    ring("method");
                }
            }
            """;
    private static final String SIREN = """
            package com.example;

            @Deprecated public class Siren {
                protected Siren() {
                }
                static class Loud extends Siren {
                    static final String NAME = String.valueOf(1);
                }
                static class Quiet extends Siren {
                    Quiet() {
                        super();
                    }
                }
                abstract static class Distant extends Heir {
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
    /** what a definition's refusal adds when no type has the name either */
    private static final String NOT_BY_NAME = ". Looked for by its name, no type on the classpath of the file's module has it either;"
            + " a member is found as `Type.member`, and a type not found by its simple name may still be found by its full name";

    @TempDir
    static Path root;

    private static Git git;
    private static Fetch fetch;
    private static JdtLspProjectImporter importer;
    private static JdtCodeNavigation navigation;

    @BeforeAll
    static void importProject() throws Exception {
        /** the JDK running the language server is attached without its sources, another one installed here may have them */
        File lombok = new File(Getter.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Files.writeString(root.resolve("pom.xml"), POM.formatted(Runtime.version().feature(), lombok));
        jarWithoutSources(Files.createDirectories(root.resolve("lib")).resolve("vault-1.jar"), "com/lib/Vault.java", VAULT);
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
        Files.writeString(pkg.resolve("Safe.java"), SAFE);
        Files.writeString(pkg.resolve("Refill.java"), REFILL);
        Files.writeString(pkg.resolve("Receipt.java"), RECEIPT);
        Files.writeString(pkg.resolve("Account.java"), ACCOUNT);
        Files.writeString(pkg.resolve("Price.java"), PRICE);
        Files.writeString(pkg.resolve("Adrift.java"), ADRIFT);
        Files.writeString(pkg.resolve("Heir.java"), HEIR);
        Files.writeString(pkg.resolve("Desk.java"), DESK);
        Files.writeString(pkg.resolve("Alarm.java"), ALARM);
        Files.writeString(pkg.resolve("Siren.java"), SIREN);
        Files.writeString(Files.createDirectories(root.resolve("src/main/java/com/other")).resolve("Base.java"), BASE);
        Files.writeString(Files.createDirectories(root.resolve(TEST_SOURCES)).resolve("OrdersCheck.java"), ORDERS_CHECK);

        RunArgs args = new RunArgs();
        args.setBuildTool(BuildTool.MAVEN);
        args.setJavaHome(new File(System.getProperty("java.home")));
        args.getAgents().add(new File(System.getProperty("codiqo.test.lombokAgent")));
        git = Git.init().setDirectory(root.toFile()).call();
        args.setGit(git.getRepository());
        fetch = new Fetch(args);
        importer = new JdtLspProjectImporter(StdoutLog.FACTORY, args, fetch);
        importer.load(ModuleSet.of());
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
     * code comes from the language server, which decompiles the class.
     */
    @Test
    void aLibraryMethodsDefinitionComesWithItsCode() throws Exception {
        List<CodeReference> declared = navigation.definitions(SOURCES + "CardRefunds.java", 10, "StringUtils.leftPad").getPlaces();

        assertEquals(List.of("org.apache.commons.lang3.StringUtils (commons-lang3-3.20.0.jar)"), declared.stream().map(CodeReference::getPlace).toList());
        assertTrue(declared.getFirst().getExcerpt().contains("leftPad("), declared.getFirst().getExcerpt());
    }
    /**
     * jdt.ls decompiles a library's class and points every definition in it at the first line, so the member is
     * placed by its signature: one overload of three, a parameter of a type variable or a nested type, and a method two
     * nested types of one name both declare
     */
    @Test
    void aMemberOfALibraryWithoutSourcesIsShownWhereItIsDeclared() throws Exception {
        assertEquals(List.of("public class Vault<K extends Comparable<K>> {"), declaredInVault(9, "Vault"));
        assertEquals(List.of("public void put(String var1, int var2) {"), declaredInVault(10, "vault.put"));
        assertEquals(List.of("public void put(K var1, List<String> var2) {"), declaredInVault(11, "vault.put"));
        assertEquals(List.of("public void raw(Map.Entry<String, Integer> var1) {"), declaredInVault(12, "vault.raw"));
        assertEquals(List.of("public <T> T first(List<? extends T> var1) {"), declaredInVault(13, "vault.first"));
        assertEquals(List.of("public static final String NAME = \"vault\";"), declaredInVault(14, "Vault.NAME"));
        assertEquals(List.of("public Builder copy(Builder var1) {"), declaredInVault(17, "right.copy"));

        assertEquals(List.of("void right();"), declaredInVault(21, "callback.right"));
    }
    /** two nested types of one name are told apart by the types around them, interfaces too, which the call hierarchy does not name */
    @Test
    void aLibrarysNestedTypesOfOneNameAreToldApart() throws Exception {
        assertEquals(List.of("public static class Left {"), declaredInVault(9, "Vault.Left"));
        assertEquals(List.of("public @interface Mark {"), declaredInVault(8, "Vault.Mark"));
        assertEquals(List.of("public static enum Mode {"), declaredInVault(19, "Vault.Mode"));

        assertEquals(List.of("public interface Callback {"), declaredInVault(20, "Right.Callback"));
        CodeReference callback = navigation.definitions(SOURCES + "Safe.java", 20, "Right.Callback").getPlaces().getFirst();
        assertTrue(callback.getExcerpt().lines().skip(DEFINITION_CONTEXT + 1).findFirst().orElseThrow().contains("void right();"), callback.getExcerpt());

        CodeReference left = navigation.definitions(SOURCES + "Safe.java", 15, "left.name").getPlaces().getFirst();
        CodeReference right = navigation.definitions(SOURCES + "Safe.java", 16, "right.name").getPlaces().getFirst();
        assertTrue(left.getLine() < right.getLine(), left.getLine() + " and " + right.getLine());
        assertTrue(right.getExcerpt().contains("Builder copy(Builder var1)"), right.getExcerpt());
    }
    /** a member no decompiled text writes is shown at the type that has it */
    @Test
    void aLibraryMemberItsTextLeavesOutIsShownAtItsType() throws Exception {
        assertEquals(List.of("public static record Coin(int cents) {"), declaredInVault(18, "coin.cents"));
        assertEquals(List.of("public static enum Mode {"), declaredInVault(19, "Mode.values"));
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
    /** a lombok that calls a method the server's compiler no longer has fails every lookup in a class with a delegate */
    @Test
    void aClassWithADelegateHasItsCallers() throws Exception {
        assertEquals(List.of(SOURCES + "Desk.java:11"), places(navigation.callers(SOURCES + "Desk.java", 7, "open").getPlaces()));
    }
    /**
     * The server's own search names the method of an anonymous class in a lambda by a place its model of the file does not
     * have, and one such caller failed the search for all of them.
     */
    @Test
    void aCallerInAnAnonymousClassInALambdaIsListedWithTheOthers() throws Exception {
        List<CodeReference> callers = navigation.callers(SOURCES + "Alarm.java", 4, "ring").getPlaces();

        assertEquals(List.of(SOURCES + "Alarm.java:13", SOURCES + "Alarm.java:14", SOURCES + "Alarm.java:20", SOURCES + "Alarm.java:9"), places(callers));
        assertEquals(List.of("now() : void", "strike() : void", "strike() : void", "strike() : void"), callers.stream().map(CodeReference::getMember).sorted().toList());
        assertEquals(places(callers), places(navigation.callers(SOURCES + "Alarm.java", 20, "ring").getPlaces()));
    }
    /** the kind and the tags travel as numbers, which a plain Gson reads as null without a word */
    @Test
    void theExtensionsCallersKeepTheirKindAndTags() throws Exception {
        Range ring = new Range(new Position(3, 4), new Position(4, 5));
        CallHierarchyItem item = new CallHierarchyItem("ring(String)", SymbolKind.Method, root.resolve(SOURCES + "Alarm.java").toUri().toString(), ring, ring);

        List<CallHierarchyItem> callers = importer.callHierarchyIncomingCalls(item).get(ANSWER_SECONDS, TimeUnit.SECONDS).stream()
                .map(CallHierarchyIncomingCall::getFrom).toList();

        assertEquals(Set.of(SymbolKind.Method), callers.stream().map(CallHierarchyItem::getKind).collect(Collectors.toSet()));
        assertEquals(List.of("strike() : void"), callers.stream().filter(from -> List.of(SymbolTag.Deprecated).equals(from.getTags())).map(CallHierarchyItem::getName).toList());
    }
    /** a class without a constructor calls its superclass's from code no file has, which failed the search as well */
    @Test
    void aClassWithoutAConstructorCallsItsSuperclassesOnce() throws Exception {
        List<CodeReference> callers = navigation.callers(SOURCES + "Siren.java", 4, "Siren").getPlaces();

        assertEquals(List.of(SOURCES + "Siren.java:11", SOURCES + "Siren.java:6"), places(callers));
        assertEquals(List.of("Loud", "Quiet()"), callers.stream().map(CodeReference::getMember).sorted().toList());
    }
    /**
     * References leave the tests out, since a type is named in every test of it, and the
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
    /**
     * asked right after the {@code ::}, jdt.ls names the method of the interface the reference is assigned to
     * (Supplier.get, Callback.right), whose callers and code are not those of the method referred to
     */
    @Test
    void aMethodReferenceIsTheMethodItRefersTo() throws Exception {
        assertEquals(List.of(SOURCES + "Refill.java:12"), places(navigation.callers(SOURCES + "Refill.java", 12, "label").getPlaces()));
        assertEquals(List.of(SOURCES + "Refill.java:14"), places(navigation.definitions(SOURCES + "Refill.java", 12, "label").getPlaces()));
        assertEquals(List.of(SOURCES + "Refill.java:12"), places(navigation.references(SOURCES + "Refill.java", 12, "label").getPlaces()));

        assertEquals(List.of(SOURCES + "Safe.java:20"), places(navigation.callers(SOURCES + "Safe.java", 20, "copied").getPlaces()));
        assertEquals(List.of("public void copied() {"), declaredInVault(20, "copied"));
    }
    /**
     * Lombok places the getter it generates at the field's annotation, where the field's own declaration starts as well: a
     * search from there finds the callers of the one for the other
     */
    @Test
    void aFieldAndTheGetterLombokGeneratesHaveTheirOwnCallers() throws Exception {
        assertEquals(List.of(SOURCES + "Account.java:12"), places(navigation.callers(SOURCES + "Account.java", 7, "total").getPlaces()));
        assertEquals(List.of(SOURCES + "Account.java:15"), places(navigation.callers(SOURCES + "Account.java", 15, "getTotal").getPlaces()));
    }
    /**
     * jdt.ls looks for no implementation at a method reference, so it is asked at the method's declaration then; the
     * declaration of a getter Lombok generates is its field, which nothing overrides
     */
    @Test
    void implementationsAreFoundFromAMethodReferenceAndFromAGeneratedGetter() throws Exception {
        assertEquals(List.of(SOURCES + "Account.java:46"), places(navigation.implementations(SOURCES + "Account.java", 15, "getTotal").getPlaces()));
        assertEquals(List.of(SOURCES + "Account.java:21"), places(navigation.implementations(SOURCES + "Account.java", 26, "rated").getPlaces()));
        assertEquals(List.of(SOURCES + "Account.java:21"), places(navigation.implementations(SOURCES + "Account.java", 18, "rated").getPlaces()));
    }
    /**
     * nothing found is no answer where the search can miss callers: at a use, which is missing from it (JDT finds no call of
     * Object's methods on an interface), from a class's name, from which it searches one of the constructors, of a field,
     * which a generated getter reads, and in an anonymous class; a method nothing calls is told so where it is declared
     */
    @Test
    void noCallersIsAnAnswerOnlyWhereAMethodIsDeclared() throws Exception {
        assertEquals(List.of(), navigation.callers(SOURCES + "Receipt.java", 8, "of").getPlaces());

        String missed = ", where it can miss callers: grep the repository for it instead";
        String listed = ", where it can miss callers: find_references lists where a type or a field is used";
        assertEquals("the language server finds no caller of `later.hashCode` from line 6 of " + SOURCES + "Broken.java" + missed,
                assertThrows(IllegalArgumentException.class, () -> navigation.callers(SOURCES + "Broken.java", 6, "later.hashCode")).getMessage());
        assertEquals("the language server finds no caller of `Receipt` from line 3 of " + SOURCES + "Receipt.java" + listed,
                assertThrows(IllegalArgumentException.class, () -> navigation.callers(SOURCES + "Receipt.java", 3, "Receipt")).getMessage());
        assertEquals(List.of(SOURCES + "Receipt.java:9"), places(navigation.callers(SOURCES + "Receipt.java", 6, "Receipt").getPlaces()));
        assertEquals("the language server finds no caller of `owner` from line 9 of " + SOURCES + "Account.java" + listed,
                assertThrows(IllegalArgumentException.class, () -> navigation.callers(SOURCES + "Account.java", 9, "owner")).getMessage());
        assertEquals("the language server finds no caller of `skipped` from line 30 of " + SOURCES + "Account.java" + missed,
                assertThrows(IllegalArgumentException.class, () -> navigation.callers(SOURCES + "Account.java", 30, "skipped")).getMessage());
        assertEquals("the language server finds no caller of `helped` from line 38 of " + SOURCES + "Account.java" + missed,
                assertThrows(IllegalArgumentException.class, () -> navigation.callers(SOURCES + "Account.java", 38, "helped")).getMessage());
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
        String byName = ask + NOT_BY_NAME;
        assertEquals("`Prices.format` is not written on line 4 of " + SOURCES + "Prices.java, which has `format`" + ask,
                assertThrows(IllegalArgumentException.class, () -> navigation.callers(SOURCES + "Prices.java", 4, "Prices.format")).getMessage());
        assertEquals("`this.value` is not written on line 10 of " + SOURCES + "Tally.java, which has `value`" + byName,
                assertThrows(IllegalArgumentException.class, () -> navigation.definitions(SOURCES + "Tally.java", 10, "this.value")).getMessage());
        assertEquals("`tally.label` is not written on line 21 of " + SOURCES + "Shelf.java, which has `subtally.label`" + byName,
                assertThrows(IllegalArgumentException.class, () -> navigation.definitions(SOURCES + "Shelf.java", 21, "tally.label")).getMessage());
        assertEquals("`Tally.label` is not written on line 8 of " + SOURCES + "Shelf.java, which has `subtally.label` and `tally.label`" + ask,
                assertThrows(IllegalArgumentException.class, () -> navigation.callers(SOURCES + "Shelf.java", 8, "Tally.label")).getMessage());
    }
    /** a qualified name no line writes is refused with how to ask, and a line before the file's first is no line */
    @Test
    void aNameNoLineHasIsRefused() {
        IllegalArgumentException err = assertThrows(IllegalArgumentException.class, () -> navigation.definitions(SOURCES + "Shelf.java", 16, "nowhere.label"));
        assertEquals("`nowhere.label` is no name the compiler resolves in " + SOURCES + "Shelf.java; line 16 reads: public String ownLabel(Tally tally) {:"
                + " no line writes it so; ask on a line that has the name, as that line writes it, or grep the repository for it" + NOT_BY_NAME, err.getMessage());

        err = assertThrows(IllegalArgumentException.class, () -> navigation.definitions(SOURCES + "Shelf.java", 0, "nowhere"));
        assertEquals("`nowhere` is no name the compiler resolves in " + SOURCES + "Shelf.java; it has 26 lines: grep the repository for it instead" + NOT_BY_NAME, err.getMessage());
    }
    /**
     * a class without sources has no position jdt.ls could search a member's callers from, so the search starts from the
     * name asked about: one overload of three, a constructor, a constant, an interface's method and a JDK method
     */
    @Test
    void aMemberOfALibraryWithoutSourcesHasItsCallersListed() throws Exception {
        assertEquals(List.of(SOURCES + "Refill.java:7", SOURCES + "Safe.java:10"), places(navigation.callers(SOURCES + "Safe.java", 10, "vault.put").getPlaces()));
        assertEquals(List.of(SOURCES + "Refill.java:8"), places(navigation.callers(SOURCES + "Refill.java", 8, "vault.put").getPlaces()));
        assertEquals(List.of(SOURCES + "Refill.java:9"), places(navigation.callers(SOURCES + "Refill.java", 9, "Left.Builder").getPlaces()));
        assertEquals(List.of(SOURCES + "Safe.java:14"), places(navigation.callers(SOURCES + "Safe.java", 14, "Vault.NAME").getPlaces()));
        assertEquals(List.of(SOURCES + "Safe.java:21"), places(navigation.callers(SOURCES + "Safe.java", 21, "callback.right").getPlaces()));
        assertEquals(List.of(SOURCES + "CardRefunds.java:10"), places(navigation.callers(SOURCES + "CardRefunds.java", 10, "log.append").getPlaces()));
    }
    /** asked at the name of a type, the search from there would list the callers of the repository's method around the name */
    @Test
    void aTypeOfALibraryWithoutSourcesIsLeftToGrep() {
        IllegalArgumentException err = assertThrows(IllegalArgumentException.class, () -> navigation.callers(SOURCES + "Safe.java", 9, "Vault.Coin"));
        assertEquals("`Vault.Coin` is declared in com.lib.Vault (vault-1.jar), not in the repository: grep the repository for its name instead", err.getMessage());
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
    /** an agent goes on from a library's class to one it names, which no file of the repository writes */
    @Test
    void aTypeTheFileDoesNotHoldIsFoundByItsName() throws Exception {
        assertEquals(List.of("public class Vault<K extends Comparable<K>> {"), declaredByName("Vault"));
        assertEquals(List.of("public static record Coin(int cents) {"), declaredByName("Coin"));
        assertEquals(List.of("public static class Left {"), declaredByName("com.lib.Vault.Left"));
        assertEquals(List.of("public static class Builder {"), declaredByName("Left.Builder"));
        assertEquals(List.of("public @interface Mark {"), declaredByName("Vault.Mark"));

        CodeAnswer own = navigation.definitions(SOURCES + "Orders.java", 4, "Tally");
        assertTrue(own.isByName());
        assertEquals(List.of(SOURCES + "Tally.java:5"), places(own.getPlaces()));

        CodeReference jdk = navigation.definitions(SOURCES + "Orders.java", 4, "AbstractStringBuilder").getPlaces().getFirst();
        assertTrue(jdk.getExcerpt().contains("class AbstractStringBuilder"), jdk.getExcerpt());
    }
    /** every overload is shown, since a name alone does not say which is meant, and only the named type's own members */
    @Test
    void aMemberTheFileDoesNotHoldIsFoundInTheTypeItNames() throws Exception {
        assertEquals(List.of("public void put(String var1) {", "public void put(String var1, int var2) {", "public void put(K var1, List<String> var2) {"), declaredByName("Vault.put"));
        assertEquals(List.of("public static final String NAME = \"vault\";"), declaredByName("com.lib.Vault.NAME"));
        assertEquals(List.of("public Builder copy(Builder var1) {"), declaredByName("Right.Builder.copy"));

        assertEquals(List.of(SOURCES + "Prices.java:4", SOURCES + "Prices.java:7"), places(navigation.definitions(SOURCES + "Orders.java", 4, "Prices.format").getPlaces()));
        assertEquals(List.of(SOURCES + "Tally.java:17"), places(navigation.definitions(SOURCES + "Shelf.java", 8, "Tally.label").getPlaces()));
        assertTrue(navigation.definitions(SOURCES + "Orders.java", 4, "java.lang.CharSequence.charAt").getPlaces().getFirst().getExcerpt().contains("char charAt(int"));
    }
    /** a type's inherited member is shown where it is declared, so the agent need not walk up the types itself */
    @Test
    void anInheritedMemberIsFoundInTheTypeThatDeclaresIt() throws Exception {
        assertEquals(List.of(SOURCES + "Account.java:11"), places(navigation.definitions(SOURCES + "Orders.java", 4, "Joint.direct").getPlaces()));
    }
    /** a member without an access modifier is not inherited in another package, but an interface's is public */
    @Test
    void aMemberOfAnotherPackageIsFoundOnlyWhenItIsInherited() throws Exception {
        String base = "src/main/java/com/other/Base.java";
        assertEquals(List.of(base + ":6"), places(navigation.definitions(SOURCES + "Orders.java", 4, "Heir.shown").getPlaces()));
        assertEquals(List.of(base + ":9"), places(navigation.definitions(SOURCES + "Orders.java", 4, "Heir.called").getPlaces()));
        assertEquals(List.of(base + ":4"), places(navigation.definitions(SOURCES + "Orders.java", 4, "Base.hidden").getPlaces()));

        IllegalArgumentException err = assertThrows(IllegalArgumentException.class, () -> navigation.definitions(SOURCES + "Orders.java", 4, "Heir.hidden"));
        assertTrue(err.getMessage().contains("`hidden` is neither written in `com.example.Heir` nor inherited from a type it extends or implements"), err.getMessage());
    }
    /** HashSet names Set as well as extending AbstractSet, and only the class it inherits from has the method's code */
    @Test
    void aMemberInheritedFromBothIsFoundInTheSuperclass() throws Exception {
        List<CodeReference> found = navigation.definitions(SOURCES + "Orders.java", 4, "java.util.HashSet.containsAll").getPlaces();
        assertEquals(1, found.size(), found.toString());
        assertTrue(found.getFirst().getPlace().startsWith("java.util.AbstractCollection "), found.getFirst().getPlace());
    }
    @Test
    void aRecordsComponentIsFoundInItsHeader() throws Exception {
        assertEquals(List.of(SOURCES + "Price.java:3"), places(navigation.definitions(SOURCES + "Orders.java", 4, "Price.cents").getPlaces()));
    }
    /** commons-lang3's StringUtils is on the classpath, but it is not the one the file imports */
    @Test
    void aNameFromALibraryTheClasspathLacksIsRefused() throws Exception {
        IllegalArgumentException err = assertThrows(IllegalArgumentException.class, () -> navigation.definitions(SOURCES + "Adrift.java", 7, "StringUtils.length"));
        assertTrue(err.getMessage().contains("It may be declared in `org.gone.StringUtils`, which the classpath"), err.getMessage());

        Map<String, String> missing = Map.ofEntries(
                Map.entry("org.gone.StringUtils.length", "org.gone.StringUtils"),
                Map.entry("org.gone.Outer.run", "org.gone.Outer.Inner"),
                Map.entry("org.gone.Vault.put", "org.gone.Vault"),
                Map.entry("org.gone.Rack.Slot.run", "org.gone.Rack"),
                Map.entry("Slot.run", "org.gone.Rack"),
                Map.entry("Rack.Slot.run", "org.gone.Rack"),
                Map.entry("Outer.Inner.run", "org.gone.Outer.Inner"),
                Map.entry("CLOSED.run", "org.gone.Parent"),
                Map.entry("Muted.run", "com.example.Siren.Muted"),
                Map.entry("Shelf.vanished", "org.gone.Factories"),
                Map.entry("com.lib.Vault.Vanished.run", "com.lib.Vault.Vanished"),
                Map.entry("Vanished.run", "com.lib.Vault.Vanished"));
        missing.forEach((asked, imported) -> {
            IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> navigation.definitions(SOURCES + "Adrift.java", 7, asked));
            assertTrue(refused.getMessage().contains("It may be declared in `" + imported + "`, which the classpath"), asked + ": " + refused.getMessage());
        });
        err = assertThrows(IllegalArgumentException.class, () -> navigation.definitions(SOURCES + "Adrift.java", 7, "java.sql.Connection.unwrapAll"));
        assertTrue(err.getMessage().contains("`unwrapAll` is neither written in `java.sql.Connection`"), err.getMessage());
        err = assertThrows(IllegalArgumentException.class, () -> navigation.definitions(SOURCES + "Adrift.java", 7, "com.lib.Vault.NAME.length"));
        assertTrue(err.getMessage().contains("no type on the classpath of the file's module has it either"), err.getMessage());
        for (String generated : List.of("getTotal.length", "Fields.total", "total.length")) {
            err = assertThrows(IllegalArgumentException.class, () -> navigation.definitions(SOURCES + "Adrift.java", 7, generated));
            assertFalse(err.getMessage().contains("It may be declared in"), err.getMessage());
        }
        err = assertThrows(IllegalArgumentException.class, () -> navigation.definitions(SOURCES + "Adrift.java", 7, "Vault.copy"));
        assertTrue(err.getMessage().contains("`copy` is neither written in `com.lib.Vault`"), err.getMessage());
        assertEquals(1, navigation.definitions(SOURCES + "Adrift.java", 7, "Coin.cents").getPlaces().size());
        assertEquals(3, navigation.definitions(SOURCES + "Adrift.java", 7, "Vault.put").getPlaces().size());

        err = assertThrows(IllegalArgumentException.class, () -> navigation.definitions(SOURCES + "Orders.java", 4, "Adrift.close"));
        assertTrue(err.getMessage().contains("It may be declared in `org.gone.Parent`, which the classpath"), err.getMessage());
    }
    @Test
    void aMemberTheNamedTypeDoesNotHaveIsRefused() {
        IllegalArgumentException err = assertThrows(IllegalArgumentException.class, () -> navigation.definitions(SOURCES + "Orders.java", 4, "Vault.copy"));
        assertTrue(err.getMessage().startsWith("`Vault.copy` is no name the compiler resolves in " + SOURCES + "Orders.java"), err.getMessage());
        assertTrue(err.getMessage().endsWith(". Looked for by its name, `copy` is neither written in `com.lib.Vault` nor inherited from a type it extends or implements:"
                + " it does not exist there, or a tool such as Lombok or the compiler generates it"), err.getMessage());
    }
    /** an agent writes a library's package or outer type from memory: the type of that name is named, not shown as if it had been asked for */
    @Test
    void aTypeAskedForInTheWrongPlaceIsNamedWhereItIs() throws Exception {
        String nowhere = ". Looked for by its name, no type on the classpath of the file's module has it either. The classpath has ";
        String ask = ": ask by that full name if it is what you mean";
        assertEquals(nowhere + "`com.lib.Vault`" + ask, byNameRefusal("com.lib.internal.Vault"));
        assertEquals(nowhere + "`com.lib.Vault`" + ask, byNameRefusal("com.lib.internal.Vault.put"));
        assertEquals(nowhere + "`com.lib.Vault.Coin`" + ask, byNameRefusal("com.lib.Coin"));
        assertEquals(List.of("public static record Coin(int cents) {"), declaredByName("com.lib.Vault.Coin"));

        String elsewhere = byNameRefusal("Ledger.Coin");
        assertTrue(elsewhere.contains("`Coin` is neither written in `com.example.Ledger` nor inherited"), elsewhere);
        assertTrue(elsewhere.endsWith(". The classpath has `com.lib.Vault.Coin`" + ask), elsewhere);

        assertEquals(nowhere + "`com.lib.Vault.Right.Builder`" + ask, byNameRefusal("com.wrong.Vault.Right.Builder"));
        assertEquals(nowhere + "`com.lib.Vault.Right.Callback`" + ask, byNameRefusal("com.wrong.Right.Callback"));

        assertEquals(NOT_BY_NAME, byNameRefusal("com.example.security.TokenFilter"));
        assertEquals(nowhere + "`com.lib.Vault.Left.Builder`, `com.lib.Vault.Right.Builder`" + ask, byNameRefusal("com.lib.Builder"));
        assertEquals(nowhere + "`com.lib.Vault`" + ask, byNameRefusal("com.lib.util.Vault"));
        assertEquals(nowhere + "`com.lib.Vault`, `java.nio.file.SimpleFileVisitor`" + ask, byNameRefusal("com.wrong.Vault.SimpleFileVisitor"));

        String nested = byNameRefusal("Vault.Builder");
        assertTrue(nested.endsWith(". The classpath has `com.lib.Vault.Left.Builder`, `com.lib.Vault.Right.Builder`" + ask), nested);

        String odd = byNameRefusal("com.lib.Vault.$Odd.Coin");
        assertTrue(odd.contains("`Coin` is neither written in "), odd);
        assertEquals(NOT_BY_NAME, byNameRefusal("com.wrong.Keyhole"));
        assertEquals(NOT_BY_NAME, byNameRefusal("org.nowhere.Builder"));
        assertEquals(NOT_BY_NAME, byNameRefusal("com.lib.Nowhere"));
    }
    /** Kotlin compiles an internal function under its name and its module's, which only the class file tells */
    @Test
    void aMemberCompiledUnderALongerNameIsNamedAsTheClassHasIt() throws Exception {
        String refusal = byNameRefusal("Vault.seal");
        assertTrue(refusal.endsWith(". The classpath has `com.lib.Vault.seal$vault_core`: ask by that full name if it is what you mean"), refusal);
        assertTrue(byNameRefusal("Vault.Annex.seal").endsWith(". The classpath has `com.lib.Vault.seal$vault_core`: ask by that full name if it is what you mean"));
        assertEquals(List.of("public String seal$vault_core() {"), declaredByName("com.lib.Vault.seal$vault_core"));
    }
    /** what the compiler adds to a type is written nowhere, so the type itself is shown */
    @Test
    void aGeneratedMemberIsFoundAtItsType() throws Exception {
        assertEquals(List.of("public static record Coin(int cents) {"), declaredByName("Coin.cents"));
        assertEquals(List.of("public static enum Mode {"), declaredByName("Vault.Mode.values"));
    }
    /** a name dozens of types share would take the code of each to answer, so the agent chooses one of them */
    @Test
    void aNameManyTypesShareIsRefusedWithTheirFullNames() {
        IllegalArgumentException err = assertThrows(IllegalArgumentException.class, () -> navigation.definitions(SOURCES + "Orders.java", 4, "Builder"));
        assertTrue(err.getMessage().endsWith(" fit that name: write out the full name of the type you mean"), err.getMessage());
        assertTrue(err.getMessage().contains("`com.lib.Vault.Left.Builder`"), err.getMessage());
    }
    /** the file's own import decides which of the types of one name is meant, as it does for the compiler */
    @Test
    void aNameTheFileImportsIsTheImportedType() throws Exception {
        List<CodeReference> found = navigation.definitions(SOURCES + "Safe.java", 9, "List.removeIf").getPlaces();
        assertEquals(1, found.size(), found.toString());
        assertTrue(found.getFirst().getPlace().startsWith("java.util.Collection "), found.getFirst().getPlace());
    }
    /** java.search.scope is main for the analysis's sake, which must not hide test code from an agent */
    @Test
    void aTestTypeIsFoundByItsName() throws Exception {
        assertEquals(List.of(TEST_SOURCES + "OrdersCheck.java:4"), places(navigation.definitions(TEST_SOURCES + "OrdersCheck.java", 5, "OrdersCheck.cancelsOneOrder").getPlaces()));
        assertEquals(List.of(TEST_SOURCES + "OrdersCheck.java:3"), places(navigation.definitions(SOURCES + "Orders.java", 4, "OrdersCheck").getPlaces()));
    }
    /**
     * a nested type has a class file of its own, but is decompiled with the class around it, and the lines shown must be
     * the nested type's own
     */
    @Test
    void aNestedTypeOfALibraryIsShownWhereItIsWritten() throws Exception {
        assertTrue(shownLine("DurationFormatUtils.Token").contains("class Token"), shownLine("DurationFormatUtils.Token"));
        assertTrue(shownLine("DurationFormatUtils.Token.getCount").contains("int getCount()"), shownLine("DurationFormatUtils.Token.getCount"));
    }
    private static String shownLine(String symbol) throws IOException {
        List<CodeReference> found = navigation.definitions(SOURCES + "Orders.java", 4, symbol).getPlaces();
        assertEquals(1, found.size(), found.toString());
        return found.getFirst().getExcerpt().lines().filter(shown -> shown.startsWith(found.getFirst().getLine() + ": ")).findFirst().orElseThrow();
    }
    /** what a definition's refusal adds after what it says of the file */
    private static String byNameRefusal(String symbol) {
        IllegalArgumentException err = assertThrows(IllegalArgumentException.class, () -> navigation.definitions(SOURCES + "Orders.java", 4, symbol));
        return err.getMessage().substring(err.getCause().getMessage().length());
    }
    /** the line each declaration found by its name in the library is given at, as its excerpt shows it */
    private static List<String> declaredByName(String symbol) throws IOException {
        CodeAnswer found = navigation.definitions(SOURCES + "Orders.java", 4, symbol);
        assertTrue(found.isByName());
        return declaredInVault(found.getPlaces());
    }
    /** the line each declaration of the library's symbol is given at, as its excerpt shows it */
    private static List<String> declaredInVault(int line, String symbol) throws IOException {
        return declaredInVault(navigation.definitions(SOURCES + "Safe.java", line, symbol).getPlaces());
    }
    private static List<String> declaredInVault(List<CodeReference> found) {
        assertEquals(List.of("com.lib.Vault (vault-1.jar)"), found.stream().map(CodeReference::getPlace).distinct().toList());
        return found.stream()
                .flatMap(place -> place.getExcerpt().lines().filter(shown -> shown.startsWith(place.getLine() + ": ")).map(shown -> StringUtils.substringAfter(shown, ": ").strip()))
                .toList();
    }
    /** compiles the source and packs its classes alone, the way a library published without a source jar arrives */
    private static void jarWithoutSources(Path jar, String file, String source) throws IOException {
        Path work = Files.createDirectories(root.resolve("target/library"));
        Path written = work.resolve(file);
        FileUtils.forceMkdirParent(written.toFile());
        Files.writeString(written, source);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "--release", "21", written.toString()));

        Files.delete(written);
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            for (File compiled : FileUtils.listFiles(work.toFile(), null, true)) {
                out.putNextEntry(new JarEntry(FilenameUtils.separatorsToUnix(work.relativize(compiled.toPath()).toString())));
                FileUtils.copyFile(compiled, out);
                out.closeEntry();
            }
        }
    }
    private static List<String> places(List<CodeReference> found) {
        return found.stream().map(reference -> reference.getPlace() + ":" + reference.getLine()).sorted().toList();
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
