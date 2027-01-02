package io.codiqo.core.typescript;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import org.apache.commons.io.FilenameUtils;
import org.apache.commons.lang3.StringUtils;

import com.google.common.collect.Lists;

import io.codiqo.api.review.CodeAnswer;
import io.codiqo.api.review.CodeNavigation;
import io.codiqo.api.review.CodeReference;
import lombok.RequiredArgsConstructor;
import tools.jackson.databind.JsonNode;

/**
 * {@link CodeNavigation} answered by the TypeScript program the work tree was opened as ({@code navigation.cjs}). It
 * holds the repository's own sources only, so a symbol of an installed package is refused with where to read it.
 */
@RequiredArgsConstructor
public class TypeScriptNavigation implements CodeNavigation {
    private final Sidecar sidecar;
    private final Path workTree;
    private final Duration timeout;
    private final Predicate<Path> tests;

    @Override
    public CodeAnswer callers(String path, int line, String symbol) throws IOException {
        return ask("callers", path, line, symbol);
    }
    /** production code only, as the question promises: a tested symbol's uses in its tests would crowd out the rest */
    @Override
    public CodeAnswer references(String path, int line, String symbol) throws IOException {
        CodeAnswer found = ask("references", path, line, symbol);
        return new CodeAnswer(found.getLine(), found.getPlaces().stream().filter(place -> Predicate.not(tests).test(workTree.resolve(place.getPlace()))).toList());
    }
    @Override
    public CodeAnswer implementations(String path, int line, String symbol) throws IOException {
        return ask("implementations", path, line, symbol);
    }
    @Override
    public CodeAnswer definitions(String path, int line, String symbol) throws IOException {
        return ask("definitions", path, line, symbol);
    }
    private CodeAnswer ask(String question, String path, int line, String symbol) throws IOException {
        JsonNode answer = sidecar.lookUp("navigate", Map.of(
                "question", question,
                "path", workTree.resolve(path).normalize().toString(),
                "line", line,
                "symbol", symbol,
                "timeout", timeout.toMillis()));
        if (answer.has("refused")) {
            throw new IllegalArgumentException(answer.get("refused").asString().replace(workTree + "/", StringUtils.EMPTY));
        }

        List<CodeReference> places = Lists.newArrayList();
        for (JsonNode place : answer.get("places")) {
            String file = FilenameUtils.separatorsToUnix(workTree.relativize(Path.of(place.get("path").asString())).toString());
            places.add(new CodeReference(file, place.get("line").asInt(), place.path("member").asString(StringUtils.EMPTY), place.get("excerpt").asString()));
        }
        return new CodeAnswer(answer.get("line").asInt(), places);
    }
}
