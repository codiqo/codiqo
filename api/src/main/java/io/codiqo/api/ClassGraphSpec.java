package io.codiqo.api;

import java.io.File;
import java.util.Optional;

import org.apache.commons.lang3.tuple.ImmutableTriple;

/** The compiled classes a module's code can call: those of its classpath and of the JDK. */
public interface ClassGraphSpec extends AutoCloseable {
    /**
     * The compiled member a call written in the source reaches, empty when the class is not among the compiled ones. A
     * class found without the member still answers, since the call's owner and artifact are known then too.
     *
     * @param className     binary name of the class the source says declares the member
     * @param name          the member's name in bytecode, {@code <init>} for a constructor
     * @param descriptor    the member's descriptor as the source reads
     * @param outerInstance binary name of the class whose instance the declaring class is created with, for an inner
     *                      class; its compiled constructor takes that instance as a first parameter the source does not
     *                      show, so {@code descriptor} is written without it
     */
    Optional<CallTarget> resolve(String className, String name, String descriptor, Optional<String> outerInstance);

    public static final class CallTarget extends ImmutableTriple<String, Optional<File>, Optional<String>> {
        public CallTarget(String owner, Optional<File> classpathElement, Optional<String> descriptor) {
            super(owner, classpathElement, descriptor);
        }
        /** binary name of the class */
        public String getOwner() {
            return getLeft();
        }
        /** the jar or directory the class was read from, absent for a class of the JDK's modules */
        public Optional<File> getClasspathElement() {
            return getMiddle();
        }
        /** the member's descriptor in bytecode, absent when the class declares no such member */
        public Optional<String> getDescriptor() {
            return getRight();
        }
    }
}
