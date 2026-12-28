package io.codiqo.core.typescript;

import java.io.IOException;
import java.util.Map;

import io.codiqo.lang.config.FileKinds;
import lombok.RequiredArgsConstructor;
import net.sourceforge.pmd.cpd.CpdLexer;
import net.sourceforge.pmd.cpd.TokenFactory;
import net.sourceforge.pmd.lang.LanguagePropertyBundle;
import net.sourceforge.pmd.lang.document.TextDocument;
import net.sourceforge.pmd.lang.document.TextRegion;
import net.sourceforge.pmd.lang.impl.CpdOnlyLanguageModuleBase;
import tools.jackson.databind.JsonNode;

/**
 * TypeScript for PMD's copy-paste detection, with the compiler's own tokens. PMD's TypeScript lexer does not know JSX,
 * where a text or a closing tag reads as an unterminated literal or a division.
 */
public class TypeScriptTokens extends CpdOnlyLanguageModuleBase {
    private static final int LITERAL = 1;
    private static final int GAP = 2;
    private static final int FIELDS = 3;

    private final Tokenizer tokenizer;

    public TypeScriptTokens(Tokenizer tokenizer) {
        super(LanguageMetadata.withId(FileKinds.TYPESCRIPT.getWireId()).name("TypeScript").extensions(FileKinds.TYPESCRIPT.getExtensions()).addDefaultVersion("latest"));
        this.tokenizer = tokenizer;
    }
    @Override
    public CpdLexer createCpdLexer(LanguagePropertyBundle bundle) {
        return new Lexer(tokenizer);
    }

    @FunctionalInterface
    public interface Tokenizer {
        /** @param params the file's path and its text */
        JsonNode tokens(Map<String, String> params) throws IOException;
    }

    /** the text sent is PMD's, whose line ends it normalised, so the offsets that come back are offsets into it */
    @RequiredArgsConstructor
    private static final class Lexer implements CpdLexer {
        private final Tokenizer tokenizer;

        @Override
        public void tokenize(TextDocument document, TokenFactory tokens) throws IOException {
            String text = document.getText().toString();
            JsonNode found = tokenizer.tokens(Map.of("path", document.getFileId().getAbsolutePath(), "text", text));
            for (int i = 0; i < found.size(); i += FIELDS) {
                int start = found.get(i + 1).asInt();
                int end = found.get(i + 2).asInt();
                String image = switch (found.get(i).asInt()) {
                    case LITERAL -> "literal";
                    /** a token equal to no other, where code outside every function was left out, so no clone spans the gap */
                    case GAP -> document.getFileId().getAbsolutePath() + start;
                    default -> text.substring(start, end);
                };
                tokens.recordToken(image, document.toLocation(TextRegion.fromBothOffsets(start, end)));
            }
        }
    }
}
