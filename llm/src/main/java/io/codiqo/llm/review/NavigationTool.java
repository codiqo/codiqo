package io.codiqo.llm.review;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

import org.apache.commons.lang3.StringUtils;

import com.google.common.base.Joiner;
import com.google.common.collect.Lists;

import io.codiqo.api.review.CodeAnswer;
import io.codiqo.api.review.CodeNavigation;
import io.codiqo.api.review.CodeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The tools the review's agents ask the language's own model of the code with ({@link CodeNavigation}), served by
 * {@link ReviewAnswers} beside the answer tools when the review has one. A reviewer looking for a method's callers
 * otherwise greps for its name, which also matches every other method of that name and misses a call through an
 * interface; one reading a library's code lists version directories under the local repository and unpacks a source
 * jar, which may be a version the build does not use. Each tool takes a file, a line and the symbol's name as written
 * there, the way an agent that has just read the file sees it.
 */
public enum NavigationTool {
    CALLERS("find_callers", "Lists every method or constructor in the repository's code, its tests included, that calls the method or constructor named"
            + " `symbol` on line `line` of `path`, given at its declaration or at one of its calls. The compiler's model of the code resolves it, so"
            + " overloads, calls through an interface or a superclass and method references are told apart, which grep cannot. Each caller comes"
            + " with the line of its call and its file, which tells a test apart. At most " + NavigationTool.MAX_LISTED + " are listed, then how many were left out.",
            CodeNavigation::callers, "callers", "nothing in the repository's code calls it, its tests included"),
    REFERENCES("find_references", "Lists every line of the repository's production code that refers to the symbol named `symbol` on line `line`"
            + " of `path`: a type, a field, a constant, a constructor or a method the repository declares, given at its declaration or at one of"
            + " its uses. The compiler's model of the code resolves it, so a same-named symbol of another type is left out. For a library's"
            + " symbol, grep the repository for its name. At most " + NavigationTool.MAX_LISTED + " are listed, then how many were left out.",
            CodeNavigation::references, "references", "nothing in the repository's production code refers to it"),
    IMPLEMENTATIONS("find_implementations", "Lists the types that implement or extend the type, or the methods that implement or override the"
            + " method, named `symbol` on line `line` of `path`, as the compiler's model of the code resolves them. At most " + NavigationTool.MAX_LISTED
            + " are listed, then how many were left out.", CodeNavigation::implementations,
            "implementations", "nothing implements or overrides it"),
    DEFINITION("find_definition", "Shows where the symbol named `symbol` on line `line` of `path` is declared, with the code around the declaration."
            + " For a library's class it shows that class's code at the version the build uses (decompiled when the library has no source"
            + " jar), so there is no need to look for jars. A symbol `path` does not have is looked for by its name on the classpath of that file's"
            + " module, its libraries and test code included: a type as `Type` or by its full name, a member as `Type.member`,"
            + " inherited when the type itself declares none of that name,"
            + " such as the class a library's class extends or another of its methods; `path` is then any source file of the module that uses it.", CodeNavigation::definitions, "declarations", "the compiler's model has no declaration for it");

    /** how many places one answer lists: a widely used method has hundreds of callers, and OpenCode cuts a tool's output at 51,200 bytes */
    public static final int MAX_LISTED = 40;

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final String toolName;
    private final String description;
    private final Query query;
    private final String found;
    private final String none;

    NavigationTool(String toolName, String description, Query query, String found, String none) {
        this.toolName = toolName;
        this.description = description;
        this.query = query;
        this.found = found;
        this.none = none;
    }
    public String getToolName() {
        return toolName;
    }
    public String getDescription() {
        return description;
    }
    /** the places found, as the text the agent reads, at most {@link #MAX_LISTED} of them */
    public String answer(CodeNavigation navigation, JsonNode arguments) throws IOException {
        String path = arguments.path("path").asString();
        int line = arguments.path("line").asInt();
        String symbol = arguments.path("symbol").asString();
        CodeAnswer answer = query.ask(navigation, path, line, symbol);
        List<CodeReference> places = answer.getPlaces();

        List<String> toReturn = Lists.newArrayList();
        if (answer.isByName()) {
            toReturn.add("`" + symbol + "` was not found as written at line " + line + " of " + path + ", so it was looked for by its name on the classpath of that file's module: " + places.size() + StringUtils.SPACE + found + ".");
            return listed(toReturn, places);
        }
        if (answer.getLine() != line) {
            toReturn.add("`" + symbol + "` is not on line " + line + " of " + path + "; it was found on line " + answer.getLine() + ", which this answers for.");
        }

        String asked = "`" + symbol + "` at " + path + ":" + answer.getLine();
        if (places.isEmpty()) {
            toReturn.add("No " + found + " of " + asked + ": " + none + ".");
            return Joiner.on(StringUtils.LF).join(toReturn);
        }
        toReturn.add(places.size() + StringUtils.SPACE + found + " of " + asked + ":");
        return listed(toReturn, places);
    }
    private static String listed(List<String> toReturn, List<CodeReference> places) {
        for (CodeReference place : places.subList(0, Math.min(places.size(), MAX_LISTED))) {
            String member = Optional.ofNullable(place.getMember()).filter(StringUtils::isNotBlank).map(name -> " in " + name).orElse(StringUtils.EMPTY);
            toReturn.add(place.getPlace() + ":" + place.getLine() + member);
            if (StringUtils.isNotEmpty(place.getNote())) {
                toReturn.add("Note: " + place.getNote() + ".");
            }
            toReturn.add(place.getExcerpt());
        }
        if (places.size() > MAX_LISTED) {
            toReturn.add("... and " + (places.size() - MAX_LISTED) + " more, not listed.");
        }
        return Joiner.on(StringUtils.LF).join(toReturn);
    }
    public static ObjectNode inputSchema() {
        ObjectNode toReturn = MAPPER.createObjectNode().put("type", "object");
        ObjectNode properties = toReturn.putObject("properties");
        properties.putObject("path").put("type", "string").put("description", "the file's path relative to the repository");
        properties.putObject("line").put("type", "integer").put("minimum", 1).put("description", "the line of the file the symbol is on, counted from 1");
        properties.putObject("symbol").put("type", "string").put("description", "the symbol's name as written on that line, alone (`save`) or after its"
                + " qualifier (`order.total`) when the line has that name more than once: no arguments, brackets or operators");
        toReturn.putArray("required").add("path").add("line").add("symbol");
        return toReturn;
    }
    public static Optional<NavigationTool> byToolName(String toolName) {
        for (NavigationTool tool : values()) {
            if (tool.toolName.equals(toolName)) {
                return Optional.of(tool);
            }
        }
        return Optional.empty();
    }

    @FunctionalInterface
    private interface Query {
        CodeAnswer ask(CodeNavigation navigation, String path, int line, String symbol) throws IOException;
    }
}
