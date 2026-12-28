package io.codiqo.jdtls;

import java.util.List;
import java.util.Optional;

import com.google.common.collect.Lists;

import lombok.Data;
import lombok.NoArgsConstructor;

/** What codiqo-jdtls-extension's DeclarationsByName command answers, read from its JSON. */
@Data
@NoArgsConstructor
public class NamedDeclarations {
    /** the full names of the types the name, or its qualifier, stands for */
    private List<String> types = Lists.newArrayList();
    /** whether the types are too many to show */
    private boolean ambiguous;
    /** the types that are not on the classpath, an import of the file or a supertype, so the name can be declared there */
    private List<String> missing = Lists.newArrayList();
    /** the full names of types and members the name may have meant, when nothing has it */
    private List<String> similar = Lists.newArrayList();
    /** empty when the types do not have the member, or are too many to show */
    private List<Declaration> declarations = Lists.newArrayList();

    @Data
    @NoArgsConstructor
    public static class Declaration {
        private String uri;
        private int line;
        private String member;

        /** absent when a type is declared */
        public Optional<String> getMember() {
            return Optional.ofNullable(member);
        }
        /** whether the class has sources, without which the server gives no line */
        public boolean hasSource() {
            return line >= 0;
        }
    }
}
