package io.codiqo.jdtls.extension;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.jdt.core.Flags;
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
 * in different versions is found in both; it leaves the test classpath out, since java.search.scope is main for the
 * analysis's sake; and it knows no members. The Java model resolves the name as the compiler does and also knows the
 * types a type extends, where a member it inherits is found.
 */
public class DeclarationsByName implements IDelegateCommandHandler {
    /**
     * The line of a declaration the Java model cannot place. Its class either has no source, and only the server's
     * decompiler writes a text for it, or was compiled from a source that is not Java (see {@link NonJavaDeclarations}).
     */
    public static final int NO_LINE = -1;
    /** a type of the name is answered with its place only while so few share it; more are answered by their names alone */
    private static final int MAX_TYPES = 5;

    /**
     * The arguments are the file's URI and the name. The answer is null for a file no project holds. Otherwise it has:
     * <ul>
     * <li>{@code types}: the full names of the types the name or its qualifier stands for;</li>
     * <li>{@code ambiguous}: whether those are too many to show;</li>
     * <li>{@code missing}: the types that are not on the classpath and so could not be looked at;</li>
     * <li>{@code declarations}: what was found.</li>
     * </ul>
     *
     * Each declaration has:
     * <ul>
     * <li>{@code uri}: the file or the class that holds it;</li>
     * <li>{@code line}: counted from 0, or {@link #NO_LINE};</li>
     * <li>{@code nonJavaSource}: the name of the source file, only when that file is not Java;</li>
     * <li>{@code codeLine}: the line where the compiler placed the start of a method's code, only for such a source;</li>
     * <li>{@code member}: the member's name, only when it is not a type.</li>
     * </ul>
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
        return Map.of("types", types.stream().map(type -> type.getFullyQualifiedName('.')).toList(), "ambiguous", ambiguous, "missing", missing, "declarations", declarations);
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

        String outermost = name.indexOf('.') < 0 ? name : name.substring(0, name.indexOf('.'));
        for (IImportDeclaration imported : file.getImports()) {
            if (!imported.isOnDemand() && !Flags.isStatic(imported.getFlags()) && imported.getElementName().endsWith("." + outermost)
                    && Objects.isNull(project.findType(imported.getElementName(), monitor))) {
                missing.add(imported.getElementName());
                return toReturn;
            }
        }

        Set<String> fullNames = new TreeSet<>();
        TypeNameMatchRequestor matches = new TypeNameMatchRequestor() {
            @Override
            public void acceptTypeNameMatch(TypeNameMatch match) {
                if (("." + match.getFullyQualifiedName()).endsWith("." + name)) {
                    fullNames.add(match.getFullyQualifiedName());
                }
            }
        };
        new SearchEngine().searchAllTypeNames(null, SearchPattern.R_EXACT_MATCH, name.substring(name.lastIndexOf('.') + 1).toCharArray(),
                SearchPattern.R_EXACT_MATCH | SearchPattern.R_CASE_SENSITIVE, IJavaSearchConstants.TYPE,
                SearchEngine.createJavaSearchScope(false, new IJavaElement[] { project }, true), matches,
                IJavaSearchConstants.WAIT_UNTIL_READY_TO_SEARCH, monitor);
        for (String fullName : fullNames) {
            IType type = project.findType(fullName, monitor);
            if (Objects.nonNull(type)) {
                toReturn.add(type);
            }
        }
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
            List<IType> inherited = new ArrayList<>(List.of(hierarchy.getAllSuperclasses(type)));
            inherited.addAll(List.of(hierarchy.getAllSuperInterfaces(type)));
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
        Optional<String> nonJavaSource = NonJavaDeclarations.nonJavaSource(member);
        if (nonJavaSource.isPresent()) {
            return NonJavaDeclarations.declaration(member, nonJavaSource.get());
        }

        String uri = JDTUtils.toUri(member.getTypeRoot());
        int line = NO_LINE;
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
