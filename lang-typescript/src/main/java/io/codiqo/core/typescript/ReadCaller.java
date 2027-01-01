package io.codiqo.core.typescript;

import java.util.List;

import com.google.common.collect.Lists;

import io.codiqo.api.code.SourceLocation;
import io.codiqo.api.code.UnitKind;
import lombok.Data;

/** a unit that uses another one, as the reader process answers it; a use outside every unit is its file's */
@Data
public class ReadCaller {
    private String path;
    private String name;
    private List<String> container = Lists.newArrayList();
    private UnitKind kind;
    private int startLine;
    private int startColumn;
    private int endLine;
    private int endColumn;
    private List<Span> callSites = Lists.newArrayList();

    public SourceLocation location() {
        return SourceLocation.builder().startLine(startLine).startColumn(startColumn).endLine(endLine).endColumn(endColumn).build();
    }

    @Data
    public static class Span {
        private int startLine;
        private int startColumn;
        private int endLine;
        private int endColumn;

        public SourceLocation location() {
            return SourceLocation.builder().startLine(startLine).startColumn(startColumn).endLine(endLine).endColumn(endColumn).build();
        }
    }
}
