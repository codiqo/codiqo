package io.codiqo.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

import org.apache.commons.io.FilenameUtils;
import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.Pair;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import com.google.common.collect.Lists;
import com.google.common.collect.Sets;

import io.codiqo.maven.coverage.CoverageInjectorConfig;
import io.codiqo.maven.eventspy.CompileReport;
import io.codiqo.maven.surefire.SurefireInjectorConfig;
import io.codiqo.maven.timemachine.TimeMachineConfig;

class InjectedJarsTest {
    /** one class of each jar the plugin injects into the fork, each a provided dependency of the plugin */
    private static final List<Class<?>> INJECTED_JARS = List.of(CompileReport.class, CoverageInjectorConfig.class, SurefireInjectorConfig.class,
            TimeMachineConfig.class);

    /**
     * Maven leaves a plugin's provided dependencies off its class path, so a main class of the plugin may use only the
     * constants of an injected jar, which javac copies into it. A class used at run time fails every real run with
     * {@code NoClassDefFoundError}, while every unit test, whose class path holds provided jars, passes. The constant pool
     * is not what is read: javac keeps a class entry for the owner of every constant it copies, and the JVM never
     * resolves an entry no instruction uses.
     */
    @Test
    void noMainClassUsesAClassOfAnInjectedJarAtRunTime() throws IOException, URISyntaxException {
        Path mainClasses = location(CompilerErrors.class);
        Set<String> injected = Sets.newTreeSet();
        for (Class<?> anchor : INJECTED_JARS) {
            injected.addAll(packages(location(anchor)));
        }

        List<Pair<String, String>> uses = Lists.newArrayList();
        try (Stream<Path> files = Files.walk(mainClasses)) {
            for (Path file : files.filter(path -> "class".equals(FilenameUtils.getExtension(path.toString()))).toList()) {
                new ClassReader(Files.readAllBytes(file)).accept(new Uses(uses), ClassReader.SKIP_DEBUG);
            }
        }

        assertTrue(injected.contains("io/codiqo/maven/compiler/"), "every package of the injected jars is read: " + injected);
        assertEquals(List.of(), uses.stream().filter(use -> injected.stream().anyMatch(use.getValue()::contains)).distinct().toList());
    }
    /** the packages of a jar, or of a reactor module's class directory, as {@code io/codiqo/maven/eventspy/} */
    private static Set<String> packages(Path location) throws IOException {
        Set<String> toReturn = Sets.newTreeSet();
        if (Files.isDirectory(location)) {
            try (Stream<Path> files = Files.walk(location)) {
                files.filter(path -> "class".equals(FilenameUtils.getExtension(path.toString())))
                        .map(path -> FilenameUtils.separatorsToUnix(location.relativize(path.getParent()).toString()) + "/")
                        .forEach(toReturn::add);
            }
        } else {
            try (JarFile jar = new JarFile(location.toFile())) {
                jar.stream()
                        .map(JarEntry::getName)
                        .filter(name -> "class".equals(FilenameUtils.getExtension(name)))
                        .map(FilenameUtils::getPath)
                        .forEach(toReturn::add);
            }
        }
        toReturn.removeIf(StringUtils::isBlank);
        return toReturn;
    }
    private static Path location(Class<?> type) throws URISyntaxException {
        return Paths.get(type.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    /** every class name and descriptor a class's members and instructions use, which the JVM may load while running it */
    private static final class Uses extends ClassVisitor {
        private final List<Pair<String, String>> target;
        private String name;

        private Uses(List<Pair<String, String>> target) {
            super(Opcodes.ASM9);
            this.target = target;
        }
        @Override
        public void visit(int version, int access, String className, String signature, String superName, String[] interfaces) {
            name = className;
            add(superName);
            Arrays.stream(ArrayUtils.nullToEmpty(interfaces)).forEach(this::add);
        }
        @Override
        public FieldVisitor visitField(int access, String fieldName, String descriptor, String signature, Object value) {
            add(descriptor);
            return null;
        }
        @Override
        public MethodVisitor visitMethod(int access, String methodName, String descriptor, String signature, String[] exceptions) {
            add(descriptor);
            return new MethodVisitor(Opcodes.ASM9) {
                @Override
                public void visitTypeInsn(int opcode, String type) {
                    add(type);
                }
                @Override
                public void visitFieldInsn(int opcode, String owner, String field, String fieldDescriptor) {
                    add(owner);
                    add(fieldDescriptor);
                }
                @Override
                public void visitMethodInsn(int opcode, String owner, String method, String methodDescriptor, boolean isInterface) {
                    add(owner);
                    add(methodDescriptor);
                }
                @Override
                public void visitLdcInsn(Object value) {
                    add(String.valueOf(value));
                }
                @Override
                public void visitInvokeDynamicInsn(String method, String methodDescriptor, Handle bootstrap, Object... arguments) {
                    add(methodDescriptor);
                    Arrays.stream(arguments).map(String::valueOf).forEach(Uses.this::add);
                }
                @Override
                public void visitMultiANewArrayInsn(String arrayDescriptor, int dimensions) {
                    add(arrayDescriptor);
                }
                @Override
                public void visitTryCatchBlock(Label start, Label end, Label handler, String type) {
                    add(type);
                }
            };
        }
        private void add(String used) {
            if (Objects.nonNull(used)) {
                target.add(Pair.of(name, used));
            }
        }
    }
}
