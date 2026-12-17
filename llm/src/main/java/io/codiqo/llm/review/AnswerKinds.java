package io.codiqo.llm.review;

import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.Range;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

import com.google.common.base.Joiner;
import com.google.common.collect.Lists;

import io.codiqo.llm.client.LlmJson;
import io.codiqo.llm.schema.LlmScoringResponse;
import lombok.experimental.UtilityClass;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * What every {@link AnswerKind} is made of: the pieces of its schema, the bug lists a review and the coordinator's
 * answer share, and the read that turns what keeps arguments from being an answer into a refusal naming each problem by
 * its path.
 */
@UtilityClass
public class AnswerKinds {
    /** the confidences the bug shape defines for a reported defect; LOW stays out, as a reviewer reports no guess */
    public static final EnumSet<LlmScoringResponse.Confidence> REPORTED_CONFIDENCE = EnumSet.of(LlmScoringResponse.Confidence.HIGH, LlmScoringResponse.Confidence.MEDIUM);
    /** the bug lists of a review and of the coordinator's answer, by severity: both carry the same bug schema */
    public static final List<String> SEVERITIES = List.of("blocking", "major", "minor");

    private static final JsonMapper SCHEMA = JsonMapper.builder().build();
    private static final ObjectMapper ANSWER = LlmJson.responseMapper();

    /** the arguments read as the type, through the mapper every answer but the coordinator's is read with */
    public <T> T read(JsonNode arguments, Class<T> type) {
        return read(ANSWER, arguments, type);
    }
    /** the arguments read as the type, a value Jackson cannot read refused under its path */
    public <T> T read(ObjectMapper mapper, JsonNode arguments, Class<T> type) {
        try {
            return mapper.treeToValue(arguments, type);
        } catch (JacksonException err) {
            throw new ReviewAnswers.RefusedAnswerException(describe(err));
        }
    }
    /** the three bug lists of an answer, each empty when the answer leaves it out */
    public LlmScoringResponse.Bugs readBugs(JsonNode arguments) {
        LlmScoringResponse.Bugs toReturn = read(arguments, LlmScoringResponse.Bugs.class);
        toReturn.setBlocking(Lists.newArrayList(CollectionUtils.emptyIfNull(toReturn.getBlocking())));
        toReturn.setMajor(Lists.newArrayList(CollectionUtils.emptyIfNull(toReturn.getMajor())));
        toReturn.setMinor(Lists.newArrayList(CollectionUtils.emptyIfNull(toReturn.getMinor())));
        return toReturn;
    }
    /**
     * Refuses an answer without the list it is about, or with null in its place, alike for every kind: neither is an
     * answer that lists nothing, which is the empty list.
     */
    public void requireList(JsonNode arguments, String list) {
        JsonNode value = arguments.get(list);
        if (Objects.isNull(value) || value.isNull()) {
            throw new ReviewAnswers.RefusedAnswerException(list + ": missing");
        }
    }
    /** refuses the answer with every problem found, each already named by its path; takes an answer with none */
    public void refuseProblems(List<String> problems) {
        if (CollectionUtils.isNotEmpty(problems)) {
            throw new ReviewAnswers.RefusedAnswerException(Joiner.on("; ").join(problems));
        }
    }
    /** the path of a list's entry, as a refusal names it */
    public String entry(String list, int index) {
        return list + "[" + index + "]";
    }
    /** one bug as the shared bug shape describes it, under each of the three severities */
    public void addBugLists(ObjectNode properties) {
        ObjectNode bug = object();
        ObjectNode bugProperties = bug.putObject("properties");
        bugProperties.set("type", enumOf(LlmScoringResponse.BugType.values()));
        bugProperties.set("title", string());
        bugProperties.set("description", string());
        bugProperties.set("file", string());
        bugProperties.set("line", integer());
        bugProperties.set("confidence", enumOf(REPORTED_CONFIDENCE.stream().map(Enum::name).toList()));
        bugProperties.set("suggestedFix", string());
        bugProperties.set("suggestedFileFix", string());
        required(bug, "type", "title", "description", "file", "line", "confidence");

        for (String severity : SEVERITIES) {
            properties.set(severity, arrayOf(bug.deepCopy()));
        }
    }
    public ObjectNode object() {
        return SCHEMA.createObjectNode().put("type", "object");
    }
    public ObjectNode string() {
        return SCHEMA.createObjectNode().put("type", "string");
    }
    public ObjectNode integer() {
        return SCHEMA.createObjectNode().put("type", "integer");
    }
    public ObjectNode bool() {
        return SCHEMA.createObjectNode().put("type", "boolean");
    }
    public ObjectNode scale(Range<Integer> scale) {
        return integer().put("minimum", scale.getMinimum()).put("maximum", scale.getMaximum());
    }
    public ObjectNode arrayOf(ObjectNode items) {
        ObjectNode toReturn = SCHEMA.createObjectNode().put("type", "array");
        toReturn.set("items", items);
        return toReturn;
    }
    /** the enum's constants as they are named */
    public ObjectNode enumOf(Enum<?>[] values) {
        return enumOf(Stream.of(values).map(Enum::name).toList());
    }
    /** the enum's constants in lower case, as the prompts write them */
    public ObjectNode lowercaseEnumOf(Enum<?>[] values) {
        return enumOf(Stream.of(values).map(value -> value.name().toLowerCase(Locale.ROOT)).toList());
    }
    public ObjectNode enumOf(List<String> values) {
        ObjectNode toReturn = string();
        ArrayNode allowed = toReturn.putArray("enum");
        values.forEach(allowed::add);
        return toReturn;
    }
    public void required(ObjectNode schema, String... fields) {
        ArrayNode toReturn = schema.putArray("required");
        for (String field : fields) {
            toReturn.add(field);
        }
    }
    /**
     * What a model reads to correct its answer: Jackson's message with the path to the value it is about, written the
     * way the answer's own fields are ({@code unitLabels[2].category}), never the Java classes the path runs through.
     */
    private static String describe(JacksonException err) {
        String path = err.getPath().stream()
                .map(step -> Objects.nonNull(step.getPropertyName()) ? "." + step.getPropertyName() : "[" + step.getIndex() + "]")
                .collect(Collectors.joining());
        if (StringUtils.isEmpty(path)) {
            return err.getOriginalMessage();
        }
        return Strings.CS.removeStart(path, ".") + ": " + err.getOriginalMessage();
    }
}
