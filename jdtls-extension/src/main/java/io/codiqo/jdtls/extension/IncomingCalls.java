package io.codiqo.jdtls.extension;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.jdt.core.ICompilationUnit;
import org.eclipse.jdt.core.IField;
import org.eclipse.jdt.core.IInitializer;
import org.eclipse.jdt.core.IJavaElement;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.IMember;
import org.eclipse.jdt.core.IMethod;
import org.eclipse.jdt.core.ISourceRange;
import org.eclipse.jdt.core.IType;
import org.eclipse.jdt.core.JavaCore;
import org.eclipse.jdt.core.JavaModelException;
import org.eclipse.jdt.core.search.IJavaSearchScope;
import org.eclipse.jdt.core.search.SearchEngine;
import org.eclipse.jdt.internal.corext.callhierarchy.CallHierarchyCore;
import org.eclipse.jdt.internal.corext.callhierarchy.CallLocation;
import org.eclipse.jdt.internal.corext.callhierarchy.CallerMethodWrapper;
import org.eclipse.jdt.internal.corext.callhierarchy.MethodCall;
import org.eclipse.jdt.internal.corext.callhierarchy.MethodWrapper;
import org.eclipse.jdt.ls.core.internal.IDelegateCommandHandler;
import org.eclipse.jdt.ls.core.internal.JDTUtils;
import org.eclipse.jdt.ls.core.internal.handlers.JsonRpcHelpers;
import org.eclipse.jdt.ls.core.internal.handlers.SymbolUtils;
import org.eclipse.lsp4j.CallHierarchyIncomingCall;
import org.eclipse.lsp4j.CallHierarchyItem;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.SymbolTag;

/**
 * The server's callHierarchy/incomingCalls for a method one of whose callers JDT's search names by an element the model of
 * its file does not have. The first question about that element, its source range, fails the server's whole request, which
 * it answers with null: every caller of the method is lost, not only that one (seen on jdt.ls 1.63.0 and 1.64.0).
 *
 * <p>
 * Two kinds of caller are named so. One is in an anonymous class inside a lambda: the search puts the class under the
 * lambda, while the model holds no lambdas and puts it under the method around. The other is a class without a written
 * constructor whose superclass's constructor is searched: the call is in the code the compiler adds, which the search
 * names as the class's initializer. This runs the same search and takes such a caller from the file's model instead, by
 * the position of its call. Every other caller is answered as the server answers it.
 */
public class IncomingCalls implements IDelegateCommandHandler {
    /**
     * The arguments are the file's URI and the line and column, counted from 0, the server would be asked at. Answers the
     * callers in the sources of the workspace's projects, or null where there is nothing to search from: a file no project
     * holds, or a position without a method, a constructor or a field.
     */
    @Override
    public Object executeCommand(String commandId, List<Object> arguments, IProgressMonitor monitor) throws Exception {
        ICompilationUnit file = JDTUtils.resolveCompilationUnit(String.valueOf(arguments.get(0)));
        if (Objects.isNull(file) || !file.exists()) {
            return null;
        }
        IMember called = called(file, JsonRpcHelpers.toOffset(file, number(arguments.get(1)), number(arguments.get(2))));
        if (Objects.isNull(called)) {
            return null;
        }
        MethodWrapper[] roots = CallHierarchyCore.getDefault().getCallerRoots(new IMember[] { called });
        if (Objects.isNull(roots) || roots.length == 0) {
            return null;
        }

        IJavaProject[] projects = JavaCore.create(ResourcesPlugin.getWorkspace().getRoot()).getJavaProjects();
        IJavaSearchScope scope = SearchEngine.createJavaSearchScope(projects, IJavaSearchScope.SOURCES | IJavaSearchScope.REFERENCED_PROJECTS);
        MethodWrapper search = new SourceCallers(roots[0].getMethodCall(), scope);
        if (!search.canHaveChildren()) {
            return null;
        }

        /** the added constructor and the added initializer of one class are two callers to the search and one in the file */
        Set<CallHierarchyIncomingCall> toReturn = new LinkedHashSet<>();
        for (MethodWrapper caller : search.getCalls(monitor)) {
            Collection<CallLocation> calls = caller.getMethodCall().getCallLocations();
            if (Objects.nonNull(calls) && !calls.isEmpty()) {
                toReturn.add(incomingCall(caller.getMember(), calls));
            }
        }
        return toReturn;
    }
    /** what the server takes as called: the symbol at the position, or the member around it when there is none or it is a type */
    private static IMember called(ICompilationUnit file, int offset) throws JavaModelException {
        IJavaElement around = file.getElementAt(offset);
        IMember enclosing = around instanceof IMethod || around instanceof IInitializer || around instanceof IField ? (IMember) around : null;
        for (IJavaElement named : file.codeSelect(offset, 0)) {
            if (named instanceof IMember member && CallHierarchyCore.isPossibleInputElement(member)) {
                return member instanceof IType && Objects.nonNull(enclosing) ? enclosing : member;
            }
        }
        return enclosing;
    }
    private static CallHierarchyIncomingCall incomingCall(IMember found, Collection<CallLocation> calls) throws JavaModelException {
        ICompilationUnit file = found.getCompilationUnit();
        List<Range> ranges = new ArrayList<>();
        for (CallLocation call : calls) {
            ranges.add(JDTUtils.toRange(file, call.getStart(), call.getEnd() - call.getStart()));
        }

        IMember caller = found;
        if (!found.exists()) {
            caller = (IMember) file.getElementAt(calls.iterator().next().getStart());
        }

        ISourceRange written = caller.getSourceRange();
        CallHierarchyItem item = new CallHierarchyItem(JDTUtils.getName(caller), SymbolUtils.mapKind(caller), JDTUtils.toUri(file),
                JDTUtils.toRange(file, written.getOffset(), written.getLength()), ranges.get(0));
        IType declaring = caller.getDeclaringType();
        if (Objects.nonNull(declaring)) {
            item.setDetail(declaring.getFullyQualifiedName());
        }
        if (JDTUtils.isDeprecated(caller)) {
            item.setTags(List.of(SymbolTag.Deprecated));
        }
        return new CallHierarchyIncomingCall(item, ranges);
    }
    /** a JSON number arrives as whatever type the server's reader gives it */
    private static int number(Object argument) {
        String text = String.valueOf(argument);
        try {
            return (int) Double.parseDouble(text);
        } catch (NumberFormatException err) {
            throw new IllegalArgumentException("the line and the column must be numbers, not `" + text + "`", err);
        }
    }

    /** a search in a scope of its own: CallHierarchyCore keeps one for the whole server, which other requests read */
    private static final class SourceCallers extends CallerMethodWrapper {
        private final IJavaSearchScope scope;

        private SourceCallers(MethodCall called, IJavaSearchScope scope) {
            super(null, called);
            this.scope = scope;
        }
        @Override
        protected IJavaSearchScope getSearchScope() {
            return scope;
        }
    }
}
