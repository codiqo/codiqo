package io.codiqo.core.typescript;

import java.io.File;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.Triple;
import org.eclipse.collections.api.map.primitive.IntObjectMap;
import org.eclipse.collections.api.map.primitive.MutableIntObjectMap;
import org.eclipse.collections.impl.map.mutable.primitive.IntObjectHashMap;

import com.google.common.base.Joiner;
import com.google.common.base.Suppliers;
import com.google.common.collect.Lists;

import io.codiqo.api.code.CodeBlockInfo;
import io.codiqo.api.code.Finding;
import io.codiqo.api.code.SourceLocation;
import io.codiqo.api.code.UnitKind;
import io.codiqo.api.coverage.CodeBlockCoverage;
import io.codiqo.api.coverage.LineCoverage;
import io.codiqo.api.metrics.CodeBlockMetrics;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/** A function of a TypeScript or JavaScript file. */
@RequiredArgsConstructor
public class SourceUnit implements CodeBlockInfo {
    public static final String STEP = ".";
    private static final int TRIVIAL_NCSS_MAX = 2;
    private static final int TRIVIAL_CYCLO_MAX = 1;
    /**
     * A function that only returns markup is one statement however much it renders, so, unlike Java's, a trivial unit is
     * bounded in lines too: without the bound a component of plain elements would never be scored.
     */
    private static final int TRIVIAL_BODY_LINES_MAX = 3;

    private final File file;

    @Getter
    private final ReadUnit unit;

    private final String text;
    private final List<Finding> findings = Lists.newArrayList();
    private final MutableIntObjectMap<LineCoverage> lineCoverage = new IntObjectHashMap<>();
    private final Supplier<CodeBlockCoverage> coverage = Suppliers.memoize(() -> CodeBlockCoverage.from(lineCoverage));

    /**
     * The containers and the name, with the unit's number when the file repeats it. JavaScript has no overloads, so the
     * parameters tell nothing apart, and leaving them out keeps the name of a unit whose parameters changed.
     */
    @Override
    public String getSignature() {
        String path = Stream.of(getDeclaringType(), unit.getName()).filter(StringUtils::isNotEmpty).collect(Collectors.joining(STEP));
        return unit.getOccurrence() > 1 ? path + "#" + unit.getOccurrence() : path;
    }
    @Override
    public File getFile() {
        return file;
    }
    @Override
    public List<Finding> getFindings() {
        return findings;
    }
    @Override
    public IntObjectMap<LineCoverage> getLineCoverage() {
        return lineCoverage;
    }
    @Override
    public void lineCoverage(int lineNumber, LineCoverage line) {
        lineCoverage.put(lineNumber, line);
    }
    @Override
    public UnitKind getKind() {
        return unit.getKind();
    }
    @Override
    public String getDisplaySignature() {
        return unit.getNameAt() < 0 ? unit.getName() : unit.getName() + "(" + Joiner.on(", ").join(unit.getParameters()) + ")";
    }
    @Override
    public String getDeclaringType() {
        return Joiner.on(STEP).join(unit.getContainer());
    }
    @Override
    public List<String> getModifiers() {
        return unit.getModifiers();
    }
    @Override
    public int getArity() {
        return unit.getParameters().size();
    }
    @Override
    public SourceLocation getLocation() {
        return SourceLocation.builder()
                .startLine(unit.getStartLine())
                .startColumn(unit.getStartColumn())
                .endLine(unit.getEndLine())
                .endColumn(unit.getEndColumn())
                .build();
    }
    @Override
    public String getBody() {
        return text.substring(unit.getFrom(), unit.getTo());
    }
    @Override
    public boolean isTrivial() {
        return BooleanUtils.and(new boolean[] {
                unit.getNcss() <= TRIVIAL_NCSS_MAX,
                unit.getCyclo() <= TRIVIAL_CYCLO_MAX,
                unit.getInvocations().isEmpty(),
                unit.getBodyCodeLines() <= TRIVIAL_BODY_LINES_MAX });
    }
    @Override
    public CodeBlockCoverage coverage() {
        return coverage.get();
    }
    @Override
    public CodeBlockMetrics metrics() {
        return new Metrics();
    }
    /** what tells the unit from every other of its file, in any revision of it */
    public Triple<List<String>, String, Integer> identity() {
        return Triple.of(unit.getContainer(), unit.getName(), unit.getOccurrence());
    }
    @Override
    public String toString() {
        return file.getName() + ":" + getSignature();
    }

    private final class Metrics implements CodeBlockMetrics {
        @Override
        public CodeBlockInfo block() {
            return SourceUnit.this;
        }
        @Override
        public int lineCount() {
            return unit.getEndLine() - unit.getStartLine() + 1;
        }
        @Override
        public int nonCommentCodeLines() {
            return unit.getCodeLines();
        }
        @Override
        public int commentLines() {
            return unit.getCommentLines();
        }
        @Override
        public int cyclo() {
            return unit.getCyclo();
        }
        @Override
        public int cognitive() {
            return unit.getCognitive();
        }
        @Override
        public int ncss() {
            return unit.getNcss();
        }
        @Override
        public long npath() {
            return unit.getNpath();
        }
        @Override
        public int fanOut() {
            return unit.getFanOut();
        }
        @Override
        public int directInvocationCount() {
            return unit.getInvocations().size();
        }
        @Override
        public List<Integer> directInvocationLines() {
            return unit.getInvocations();
        }
        @Override
        public int declarationCodeLines() {
            return unit.getDeclarationCodeLines();
        }
        @Override
        public int bodyStartLine() {
            return unit.getBodyStartLine();
        }
        @Override
        public int bodyEndLine() {
            return unit.getBodyEndLine();
        }
        @Override
        public int bodyCodeLines() {
            return unit.getBodyCodeLines();
        }
        @Override
        public int bodyCommentLines() {
            return unit.getBodyCommentLines();
        }
        @Override
        public String toString() {
            return String.format(Locale.ROOT, "lines: %d, body_lines: %d, cyclo: %d, cognitive: %d, ncss: %d, invocations: %d",
                    lineCount(), bodyCodeLines(), cyclo(), cognitive(), ncss(), directInvocationCount());
        }
    }
}
