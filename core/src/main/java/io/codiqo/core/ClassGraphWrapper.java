package io.codiqo.core;

import java.net.URI;
import java.net.URL;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.google.common.collect.Maps;

import io.codiqo.api.ClassGraphSpec;
import io.github.classgraph.ClassGraph;
import io.github.classgraph.ClassInfo;
import io.github.classgraph.ClassInfoList;
import io.github.classgraph.MethodInfo;
import io.github.classgraph.ScanResult;
import lombok.RequiredArgsConstructor;

@RequiredArgsConstructor
public class ClassGraphWrapper implements ClassGraphSpec {
    private final ScanResult scan;

    private final Map<ClassInfo, Map<MethodKey, MethodEntry>> methods = Maps.newConcurrentMap();
    private final Map<ClassInfo, Map<MethodKey, MethodEntry>> constructors = Maps.newConcurrentMap();

    @Override
    public List<URL> getClasspathURLs() {
        return scan.getClasspathURLs();
    }
    @Override
    public ClassInfo getClassInfo(String fqn) {
        ClassInfo toReturn = scan.getClassInfo(fqn);
        if (Objects.nonNull(toReturn)) {
            methods.computeIfAbsent(toReturn, ClassGraphWrapper::loadMethods);
        }
        return toReturn;
    }
    @Override
    public Map<MethodKey, MethodEntry> getMethods(ClassInfo fqn) {
        return methods.computeIfAbsent(fqn, ClassGraphWrapper::loadMethods);
    }
    @Override
    public Map<MethodKey, MethodEntry> getConstructors(ClassInfo fqn) {
        return constructors.computeIfAbsent(fqn, ClassGraphWrapper::loadConstructors);
    }
    @Override
    public ClassInfoList getAllClasses() {
        return scan.getAllClasses();
    }
    @Override
    public ClassInfoList interfaces(String fqn) {
        return scan.getAllSuperinterfaces(fqn);
    }
    @Override
    public ClassInfoList classesImplementing(String fqn) {
        return scan.getAllClassesImplementing(fqn);
    }
    @Override
    public ClassInfoList superclasses(String fqn) {
        return scan.getAllSuperclasses(fqn);
    }
    @Override
    public ClassInfoList subclasses(String fqn) {
        return scan.getAllSubclasses(fqn);
    }
    @Override
    public ClassInfoList annotationsOnClass(String fqn) {
        return scan.getAllAnnotationsOnClass(fqn);
    }
    @Override
    public ClassInfoList classesWithAnnotation(String fqn) {
        return scan.getClassesWithAnnotation(fqn);
    }
    @Override
    public ClassInfoList classesWithAllAnnotations(String... fqns) {
        return scan.getClassesWithAllAnnotations(fqns);
    }
    @Override
    public ClassInfoList classesWithAnyAnnotation(String... fqns) {
        return scan.getClassesWithAnyAnnotation(fqns);
    }
    @Override
    public ClassInfoList classesWithFieldAnnotation(String fqn) {
        return scan.getClassesWithFieldAnnotation(fqn);
    }
    @Override
    public ClassInfoList classesWithMethodAnnotation(String fqn) {
        return scan.getClassesWithMethodAnnotation(fqn);
    }
    @Override
    public void close() throws Exception {
        scan.close();
    }
    /**
     * Scans the given classpath entries together with the JDK's own jars and modules. ClassGraph 6 scans nothing it is
     * not told to and turns on no information as a side effect of another option, so every kind of information the
     * {@link ClassGraphSpec} queries read is named here: classes, methods and constructors with their descriptors
     * (invocation enrichment), fields and annotations (the annotation queries), private members included, since a call
     * to a private method is enriched like any other. The JDK's classes are scanned rather than only read as external
     * classes, which ClassGraph 6 leaves out of every query result.
     */
    public static ClassGraphWrapper scan(Collection<URI> classpath) {
        ClassGraph classGraph = new ClassGraph()
                .enableClassInfo()
                .enableMethodInfo()
                .enableFieldInfo()
                .enableAnnotationInfo()
                .ignoreClassVisibility()
                .ignoreMethodVisibility()
                .ignoreFieldVisibility()
                .enableSystemJars()
                .enableSystemModules();
        classpath.forEach(classGraph::enableClasspathEntries);
        return new ClassGraphWrapper(classGraph.scan());
    }
    private static Map<MethodKey, MethodEntry> loadMethods(ClassInfo info) {
        return buildEntries(info.getMethodInfo());
    }
    private static Map<MethodKey, MethodEntry> loadConstructors(ClassInfo info) {
        return buildEntries(info.getConstructorInfo());
    }
    private static Map<MethodKey, MethodEntry> buildEntries(Iterable<MethodInfo> methodInfos) {
        Map<MethodKey, MethodEntry> toReturn = Maps.newHashMap();
        for (MethodInfo method : methodInfos) {
            String descriptor = method.getTypeDescriptorString();
            toReturn.put(new MethodKey(method.getName(), descriptor), new MethodEntry(descriptor, method.getTypeSignatureString()));
        }
        return toReturn;
    }
}
