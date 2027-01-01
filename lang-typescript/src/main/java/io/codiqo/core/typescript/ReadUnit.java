package io.codiqo.core.typescript;

import java.util.List;

import com.google.common.collect.Lists;

import io.codiqo.api.code.UnitKind;
import lombok.Data;

/** a unit as the reader process writes it ({@code units.cjs}): offsets count UTF-16 units, as Java's strings do */
@Data
public class ReadUnit {
    private UnitKind kind;
    private String name;
    private List<String> container = Lists.newArrayList();
    private int occurrence;
    private List<String> parameters = Lists.newArrayList();
    private List<String> modifiers = Lists.newArrayList();
    private boolean deprecated;
    private int from;
    private int to;
    /** where the unit's name stands, or -1 for one nothing can refer to, such as a test */
    private int nameAt;
    private int startLine;
    private int startColumn;
    private int endLine;
    private int endColumn;
    private int codeLines;
    private int commentLines;
    private int bodyCodeLines;
    private int bodyCommentLines;
    private int declarationCodeLines;
    private int bodyStartLine;
    private int bodyEndLine;
    private int cyclo;
    private int cognitive;
    private int ncss;
    private long npath;
    private int fanOut;
    private List<Integer> invocations = Lists.newArrayList();
}
