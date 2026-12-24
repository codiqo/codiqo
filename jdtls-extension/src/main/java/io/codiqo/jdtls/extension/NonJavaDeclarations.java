package io.codiqo.jdtls.extension;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.jdt.core.IClassFile;
import org.eclipse.jdt.core.ICompilationUnit;
import org.eclipse.jdt.core.IMember;
import org.eclipse.jdt.core.IMethod;
import org.eclipse.jdt.core.IType;
import org.eclipse.jdt.core.JavaModelException;
import org.eclipse.jdt.core.ToolFactory;
import org.eclipse.jdt.core.dom.CompilationUnit;
import org.eclipse.jdt.core.dom.IBinding;
import org.eclipse.jdt.core.dom.Name;
import org.eclipse.jdt.core.dom.NodeFinder;
import org.eclipse.jdt.core.manipulation.CoreASTProvider;
import org.eclipse.jdt.core.util.IClassFileReader;
import org.eclipse.jdt.core.util.ICodeAttribute;
import org.eclipse.jdt.core.util.IMethodInfo;
import org.eclipse.jdt.core.util.ISourceAttribute;
import org.eclipse.jdt.ls.core.internal.IDelegateCommandHandler;
import org.eclipse.jdt.ls.core.internal.JDTUtils;

/**
 * Resolves the name at a position when its declaration was compiled from a source that is not Java, such as Scala or
 * Kotlin. For any other name the answer is empty, and the caller asks jdt.ls itself.
 *
 * <p>
 * The Java model must not be asked where such a class declares anything. Once the library's source jar is attached, the
 * model reads the place out of the Scala or Kotlin file with the Java parser. Most declarations then end up at the
 * file's first line, a licence header. A Scala {@code List[Option[_, C]]} even fails the parser with a
 * NullPointerException, because since Java 22 a parameter can be named {@code _} and then has no type. The request that
 * fails is the first one that needs the class's source or the place of its name, and textDocument/definition is one.
 *
 * <p>
 * The name is therefore resolved in the compiler's tree of the asking file. {@code codeSelect} would read the source of
 * a class to select one of its constructors. A constructor call resolves to the class, because Scala and Kotlin write
 * the first constructor in the class's header, so the callers of such a constructor are not searched.
 *
 * <p>
 * One gap remains. When jdt.ls searches the libraries for the references or the implementations of a name that the
 * repository or a Java library declares, it still reads these sources and can fail on one.
 */
public class NonJavaDeclarations implements IDelegateCommandHandler {
    private static final String JAVA_FILE = ".java";

    /**
     * The arguments are the file's URI and the position's line and character, both counted from 0. The answer holds at
     * most one entry in {@code declarations}, described at {@link DeclarationsByName#executeCommand}.
     */
    @Override
    public Object executeCommand(String commandId, List<Object> arguments, IProgressMonitor monitor) throws Exception {
        ICompilationUnit file = JDTUtils.resolveCompilationUnit(String.valueOf(arguments.get(0)));
        if (Objects.isNull(file) || !file.exists()) {
            return answer(List.of());
        }

        CompilationUnit tree = CoreASTProvider.getInstance().getAST(file, CoreASTProvider.WAIT_YES, monitor);
        int position = tree.getPosition(((Number) arguments.get(1)).intValue() + 1, ((Number) arguments.get(2)).intValue());
        if (position < 0) {
            return answer(List.of());
        }

        if (NodeFinder.perform(tree, position, 0) instanceof Name name) {
            IBinding binding = name.resolveBinding();
            if (Objects.nonNull(binding) && binding.getJavaElement() instanceof IMember member) {
                Optional<String> source = nonJavaSource(member);
                if (source.isPresent()) {
                    return answer(List.of(declaration(member, source.get())));
                }
            }
        }
        return answer(List.of());
    }
    /**
     * The name of the source file the member's class was compiled from, when that file is not Java. The compiler writes
     * the name into the class file. A class without one counts as Java, as it does in the Java model.
     */
    public static Optional<String> nonJavaSource(IMember member) {
        IClassFile compiled = member.getClassFile();
        if (Objects.isNull(compiled)) {
            return Optional.empty();
        }
        return Optional.ofNullable(ToolFactory.createDefaultClassFileReader(compiled, IClassFileReader.CLASSFILE_ATTRIBUTES))
                .map(IClassFileReader::getSourceFileAttribute)
                .map(ISourceAttribute::getSourceFileName)
                .map(String::valueOf)
                .filter(source -> !source.endsWith(JAVA_FILE));
    }
    /** The declaration's own line stays open, since only the text of the source file can tell it. */
    public static Map<String, Object> declaration(IMember member, String source) throws JavaModelException {
        Map<String, Object> toReturn = new HashMap<>();
        toReturn.put("uri", JDTUtils.toUri(member.getTypeRoot()));
        toReturn.put("line", DeclarationsByName.NO_LINE);
        toReturn.put("nonJavaSource", source);
        if (!(member instanceof IType)) {
            toReturn.put("member", member.getElementName());
        }
        if (member instanceof IMethod method) {
            codeLine(method).ifPresent(line -> toReturn.put("codeLine", line));
        }
        return toReturn;
    }
    /**
     * The line of the source file, counted from 0, where the compiler placed the start of the method's code. Every JVM
     * compiler records it in the class file. An abstract method has no code, and so no line. Kotlin gives some of the code
     * it generates the line 0, which is no line of the file.
     */
    private static Optional<Integer> codeLine(IMethod method) throws JavaModelException {
        IClassFileReader reader = ToolFactory.createDefaultClassFileReader(method.getClassFile(), IClassFileReader.METHOD_INFOS | IClassFileReader.METHOD_BODIES);
        if (Objects.isNull(reader)) {
            return Optional.empty();
        }

        String descriptor = method.getSignature();
        return Stream.of(reader.getMethodInfos())
                .filter(info -> method.getElementName().equals(String.valueOf(info.getName())))
                .filter(info -> descriptor.equals(String.valueOf(info.getDescriptor())))
                .map(IMethodInfo::getCodeAttribute)
                .filter(Objects::nonNull)
                .map(ICodeAttribute::getLineNumberAttribute)
                .filter(Objects::nonNull)
                .flatMap(numbers -> Stream.of(numbers.getLineNumberTable()))
                .min(Comparator.comparingInt(entry -> entry[0]))
                .filter(entry -> entry[1] > 0)
                .map(entry -> entry[1] - 1);
    }
    private static Map<String, Object> answer(List<Map<String, Object>> declarations) {
        return Map.of("declarations", declarations);
    }
}
