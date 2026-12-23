package io.codiqo.core;

import java.io.File;
import java.lang.constant.ClassDesc;
import java.net.URI;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.Pair;

import com.google.common.collect.Maps;

import io.codiqo.api.ClassGraphSpec;
import io.github.classgraph.ClassGraph;
import io.github.classgraph.ClassInfo;
import io.github.classgraph.Resource;
import io.github.classgraph.ScanResult;
import lombok.RequiredArgsConstructor;

@RequiredArgsConstructor
public class ClassGraphWrapper implements ClassGraphSpec {
    private static final String PARAMETERS_START = "(";

    private final ScanResult scan;

    /** the name and descriptor of every method and constructor of each class a call named, read once per class */
    private final Map<ClassInfo, Set<Pair<String, String>>> members = Maps.newConcurrentMap();

    @Override
    public Optional<CallTarget> resolve(String className, String name, String descriptor, Optional<String> outerInstance) {
        return Optional.ofNullable(scan.getClassInfo(className)).map(info -> {
            Set<Pair<String, String>> declared = members.computeIfAbsent(info, ClassGraphWrapper::membersOf);
            Optional<String> compiled = Optional.of(descriptor).filter(candidate -> declared.contains(Pair.of(name, candidate)))
                    .or(() -> outerInstance.map(outer -> withOuterInstance(descriptor, outer)).filter(candidate -> declared.contains(Pair.of(name, candidate))));
            return new CallTarget(info.getName(), classpathElement(info), compiled);
        });
    }
    public int classCount() {
        return scan.getAllClasses().size();
    }
    @Override
    public void close() throws Exception {
        scan.close();
    }
    /**
     * Scans the given classpath entries together with the JDK's own jars and modules. ClassGraph 6 scans nothing it is
     * not told to and turns on no information as a side effect of another option, so what {@link #resolve} reads is
     * named here: classes, and methods and constructors with their descriptors, private ones included, since a call to a
     * private method is resolved like any other. The JDK's classes are scanned rather than only read as external
     * classes, which ClassGraph 6 leaves out of every query result.
     */
    public static ClassGraphWrapper scan(Collection<URI> classpath) {
        ClassGraph classGraph = new ClassGraph()
                .enableClassInfo()
                .enableMethodInfo()
                .ignoreClassVisibility()
                .ignoreMethodVisibility()
                .enableSystemJars()
                .enableSystemModules();
        classpath.forEach(classGraph::enableClasspathEntries);
        return new ClassGraphWrapper(classGraph.scan());
    }
    private static Set<Pair<String, String>> membersOf(ClassInfo info) {
        return info.getMethodAndConstructorInfo().stream().map(member -> Pair.of(member.getName(), member.getTypeDescriptorString())).collect(Collectors.toSet());
    }
    private static Optional<File> classpathElement(ClassInfo info) {
        return Optional.ofNullable(info.getResource()).map(Resource::getClasspathElementFile);
    }
    private static String withOuterInstance(String descriptor, String outer) {
        return PARAMETERS_START + ClassDesc.of(outer).descriptorString() + StringUtils.removeStart(descriptor, PARAMETERS_START);
    }
}
