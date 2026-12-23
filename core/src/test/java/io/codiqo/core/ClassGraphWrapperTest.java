package io.codiqo.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import io.codiqo.api.ClassGraphSpec.CallTarget;

/**
 * Pins which compiled member a call resolves to. ClassGraph 6 scans nothing it is not told to and turns on no
 * information as a side effect of another option, and a missing option does not fail the scan: leaving out the private
 * methods or the JDK's modules only leaves the calls into them unresolved.
 */
class ClassGraphWrapperTest {
    private static final String CONSTRUCTOR = "<init>";

    private static URI testClasses;
    private static ClassGraphWrapper scan;

    @Test
    void aPrivateMethodAndConstructorResolve() {
        assertEquals(Optional.of(target(Square.class, "(Ljava/util/List;)I")), scan.resolve(Square.class.getName(), "count", "(Ljava/util/List;)I", Optional.empty()));
        assertEquals(Optional.of(target(Square.class, "(Ljava/util/List;)V")), scan.resolve(Square.class.getName(), CONSTRUCTOR, "(Ljava/util/List;)V", Optional.empty()));
    }
    @Test
    void anInnerClassConstructorResolvesToTheOneTakingItsOuterInstance() {
        String compiled = "(L" + ClassGraphWrapperTest.class.getName().replace('.', '/') + ";I)V";

        assertEquals(Optional.of(target(Inner.class, compiled)), scan.resolve(Inner.class.getName(), CONSTRUCTOR, "(I)V", Optional.of(ClassGraphWrapperTest.class.getName())));
    }
    @Test
    void aMemberTheClassDoesNotDeclareStillHasItsOwner() {
        Optional<CallTarget> resolved = scan.resolve(Square.class.getName(), "count", "()V", Optional.empty());

        assertEquals(Optional.of(new CallTarget(Square.class.getName(), Optional.of(new File(testClasses)), Optional.empty())), resolved);
    }
    @Test
    void aClassOutsideTheScanIsNotResolved() {
        assertEquals(Optional.empty(), scan.resolve("com.example.Missing", "run", "()V", Optional.empty()));
    }
    @Test
    void theJdkIsScannedAlongTheClasspath() {
        CallTarget add = scan.resolve(ArrayList.class.getName(), "add", "(Ljava/lang/Object;)Z", Optional.empty()).orElseThrow();

        assertEquals(ArrayList.class.getName(), add.getOwner());
        assertEquals(Optional.of("(Ljava/lang/Object;)Z"), add.getDescriptor());
        assertTrue(add.getClasspathElement().isEmpty(), "a class of the JDK's modules is read from no classpath file");
    }
    @BeforeAll
    static void scanTestClasses() throws Exception {
        testClasses = Square.class.getProtectionDomain().getCodeSource().getLocation().toURI();
        scan = ClassGraphWrapper.scan(List.of(testClasses));
    }
    @AfterAll
    static void close() throws Exception {
        scan.close();
    }
    private static CallTarget target(Class<?> owner, String descriptor) {
        return new CallTarget(owner.getName(), Optional.of(new File(testClasses)), Optional.of(descriptor));
    }

    private static final class Square {
        private final List<String> labels;

        private Square(List<String> labels) {
            this.labels = labels;
        }
        private static int count(List<String> names) {
            return names.size();
        }
    }

    private final class Inner {
        private final int sides;

        private Inner(int sides) {
            this.sides = sides;
        }
    }
}
