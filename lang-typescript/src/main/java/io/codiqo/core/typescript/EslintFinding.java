package io.codiqo.core.typescript;

import io.codiqo.api.code.Finding;
import io.codiqo.api.code.SourceLocation;
import io.codiqo.client.model.DiagnosticModel;
import lombok.Value;

/** a message of the project's own ESLint, with the project's own rules */
@Value
public class EslintFinding implements Finding {
    String ruleId;
    String message;
    Severity severity;
    SourceLocation location;

    @Override
    public String getRuleId() {
        return ruleId;
    }
    @Override
    public String getMessage() {
        return message;
    }
    @Override
    public Severity getSeverity() {
        return severity;
    }
    @Override
    public SourceLocation getLocation() {
        return location;
    }
    /** the first line alone: a rule such as max-lines reports a range that runs on to the end of the file, past the unit it starts in */
    @Override
    public int getLastAttributedLine() {
        return location.getStartLine();
    }
    @Override
    public String getTool() {
        return DiagnosticModel.ToolEnum.ESLINT.getValue();
    }
    /** the plugin the rule comes from, which is how ESLint groups rules */
    @Override
    public String getCategory() {
        int plugin = ruleId.lastIndexOf('/');
        return plugin > 0 ? ruleId.substring(0, plugin) : getTool();
    }
    @Override
    public int getRank() {
        return severity.ordinal();
    }
    @Override
    public void describe(DiagnosticModel diagnostic) {}
}
