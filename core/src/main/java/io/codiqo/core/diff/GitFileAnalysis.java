package io.codiqo.core.diff;

import java.io.File;
import java.util.Collections;
import java.util.Optional;
import java.util.Set;

import org.apache.commons.io.FilenameUtils;
import org.apache.commons.lang3.builder.EqualsBuilder;
import org.apache.commons.lang3.builder.HashCodeBuilder;
import org.eclipse.collections.api.map.primitive.MutableIntObjectMap;
import org.eclipse.collections.impl.map.mutable.primitive.IntObjectHashMap;
import org.eclipse.jgit.diff.DiffEntry;

import com.google.common.collect.Sets;


import io.codiqo.api.ProjectSpec;
import io.codiqo.api.SourceLanguage;
import io.codiqo.api.coverage.LineCoverage;
import io.codiqo.api.diff.AffectedSymbolInfo;
import io.codiqo.api.diff.FileAnalysis;
import io.codiqo.lang.config.FileKinds;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

@Setter
@Getter
@ToString
public class GitFileAnalysis implements FileAnalysis {
    private String oldPath;
    private String newPath;
    private File file;
    private SourceLanguage language;
    private DiffEntry.ChangeType changeType;
    private String diffText;
    @ToString.Exclude
    private String contentBefore;
    @ToString.Exclude
    private String contentAfter;
    @ToString.Exclude
    private GitStructuredDiff structuredDiff;
    @ToString.Exclude
    private Set<AffectedSymbolInfo> potentiallyAffectedSymbols = Sets.newLinkedHashSet();
    @ToString.Exclude
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    private final Set<AffectedSymbolInfo> removedSymbols = Sets.newLinkedHashSet();
    @ToString.Exclude
    private MutableIntObjectMap<LineCoverage> lineCoverage = new IntObjectHashMap<>();
    private boolean testFile;
    @Getter(AccessLevel.NONE)
    private Optional<ProjectSpec> project = Optional.empty();

    @Override
    public MutableIntObjectMap<LineCoverage> getLineCoverage() {
        return lineCoverage;
    }
    @Override
    public void lineCoverage(int lineNumber, LineCoverage line) {
        lineCoverage.put(lineNumber, line);
    }
    @Override
    public Set<AffectedSymbolInfo> getRemovedSymbols() {
        return Collections.unmodifiableSet(removedSymbols);
    }
    public void removedSymbol(AffectedSymbolInfo symbol) {
        removedSymbols.add(symbol);
    }
    @Override
    public boolean isExtension(SourceLanguage lang) {
        return FilenameUtils.isExtension(file.getName(), lang.getExtensions());
    }
    @Override
    public boolean isGenerated() {
        return Optional.ofNullable(contentAfter)
                .or(() -> Optional.ofNullable(contentBefore))
                .filter(content -> FileKinds.of(file.getPath()).filter(kind -> kind.isGenerated(content)).isPresent())
                .isPresent();
    }
    @Override
    public void accept(ProjectSpec spec) {
        project = Optional.of(spec);
    }
    @Override
    public Optional<ProjectSpec> project() {
        return project;
    }
    @Override
    public int hashCode() {
        return new HashCodeBuilder()
                .append(file)
                .append(changeType)
                .append(diffText)
                .toHashCode();
    }
    @Override
    public boolean equals(Object o) {
        return o instanceof GitFileAnalysis that && new EqualsBuilder()
                .append(file, that.file)
                .append(changeType, that.changeType)
                .append(diffText, that.diffText)
                .isEquals();
    }
}
