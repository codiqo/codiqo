package io.codiqo.core.typescript;

import java.io.File;
import java.util.Map;

import org.apache.commons.lang3.mutable.MutableInt;
import org.eclipse.collections.api.map.primitive.IntObjectMap;
import org.eclipse.collections.api.map.primitive.MutableIntObjectMap;
import org.eclipse.collections.impl.map.mutable.primitive.IntObjectHashMap;

import com.google.common.collect.Maps;

import io.codiqo.api.coverage.LineCoverage;
import io.codiqo.api.coverage.LineCoverage.Status;
import lombok.experimental.UtilityClass;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Istanbul's {@code coverage-final.json}, which Vitest and Jest both write. A line has the hits of the statement that
 * starts on it, as Istanbul's own line figures do, and the branches whose choices start on it.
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

        Map<Integer, MutableInt> covered = Maps.newHashMap();
        Map<Integer, MutableInt> missed = Maps.newHashMap();
        for (Map.Entry<String, JsonNode> branch : file.get("branchMap").properties()) {
            JsonNode taken = file.get("b").get(branch.getKey());
            /** an if without an else has a second choice with no location, which is counted on the if's own line */
            int line = startLine(branch.getValue().get("loc"));
            for (JsonNode times : taken) {
                (times.asInt() > 0 ? covered : missed).computeIfAbsent(line, _ -> new MutableInt()).increment();
            }
        }

        MutableIntObjectMap<LineCoverage> toReturn = new IntObjectHashMap<>();
        hits.forEach((line, count) -> {
            int coveredBranches = covered.getOrDefault(line, new MutableInt()).intValue();
            int missedBranches = missed.getOrDefault(line, new MutableInt()).intValue();
            Status status = Status.MISSED;
            if (count > 0) {
                status = missedBranches > 0 ? Status.PARTIAL : Status.COVERED;
            }
            toReturn.put(line, new LineCoverage(status, count, coveredBranches, missedBranches));
        });
        return toReturn;
    }
    private int startLine(JsonNode location) {
        return location.get("start").get("line").asInt();
    }
}
