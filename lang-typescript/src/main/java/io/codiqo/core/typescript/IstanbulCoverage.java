package io.codiqo.core.typescript;

import java.io.File;
import java.util.Map;

import org.eclipse.collections.api.map.primitive.IntObjectMap;
import org.eclipse.collections.api.map.primitive.MutableIntObjectMap;
import org.eclipse.collections.impl.map.mutable.primitive.IntObjectHashMap;

import com.google.common.collect.HashMultiset;
import com.google.common.collect.Iterables;
import com.google.common.collect.Maps;
import com.google.common.collect.Multiset;

import io.codiqo.api.coverage.LineCoverage;
import io.codiqo.api.coverage.LineCoverage.Status;
import lombok.experimental.UtilityClass;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Istanbul's {@code coverage-final.json}, which Vitest and Jest both write. As in Istanbul's own line figures, a line
 * has the hits of the statement that starts on it. A branch belongs to the line it starts on, with all its choices,
 * those written further down included. Where no statement starts, as with a condition inside a component's markup, the
 * line is {@link Status#EMPTY}, which counts as no line, and still has its branches.
 */
@UtilityClass
public class IstanbulCoverage {
    /** each covered file's lines, by the absolute path the test runner knew the file under */
    public Map<String, IntObjectMap<LineCoverage>> read(File report) {
        Map<String, IntObjectMap<LineCoverage>> toReturn = Maps.newLinkedHashMap();
        for (Map.Entry<String, JsonNode> file : JsonMapper.shared().readTree(report).properties()) {
            toReturn.put(file.getKey(), lines(file.getValue()));
        }
        return toReturn;
    }
    private IntObjectMap<LineCoverage> lines(JsonNode file) {
        Map<Integer, Integer> hits = Maps.newTreeMap();
        for (Map.Entry<String, JsonNode> statement : file.get("statementMap").properties()) {
            hits.merge(startLine(statement.getValue()), file.get("s").get(statement.getKey()).asInt(), Math::max);
        }

        Multiset<Integer> covered = HashMultiset.create();
        Multiset<Integer> missed = HashMultiset.create();
        for (Map.Entry<String, JsonNode> branch : file.get("branchMap").properties()) {
            JsonNode taken = file.get("b").get(branch.getKey());
            /** an if without an else has a second choice with no location, which is counted on the if's own line */
            int line = startLine(branch.getValue().get("loc"));
            for (JsonNode times : taken) {
                (times.asInt() > 0 ? covered : missed).add(line);
            }
        }

        MutableIntObjectMap<LineCoverage> toReturn = new IntObjectHashMap<>();
        for (int line : Iterables.concat(hits.keySet(), covered.elementSet(), missed.elementSet())) {
            int count = hits.getOrDefault(line, 0);
            Status status = hits.containsKey(line) ? Status.MISSED : Status.EMPTY;
            if (count > 0) {
                status = missed.contains(line) ? Status.PARTIAL : Status.COVERED;
            }
            toReturn.put(line, new LineCoverage(status, count, covered.count(line), missed.count(line)));
        }
        return toReturn;
    }
    private int startLine(JsonNode location) {
        return location.get("start").get("line").asInt();
    }
}
