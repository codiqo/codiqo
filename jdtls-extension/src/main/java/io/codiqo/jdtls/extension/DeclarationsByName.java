package io.codiqo.jdtls.extension;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.jdt.core.Flags;
import org.eclipse.jdt.core.IAnnotation;
import org.eclipse.jdt.core.ICompilationUnit;
import org.eclipse.jdt.core.IField;
import org.eclipse.jdt.core.IImportDeclaration;
import org.eclipse.jdt.core.IJavaElement;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.IMember;
import org.eclipse.jdt.core.IMethod;
import org.eclipse.jdt.core.ISourceRange;
import org.eclipse.jdt.core.IType;
import org.eclipse.jdt.core.ITypeHierarchy;
import org.eclipse.jdt.core.JavaModelException;
import org.eclipse.jdt.core.search.IJavaSearchConstants;
import org.eclipse.jdt.core.search.SearchEngine;
import org.eclipse.jdt.core.search.SearchPattern;
import org.eclipse.jdt.core.search.TypeNameMatch;
import org.eclipse.jdt.core.search.TypeNameMatchRequestor;
import org.eclipse.jdt.ls.core.internal.IDelegateCommandHandler;
import org.eclipse.jdt.ls.core.internal.JDTUtils;

/**
 * Finds what a name declares, a type or a member as {@code Type.member}, as code in the given file would see it: through
 * the file's own imports first, then on its project's classpath, test code and test libraries included. The file need
 * not write the name.
 *
 * <p>
 * The server's own workspace/symbol cannot answer this. It searches every project at once, so a library two modules use
 * in different versions is found in both; it leaves the libraries out, since java.search.scope is projectOnly for the
 * analysis's sake; and it knows no members. The Java model resolves the name as the compiler does and also knows the
 * types a type extends, where a member it inherits is found.
 */
public class DeclarationsByName implements IDelegateCommandHandler {
    /** a type of the name is answered with its place only while so few share it; more are answered by their names alone */
    private static final int MAX_TYPES = 5;
    /** the line of a declaration in a class without sources, whose text only the server's decompiler writes */
    private static final int NO_SOURCE = -1;
    /** Lombok's annotations that add a nested type to the class: its builder, or the names of its fields */
    private static final Set<String> GENERATES_TYPE = Set.of("Builder", "SuperBuilder", "FieldNameConstants");

    /**
     * The arguments are the file's URI and the name. Answers {@code types}, the full names of the types the name or its
     * qualifier stands for, {@code ambiguous}, whether those are too many to show, {@code
     * missing}, the types that are not on the classpath and so could not be looked at, {@code similar}, the full names it may have meant when nothing has the name (see
     * {@link #similar}), and {@code declarations}, each with its {@code uri}, its {@code line} counted from 0 or {@link #NO_SOURCE}, and the {@code member}'s name, left
     * out for a type; null for a file no project holds.
     */
    @Override
    public Object executeCommand(String commandId, List<Object> arguments, IProgressMonitor monitor) throws Exception {
        ICompilationUnit file = JDTUtils.resolveCompilationUnit(String.valueOf(arguments.get(0)));
        String name = String.valueOf(arguments.get(1));
        if (Objects.isNull(file) || !file.exists()) {
            return null;
        }

        Set<String> missing = new TreeSet<>();
        List<IType> types = types(file, name, missing, monitor);
        List<IMember> declared = new ArrayList<>();
        int memberAt = name.lastIndexOf('.');
        if (!types.isEmpty()) {
            declared.addAll(types);
        } else if (memberAt > 0) {
            types = types(file, name.substring(0, memberAt), missing, monitor);
            if (types.size() <= MAX_TYPES) {
                for (IType type : types) {
                    declared.addAll(members(type, name.substring(memberAt + 1), missing, monitor));
                }
            }
        }
        boolean ambiguous = types.size() > MAX_TYPES;
        if (ambiguous) {
            declared.clear();
        }

        List<Map<String, Object>> declarations = new ArrayList<>();
        for (IMember member : declared) {
            declarations.add(declaration(member));
        }

        Set<String> similar = Set.of();
        if (declared.isEmpty() && !ambiguous && missing.isEmpty()) {
            similar = similar(file.getJavaProject(), name, types, monitor);
        }

        return Map.of("types", types.stream().map(type -> type.getFullyQualifiedName('.')).toList(), "ambiguous", ambiguous, "missing", missing, "similar", similar,
                "declarations", declarations);
    }
    /**
     * The full names a name nothing has may have meant, which an agent asking from memory otherwise guesses at one
     * question at a time. A type it places in the wrong package or in the wrong outer type is named where the classpath
     * has it. A member of a type that is there is named as its class file has it: Kotlin compiles an internal function
     * {@code resolve} of the module {@code core} to a public {@code resolve$core}. The bodies of its lambdas and its local
     * functions are named after it as well, {@code resolve$lambda$0}, but are private and so left out.
     */
    private static Set<String> similar(IJavaProject project, String name, List<IType> types, IProgressMonitor monitor) throws JavaModelException {
        Set<String> toReturn = new TreeSet<>();
        String last = name.substring(name.lastIndexOf('.') + 1);
        for (IType type : types) {
            for (IType declaring : lineage(type, type.newSupertypeHierarchy(monitor))) {
                for (IMethod method : declaring.getMethods()) {
                    String compiled = method.getElementName();
                    if (compiled.startsWith(last + "$") && !Flags.isSynthetic(method.getFlags()) && isInherited(method, type)) {
                        toReturn.add(declaring.getFullyQualifiedName('.') + "." + compiled);
                    }
                }
            }
        }

        for (IType type : types) {
            toReturn.addAll(closest(project, type.getFullyQualifiedName('.') + "." + last, monitor));
        }
        if (types.isEmpty() && last.length() < name.length()) {
            String qualifier = name.substring(0, name.lastIndexOf('.'));
            String nested = "." + qualifier.substring(qualifier.lastIndexOf('.') + 1) + "." + last;
            toReturn.addAll(closest(project, name, monitor));
            /** a constant or a nested type is asked for by its outer type, which an unrelated type of the last name says nothing of */
            if (toReturn.stream().noneMatch(fullName -> fullName.endsWith(nested))) {
                toReturn.addAll(closest(project, qualifier, monitor));
            }
        }
        return toReturn;
    }
    /**
     * The types of the name's simple name that are the closest to it: those that share the most outer types with it, so
     * that {@code HttpClient.Builder} in the wrong package is told from every other {@code Builder}, and of these the
     * ones whose package starts the most like the one asked for, since a wrong package is usually another one of the
     * same library. None when more than {@link #MAX_TYPES} are equally close, which says nothing of which was meant, and
     * that is decided on the names alone: some classpaths hold tens of thousands of types named Builder, and opening
     * each would outlast the query. None for a name that is no type's either: the JDK has classes named {@code security}
     * and {@code auth}, as many packages are. A class whose own name has a {@code $} is left out: the search gives each
     * {@code $} as a dot, so gson's {@code internal.$Gson$Types} comes with an empty segment, a name nothing is found by.
     */
    private static Set<String> closest(IJavaProject project, String name, IProgressMonitor monitor) throws JavaModelException {
        String simple = name.substring(name.lastIndexOf('.') + 1);
        List<String> asked = List.of(name.split("\\."));
        if (asked.contains("") || !isTypeName(simple)) {
            return Set.of();
        }

        Set<String> names = new TreeSet<>();
        int mostTypes = 0;
        int mostPackages = 0;
        for (String fullName : fullNames(project, simple, monitor)) {
            List<String> found = List.of(fullName.split("\\."));
            if (found.contains("")) {
                continue;
            }
            int sharedTypes = shared(types(asked).reversed(), types(found).reversed());
            int sharedPackages = shared(packages(asked), packages(found));
            if (sharedTypes > mostTypes || sharedTypes == mostTypes && sharedPackages > mostPackages) {
                names.clear();
                mostTypes = sharedTypes;
                mostPackages = sharedPackages;
            }
            if (sharedTypes == mostTypes && sharedPackages == mostPackages) {
                names.add(fullName);
            }
        }

        Set<String> toReturn = new TreeSet<>();
        if (names.size() <= MAX_TYPES) {
            for (String fullName : names) {
                if (Objects.nonNull(project.findType(fullName, monitor))) {
                    toReturn.add(fullName);
                }
            }
        }
        return toReturn;
    }
    /** a package and a variable start in lower case by convention, which is all that tells them from a type in a name that resolves to nothing */
    private static boolean isTypeName(String segment) {
        return !Character.isLowerCase(segment.charAt(0));
    }
    private static List<String> packages(List<String> segments) {
        return segments.stream().takeWhile(segment -> !isTypeName(segment)).toList();
    }
    private static List<String> types(List<String> segments) {
        return segments.subList(packages(segments).size(), segments.size());
    }
    /** how many segments two names have in common before they first differ */
    private static int shared(List<String> left, List<String> right) {
        int toReturn = 0;
        while (toReturn < Math.min(left.size(), right.size()) && left.get(toReturn).equals(right.get(toReturn))) {
            toReturn++;
        }
        return toReturn;
    }
    /**
     * The types the name stands for: the one of exactly that full name, else the one the file's imports and package give
     * it, else every type on the project's classpath whose full name ends with it. Each full name is one type, the first
     * on the classpath, which is the one the compiler reads. A type the file imports from a library that is not there is
     * {@code missing}: another type of its simple name would be shown as code the file does not call.
     */
    private static List<IType> types(ICompilationUnit file, String name, Set<String> missing, IProgressMonitor monitor) throws JavaModelException {
        IJavaProject project = file.getJavaProject();
        if (name.indexOf('.') > 0) {
            IType exact = project.findType(name, monitor);
            if (Objects.nonNull(exact)) {
                return List.of(exact);
            }
        }

        List<IType> toReturn = new ArrayList<>();
        for (IType declaring : file.getTypes()) {
            String[][] resolved = declaring.resolveType(name);
            if (toReturn.isEmpty() && Objects.nonNull(resolved)) {
                for (String[] found : resolved) {
                    IType type = project.findType(found[0], found[1], monitor);
                    if (Objects.nonNull(type)) {
                        toReturn.add(type);
                    }
                }
            }
        }
        if (!toReturn.isEmpty()) {
            return toReturn;
        }

        for (IImportDeclaration imported : file.getImports()) {
            Set<String> absent = Set.of();
            if (Flags.isStatic(imported.getFlags())) {
                absent = absentFromStatic(project, imported, name, monitor);
            } else if (!imported.isOnDemand() && !Flags.isModule(imported.getFlags()) && isAskedOf(name, imported.getElementName())
                    && Objects.isNull(project.findType(imported.getElementName(), monitor))) {
                absent = Set.of(imported.getElementName());
            }
            if (!absent.isEmpty()) {
                missing.addAll(absent);
                return toReturn;
            }
        }

        for (String fullName : fullNames(project, name, monitor)) {
            IType type = project.findType(fullName, monitor);
            if (Objects.nonNull(type)) {
                toReturn.add(type);
            }
        }
        return toReturn;
    }
    /**
     * Whether the name is what is imported, or something inside it, by its full name or by as many of its last segments
     * as the name writes ({@code Entry} or {@code Map.Entry}), or is the type around it.
     */
    private static boolean isAskedOf(String name, String imported) {
        String written = imported;
        while (!written.isEmpty()) {
            if ((name + ".").startsWith(written + ".")) {
                return true;
            }
            int next = written.indexOf('.');
            written = next < 0 ? "" : written.substring(next + 1);
        }
        return isTypeName(name.substring(name.lastIndexOf('.') + 1)) && imported.startsWith(name + ".");
    }
    /**
     * What a static import the name is asked of needs and the classpath does not have. The import says no more than a
     * type and a name in it, which can be a field's, a method's or a nested type's. So the type is what is missing when
     * it is not there, whichever of these the name is, and the import itself only when the type is there without
     * anything of that name, inherited or its own. Nothing is said to be missing that can be generated (see {@link
     * #canBeGenerated}). When one of its supertypes is not there either, the name can be that
     * one's, which is then what is missing.
     */
    private static Set<String> absentFromStatic(IJavaProject project, IImportDeclaration imported, String name, IProgressMonitor monitor) throws JavaModelException {
        String full = imported.getElementName();
        int nameAt = full.lastIndexOf('.');
        /** a type of a package cannot be imported this way, but a file that does so by mistake still names one that is there */
        if (nameAt < 0 || Objects.nonNull(project.findType(full, monitor))) {
            return Set.of();
        }

        String declaringName = full.substring(0, nameAt);
        IType declaring = project.findType(declaringName, monitor);
        if (Objects.isNull(declaring)) {
            int declaringAt = declaringName.lastIndexOf('.');
            IType outer = declaringAt < 0 ? null : project.findType(declaringName.substring(0, declaringAt), monitor);
            if (Objects.nonNull(outer) && canBeGenerated(outer, declaringName.substring(declaringAt + 1), monitor)) {
                return Set.of();
            }

            boolean inside = (name + ".").startsWith(declaringName + ".");
            return inside || isAskedOf(name, full) ? Set.of(declaringName) : Set.of();
        }

        Set<String> toReturn = new TreeSet<>();
        if (!imported.isOnDemand() && isAskedOf(name, full) && !declaringName.equals(name)) {
            String simple = full.substring(nameAt + 1);
            boolean isThere = !members(declaring, simple, toReturn, monitor).isEmpty();
            for (IType type : lineage(declaring, declaring.newSupertypeHierarchy(monitor))) {
                isThere |= type.getType(simple).exists();
            }
            if (isThere) {
                return Set.of();
            }
            if (toReturn.isEmpty() && !canBeGenerated(declaring, simple, monitor)) {
                toReturn.add(full);
            }
        }
        return toReturn;
    }
    /**
     * Whether the type can have, or inherit, a member of the name that the Java model does not know. A class file has
     * them all, but the model of a source leaves out what the compiler adds, such as an enum's {@code values}, and what
     * Lombok does. A nested type is only ever Lombok's, asked for by an annotation on the type or on one of its methods.
     */
    private static boolean canBeGenerated(IType type, String member, IProgressMonitor monitor) throws JavaModelException {
        for (IType declaring : lineage(type, type.newSupertypeHierarchy(monitor))) {
            if (!declaring.isBinary()) {
                List<IAnnotation> annotations = new ArrayList<>(List.of(declaring.getAnnotations()));
                for (IMethod method : declaring.getMethods()) {
                    annotations.addAll(List.of(method.getAnnotations()));
                }
                if (!isTypeName(member) || annotations.stream().map(IAnnotation::getElementName).anyMatch(name -> GENERATES_TYPE.contains(name.substring(name.lastIndexOf('.') + 1)))) {
                    return true;
                }
            }
        }
        return false;
    }
    /** the full names of the types on the project's classpath that are the name or end with it */
    private static Set<String> fullNames(IJavaProject project, String name, IProgressMonitor monitor) throws JavaModelException {
        Set<String> toReturn = new TreeSet<>();
        TypeNameMatchRequestor matches = new TypeNameMatchRequestor() {
            @Override
            public void acceptTypeNameMatch(TypeNameMatch match) {
                if (("." + match.getFullyQualifiedName()).endsWith("." + name)) {
                    toReturn.add(match.getFullyQualifiedName());
                }
            }
        };
        new SearchEngine().searchAllTypeNames(null, SearchPattern.R_EXACT_MATCH, name.substring(name.lastIndexOf('.') + 1).toCharArray(),
                SearchPattern.R_EXACT_MATCH | SearchPattern.R_CASE_SENSITIVE, IJavaSearchConstants.TYPE,
                SearchEngine.createJavaSearchScope(false, new IJavaElement[] { project }, true), matches,
                IJavaSearchConstants.WAIT_UNTIL_READY_TO_SEARCH, monitor);
        return toReturn;
    }
    /**
     * The type's fields, methods and constructors of the name, else those of the nearest type it inherits any from: its
     * superclasses first, since a library class usually extends a base and names the interface that base implements as
     * well, whose declaration has no code. A supertype that is not on the classpath is added to {@code missing}: the
     * member can be declared there.
     */
    private static List<IMember> members(IType type, String name, Set<String> missing, IProgressMonitor monitor) throws JavaModelException {
        List<IMember> toReturn = declared(type, name);
        if (toReturn.isEmpty()) {
            ITypeHierarchy hierarchy = type.newSupertypeHierarchy(monitor);
            List<IType> inherited = lineage(type, hierarchy);
            inherited.remove(type);
            for (IType declaring : inherited) {
                if (toReturn.isEmpty()) {
                    for (IMember member : declared(declaring, name)) {
                        if (isInherited(member, type) && !(member instanceof IMethod method && method.isConstructor())) {
                            toReturn.add(member);
                        }
                    }
                }
            }
            if (toReturn.isEmpty()) {
                missing.addAll(missingSupertypes(type, hierarchy));
                for (IType declaring : inherited) {
                    missing.addAll(missingSupertypes(declaring, hierarchy));
                }
            }
        }
        return toReturn;
    }
    /** the type, its superclasses from the nearest on, then the interfaces of them all */
    private static List<IType> lineage(IType type, ITypeHierarchy hierarchy) {
        List<IType> toReturn = new ArrayList<>(List.of(type));
        toReturn.addAll(List.of(hierarchy.getAllSuperclasses(type)));
        toReturn.addAll(List.of(hierarchy.getAllSuperInterfaces(type)));
        return toReturn;
    }
    /**
     * Whether Java lets the type inherit the member of its supertype. A member without an access modifier stays in its
     * package, except an interface's, which is public without saying so.
     */
    private static boolean isInherited(IMember member, IType type) throws JavaModelException {
        IType declaring = member.getDeclaringType();
        if (Flags.isPackageDefault(member.getFlags()) && !declaring.isInterface()) {
            return declaring.getPackageFragment().getElementName().equals(type.getPackageFragment().getElementName());
        }
        return !Flags.isPrivate(member.getFlags());
    }
    /** the supertypes the type names that its hierarchy leaves out without a word, since they resolve to nothing */
    private static Set<String> missingSupertypes(IType type, ITypeHierarchy hierarchy) throws JavaModelException {
        Set<String> toReturn = new TreeSet<>();
        if (!type.isInterface() && Objects.nonNull(type.getSuperclassName()) && Objects.isNull(hierarchy.getSuperclass(type))) {
            toReturn.add(withoutArguments(type.getSuperclassName()));
        }

        Set<String> resolved = new TreeSet<>();
        for (IType found : hierarchy.getSuperInterfaces(type)) {
            resolved.add(found.getElementName());
        }
        for (String written : type.getSuperInterfaceNames()) {
            String name = withoutArguments(written);
            if (!resolved.contains(name.substring(Math.max(name.lastIndexOf('.'), name.lastIndexOf('$')) + 1))) {
                toReturn.add(name);
            }
        }
        return toReturn;
    }
    private static String withoutArguments(String type) {
        int arguments = type.indexOf('<');
        return arguments < 0 ? type : type.substring(0, arguments);
    }
    private static List<IMember> declared(IType type, String name) throws JavaModelException {
        List<IMember> toReturn = new ArrayList<>();
        for (IField field : type.getFields()) {
            if (name.equals(field.getElementName())) {
                toReturn.add(field);
            }
        }
        for (IMethod method : type.getMethods()) {
            if (name.equals(method.getElementName()) && !Flags.isSynthetic(method.getFlags())) {
                toReturn.add(method);
            }
        }
        /** a source record's components are neither its fields nor its methods to the Java model, only a class file's are */
        if (toReturn.isEmpty() && type.isRecord()) {
            for (IField component : type.getRecordComponents()) {
                if (name.equals(component.getElementName())) {
                    toReturn.add(component);
                }
            }
        }
        return toReturn;
    }
    private static Map<String, Object> declaration(IMember member) throws JavaModelException {
        String uri = JDTUtils.toUri(member.getTypeRoot());
        int line = NO_SOURCE;
        String source = member.getTypeRoot().getSource();
        if (Objects.nonNull(source)) {
            ISourceRange written = member.getNameRange();
            /** a member the compiler adds, such as a record's accessor, is written nowhere: its type declares it */
            if (!(member instanceof IType) && (Objects.isNull(written) || written.getOffset() < 0)) {
                written = member.getDeclaringType().getNameRange();
            }
            line = (int) source.substring(0, Math.max(0, written.getOffset())).chars().filter(character -> character == '\n').count();
        }
        if (member instanceof IType) {
            return Map.of("uri", uri, "line", line);
        }
        return Map.of("uri", uri, "line", line, "member", member.getElementName());
    }
}
