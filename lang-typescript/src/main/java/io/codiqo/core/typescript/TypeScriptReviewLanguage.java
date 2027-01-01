package io.codiqo.core.typescript;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import org.apache.commons.lang3.StringUtils;

import com.google.common.base.Splitter;
import com.google.common.collect.Lists;

import io.codiqo.api.review.ReviewLanguage;
import io.codiqo.api.review.UnitName;
import io.codiqo.lang.config.FileKinds;

/**
 * How a TypeScript unit is named in a local review: as the index names it, its containers and its name with no
 * parameters ({@code UserStore.load}), a test by its call and title ({@code Cart.it("adds an item")}).
 */
public class TypeScriptReviewLanguage implements ReviewLanguage {
    private static final String NAMING_RULE = "For a TypeScript or JavaScript file, the signature is the function's name without its parameters,"
            + " e.g. \"formatPrice\" or \"CheckoutForm\" for a component, preceded by the class or object that holds it, e.g. \"UserStore.load\"."
            + " A function nested in another one belongs to the outer one."
            + " A test is its call with its title, preceded by its describe titles, e.g. \"Cart.it(\\\"adds an item\\\")\".";
    /** a parameter list a reviewer wrote anyway; a test's title opens with a quote */
    private static final Pattern PARAMETERS = Pattern.compile("\\((?![\"'`]).*$", Pattern.DOTALL);
    /** behind a name the file repeats, as in {@code save#2} */
    private static final Pattern OCCURRENCE = Pattern.compile("#\\d+$");

    @Override
    public Collection<String> extensions() {
        return FileKinds.TYPESCRIPT.getExtensions();
    }
    @Override
    public String namingRule() {
        return NAMING_RULE;
    }
    @Override
    public UnitName labelled(String signature, String path) {
        String title = StringUtils.substringAfter(signature, "(\"");
        if (StringUtils.isEmpty(title)) {
            return named(PARAMETERS.matcher(StringUtils.defaultString(signature)).replaceFirst(StringUtils.EMPTY));
        }
        return named(StringUtils.defaultString(signature));
    }
    @Override
    public UnitName unit(String name, String signature, String path) {
        return named(OCCURRENCE.matcher(StringUtils.defaultString(signature)).replaceFirst(StringUtils.EMPTY));
    }
    /** the project's ESLint findings are submitted, but the static analysis review keeps no lists for them yet */
    @Override
    public Set<String> triagedTools() {
        return Set.of();
    }
    @Override
    public boolean acceptsExplainedChanges() {
        return true;
    }
    /** a title may hold dots, so only the part before its call is split into containers */
    private static UnitName named(String signature) {
        String head = StringUtils.substringBefore(signature, "(\"");
        List<String> steps = Lists.newArrayList(Splitter.on(SourceUnit.STEP).trimResults().omitEmptyStrings().split(head));
        String member = steps.isEmpty() ? StringUtils.EMPTY : steps.removeLast();
        return new UnitName(steps, member + signature.substring(head.length()));
    }
}
