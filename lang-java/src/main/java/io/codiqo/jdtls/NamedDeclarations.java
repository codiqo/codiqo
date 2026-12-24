package io.codiqo.jdtls;

import java.util.List;
import java.util.Optional;

import com.google.common.collect.Lists;

import lombok.Data;
import lombok.NoArgsConstructor;

/** What codiqo-jdtls-extension's DeclarationsByName and OtherLanguageDeclarations commands answer, read from its JSON. */
@Data
@NoArgsConstructor
public class NamedDeclarations {
    /** the full names of the types the name, or its qualifier, stands for */
    private List<String> types = Lists.newArrayList();
    /** whether the types are too many to show */
    private boolean ambiguous;
    /** the types that are not on the classpath, an import of the file or a supertype, so the name can be declared there */
    private List<String> missing = Lists.newArrayList();
    /** empty when the types do not have the member, or are too many to show */
    private List<Declaration> declarations = Lists.newArrayList();

    @Data
    @NoArgsConstructor
    public static class Declaration {
        private String uri;
        private int line;
        private String member;
        /** whether the class's source is in another language than Java, so that only its text can say where it declares anything */
        private boolean otherLanguage;

        /** absent when a type is declared */
        public Optional<String> getMember() {
            return Optional.ofNullable(member);
        }
        /** whether the class has Java sources, without which the server gives no line */
        public boolean hasSource() {
            return line >= 0;
        }
    }
}
