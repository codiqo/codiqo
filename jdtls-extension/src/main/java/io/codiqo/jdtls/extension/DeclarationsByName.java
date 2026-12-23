package io.codiqo.jdtls.extension;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.jdt.core.Flags;
import org.eclipse.jdt.core.ICompilationUnit;
import org.eclipse.jdt.core.IField;
import org.eclipse.jdt.core.IJavaElement;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.IMember;
import org.eclipse.jdt.core.IMethod;
import org.eclipse.jdt.core.ISourceRange;
import org.eclipse.jdt.core.IType;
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
    /** a type of the name is answered with its place only while so few share it; more are answered by their names alone */
    private static final int MAX_TYPES = 5;
    /** the line of a declaration in a class without sources, whose text only the server's decompiler writes */
    private static final int NO_SOURCE = -1;

    /**
     * The arguments are the file's URI and the name. Answers {@code types}, the full names of the types the name or its
     * qualifier stands for, {@code ambiguous}, whether those are too many to show, and {@code declarations}, each with its {@code uri}, its {@code line} counted from 0 or
     * {@link #NO_SOURCE}, and the {@code member}'s name, left out for a type; null for a file no project holds.
     */
    @Override
    public Object executeCommand(String commandId, List<Object> arguments, IProgressMonitor monitor) throws Exception {
        ICompilationUnit file = JDTUtils.resolveCompilationUnit(String.valueOf(arguments.get(0)));
        String name = String.valueOf(arguments.get(1));
        if (Objects.isNull(file) || !file.exists()) {
            return null;
        }

        List<IType> types = types(file, name, monitor);
        List<IMember> declared = new ArrayList<>();
        int memberAt = name.lastIndexOf('.');
        if (!types.isEmpty()) {
            declared.addAll(types);
        } else if (memberAt > 0) {
            types = types(file, name.substring(0, memberAt), monitor);
            if (types.size() <= MAX_TYPES) {
                for (IType type : types) {
                    declared.addAll(members(type, name.substring(memberAt + 1), monitor));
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
        return Map.of("types", types.stream().map(type -> type.getFullyQualifiedName('.')).toList(), "ambiguous", ambiguous, "declarations", declarations);
    }
    /**
     * The types the name stands for: the one of exactly that full name, else the one the file's imports and package give
     * it, else every type on the project's classpath whose full name ends with it. Each full name is one type, the first
     * on the classpath, which is the one the compiler reads.
     */
    private static List<IType> types(ICompilationUnit file, String name, IProgressMonitor monitor) throws JavaModelException {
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
    /** the type's fields, methods and constructors of the name, else those of the nearest type it inherits any from */
    private static List<IMember> members(IType type, String name, IProgressMonitor monitor) throws JavaModelException {
        List<IMember> toReturn = declared(type, name);
        if (toReturn.isEmpty()) {
            for (IType inherited : type.newSupertypeHierarchy(monitor).getAllSupertypes(type)) {
                if (toReturn.isEmpty()) {
                    toReturn = declared(inherited, name);
                }
            }
        }
        return toReturn;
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
