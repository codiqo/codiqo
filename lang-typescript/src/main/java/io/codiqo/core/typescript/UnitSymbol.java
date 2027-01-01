package io.codiqo.core.typescript;

import java.io.File;
import java.util.List;
import java.util.Optional;

import com.google.common.collect.Lists;

import io.codiqo.api.code.Caller;
import io.codiqo.api.code.CodeBlockInfo;
import io.codiqo.api.code.SourceLocation;
import io.codiqo.api.code.UnitKind;
import io.codiqo.api.diff.AffectedSymbolInfo;
import io.codiqo.client.model.CodeUnitModel;
import lombok.RequiredArgsConstructor;

/** a unit the commit changed or removed, with the units that use it */
@RequiredArgsConstructor
public class UnitSymbol implements AffectedSymbolInfo {
    private final SourceUnit unit;
    private final List<Caller> callers = Lists.newArrayList();

    public SourceUnit unit() {
        return unit;
    }
    @Override
    public List<Caller> getCallers() {
        return callers;
    }
    @Override
    public String getName() {
        return unit.getDisplaySignature();
    }
    @Override
    public File getFile() {
        return unit.getFile();
    }
    @Override
    public SourceLocation getLocation() {
        return unit.getLocation();
    }
    @Override
    public Optional<CodeBlockInfo> block() {
        return Optional.of(unit);
    }
    @Override
    public UnitKind getKind() {
        return unit.getKind();
    }
    @Override
    public boolean isDeprecated() {
        return unit.getUnit().isDeprecated();
    }
    /** the submission has no field that only TypeScript fills */
    @Override
    public void describe(CodeUnitModel model) {}
}
