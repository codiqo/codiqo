package io.codiqo.core.typescript;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class TypeScriptReviewLanguageTest {
    /** what a reviewer writes and what the index holds have to reduce to one name, or the label matches no unit */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "formatPrice | formatPrice",
            "formatPrice(value: number, currency) | formatPrice",
            "UserStore.load(id) | UserStore.load",
            "Cart.it(\"adds 1.5 items (twice)\") | Cart.it(\"adds 1.5 items (twice)\")",
            "CheckoutForm | CheckoutForm#2" })
    void aLabelNamesTheUnitItWasWrittenFor(String written, String indexed) {
        TypeScriptReviewLanguage language = new TypeScriptReviewLanguage();

        assertEquals(language.unit(indexed, indexed, "a.tsx"), language.labelled(written, "a.tsx"));
    }
    @Test
    void explainedChangesAreAccepted() {
        assertTrue(new TypeScriptReviewLanguage().acceptsExplainedChanges());
    }
}
