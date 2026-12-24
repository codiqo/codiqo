package io.codiqo.jdtls.extension;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.jdt.core.IClassFile;
import org.eclipse.jdt.core.ICompilationUnit;
import org.eclipse.jdt.core.IMember;
import org.eclipse.jdt.core.IType;
import org.eclipse.jdt.core.ToolFactory;
import org.eclipse.jdt.core.dom.ASTNode;
import org.eclipse.jdt.core.dom.CompilationUnit;
import org.eclipse.jdt.core.dom.IBinding;
import org.eclipse.jdt.core.dom.Name;
import org.eclipse.jdt.core.dom.NodeFinder;
import org.eclipse.jdt.core.manipulation.CoreASTProvider;
import org.eclipse.jdt.core.util.IClassFileReader;
import org.eclipse.jdt.core.util.ISourceAttribute;
import org.eclipse.jdt.ls.core.internal.IDelegateCommandHandler;
import org.eclipse.jdt.ls.core.internal.JDTUtils;

/**
 * Finds what the name at a position declares when it is in a library written in another JVM language than Java, such as
 * Scala or Kotlin; for any other name it finds nothing, and the server's own definition request answers.
 *
 * <p>
 * Once such a library's source jar is attached, the Java model reads a class's position out of its Scala or Kotlin file
 * with the Java parser. It places most of the declarations at the file's first line, a licence header, and for a Scala
 * {@code List[Option[_, C]]} the parser itself fails with a NullPointerException, since Java 22 lets a parameter be named
 * {@code _}, which has no type. The failed request is the first one that asks for the class's source or for the range of
 * its name, a textDocument/definition included, so neither is asked of such a class here. The name is resolved through
 * the compiler's tree of the asking file, not {@code codeSelect}, which reads the source of a class to select one of its
 * constructors. A constructor call names the type, whose header is where Scala and Kotlin write its first constructor,
 * so the callers of such a constructor are not searched.
 *
 * <p>
 * The server's searches through libraries, for the references and the implementations of a name the repository or a Java
 * library declares, still read such sources, and can fail on one.
 */
public class OtherLanguageDeclarations implements IDelegateCommandHandler {
    private static final String JAVA_FILE = ".java";

    /**
     * The arguments are the file's URI and the position's line and character, counted from 0. Answers {@code
     * declarations}, as DeclarationsByName does.
     */
    @Override
    public Object executeCommand(String commandId, List<Object> arguments, IProgressMonitor monitor) throws Exception {
        ICompilationUnit file = JDTUtils.resolveCompilationUnit(String.valueOf(arguments.get(0)));
        if (Objects.isNull(file) || !file.exists()) {
            return Map.of("declarations", List.of());
        }

        int lineStart = 0;
        for (int line = 0; line < ((Number) arguments.get(1)).intValue(); line++) {
            lineStart = file.getSource().indexOf('\n', lineStart) + 1;
        }

        CompilationUnit tree = CoreASTProvider.getInstance().getAST(file, CoreASTProvider.WAIT_YES, monitor);
        ASTNode named = NodeFinder.perform(tree, lineStart + ((Number) arguments.get(2)).intValue(), 0);
        return Map.of("declarations", Stream.of(named)
                .filter(Name.class::isInstance)
                .map(name -> ((Name) name).resolveBinding())
                .filter(Objects::nonNull)
                .map(IBinding::getJavaElement)
                .filter(IMember.class::isInstance)
                .map(IMember.class::cast)
                .filter(OtherLanguageDeclarations::isWrittenInAnotherLanguage)
                .map(OtherLanguageDeclarations::declaration)
                .toList());
    }
    /** a class file names the file it was compiled from; one without that name is taken for Java's, as the model takes it */
    public static boolean isWrittenInAnotherLanguage(IMember member) {
        IClassFile compiled = member.getClassFile();
        if (Objects.isNull(compiled)) {
            return false;
        }

        IClassFileReader reader = ToolFactory.createDefaultClassFileReader(compiled, IClassFileReader.CLASSFILE_ATTRIBUTES);
        if (Objects.isNull(reader)) {
            return false;
        }
        ISourceAttribute source = reader.getSourceFileAttribute();
        return Objects.nonNull(source) && !String.valueOf(source.getSourceFileName()).endsWith(JAVA_FILE);
    }
    /** without a line, which only the text of the class's source can give */
    public static Map<String, Object> declaration(IMember member) {
        String uri = JDTUtils.toUri(member.getTypeRoot());
        if (member instanceof IType) {
            return Map.of("uri", uri, "line", DeclarationsByName.NO_LINE, "otherLanguage", true);
        }
        return Map.of("uri", uri, "line", DeclarationsByName.NO_LINE, "otherLanguage", true, "member", member.getElementName());
    }
}
