package io.codiqo.lang.spec;

import java.util.Collection;

import io.codiqo.api.code.CodeBlockInfo;
import net.sourceforge.pmd.lang.java.ast.ASTExecutableDeclaration;
import net.sourceforge.pmd.lang.java.ast.ASTTypeDeclaration;
import net.sourceforge.pmd.lang.java.types.JMethodSig;

public interface JavaCodeBlockInfo extends CodeBlockInfo {
    ASTTypeDeclaration getType();
    ASTTypeDeclaration getEnclosingType();
    JMethodSig getGenericSignature();
    Collection<JInvocationBlock> getInvocations();

    ASTExecutableDeclaration getDeclaration();

    boolean isFinal();
    boolean isStatic();
    boolean isSynchronized();
    boolean isAbstract();
}
