package io.codiqo.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import io.codiqo.api.ClassGraphSpec.MethodEntry;
import io.codiqo.api.ClassGraphSpec.MethodKey;
import io.github.classgraph.ClassInfo;

/**
 * Pins what the analysis reads from a ClassGraph scan of a module's classpath. ClassGraph 6 scans nothing it is not told
 * to and turns on no information as a side effect of another option, and most missing options do not fail the scan:
 * leaving out the private methods or the JDK's modules only empties a query, and invocation enrichment then silently
 * finds no descriptor for a call into them.
 */
class ClassGraphWrapperTest {
    private static ClassGraphWrapper scan;

    @Test
    void privateMethodsAndConstructorsKeepTheirDescriptorAndSignature() {
        ClassInfo square = scan.getClassInfo(Square.class.getName());

        Map<MethodKey, MethodEntry> methods = scan.getMethods(square);
        MethodEntry count = methods.get(new MethodKey("count", "(Ljava/util/List;)I"));
        assertNotNull(count, methods.keySet().toString());
        assertEquals("(Ljava/util/List<Ljava/lang/String;>;)I", count.getSignature());

        Map<MethodKey, MethodEntry> constructors = scan.getConstructors(square);
        assertTrue(constructors.containsKey(new MethodKey("<init>", "(Ljava/util/List;)V")), constructors.keySet().toString());
    }
    @Test
    void theHierarchyQueriesAreTransitive() {
        assertTrue(scan.classesImplementing(Shape.class.getName()).getNames().contains(Square.class.getName()));
        assertTrue(scan.subclasses(Base.class.getName()).getNames().contains(Square.class.getName()));
        assertTrue(scan.superclasses(Square.class.getName()).getNames().contains(Base.class.getName()));
        assertTrue(scan.interfaces(Square.class.getName()).getNames().contains(Shape.class.getName()));
    }
    @Test
    void annotationsOnClassesFieldsAndPrivateMethodsAreRead() {
        assertTrue(scan.annotationsOnClass(Square.class.getName()).getNames().contains(Marker.class.getName()));
        assertTrue(scan.classesWithAnnotation(Marker.class.getName()).getNames().contains(Square.class.getName()));
        assertTrue(scan.classesWithFieldAnnotation(Marker.class.getName()).getNames().contains(Square.class.getName()));
        assertTrue(scan.classesWithMethodAnnotation(Marker.class.getName()).getNames().contains(Square.class.getName()));
    }
    @Test
    void theJdkIsScannedAlongTheClasspath() {
        ClassInfo arrayList = scan.getClassInfo(ArrayList.class.getName());
        assertNotNull(arrayList);
        assertTrue(scan.getAllClasses().getNames().contains(arrayList.getName()));
        assertTrue(scan.interfaces(arrayList.getName()).getNames().contains(List.class.getName()));
        assertTrue(scan.getMethods(arrayList).containsKey(new MethodKey("add", "(Ljava/lang/Object;)Z")));
    }
    @BeforeAll
    static void scanTestClasses() throws Exception {
        scan = ClassGraphWrapper.scan(List.of(Square.class.getProtectionDomain().getCodeSource().getLocation().toURI()));
    }
    @AfterAll
    static void close() throws Exception {
        scan.close();
    }
    @Retention(RetentionPolicy.RUNTIME)
    @Target({ ElementType.TYPE, ElementType.FIELD, ElementType.METHOD })
    private @interface Marker {
    }

    private interface Shape {
        int sides();
    }

    private abstract static class Base implements Shape {
    }

    @Marker
    private static final class Square extends Base {
        @Marker
        private final List<String> labels;

        private Square(List<String> labels) {
            this.labels = labels;
        }
        @Override
        public int sides() {
            return count(labels);
        }
        @Marker
        private static int count(List<String> names) {
            return names.size();
        }
    }
}
