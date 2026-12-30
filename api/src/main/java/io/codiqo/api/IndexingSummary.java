package io.codiqo.api;

import java.io.File;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import org.apache.commons.lang3.time.StopWatch;

import com.google.common.collect.Lists;
import com.google.common.collect.Multimap;
import com.google.common.collect.MultimapBuilder;
import com.google.common.collect.Sets;

import io.codiqo.api.code.CodeBlockInfo;
import io.codiqo.api.code.DeclaredType;
import io.codiqo.api.code.TypeReference;
import lombok.Builder;
import lombok.Data;
import lombok.Getter;

@Data
@Builder
@Getter
public class IndexingSummary {
    private File projectRoot;
    private ModuleSet modules;
    @Builder.Default
    private Multimap<File, CodeBlockInfo> blocks = MultimapBuilder.hashKeys().linkedHashSetValues().build();
    @Builder.Default
    private Set<File> parsedFiles = Sets.newHashSet();
    @Builder.Default
    private List<DeclaredType> types = Lists.newArrayList();
    @Builder.Default
    private List<TypeReference> references = Lists.newArrayList();
    @Builder.Default
    private SourceDates sourceDates = new SourceDates();
    @Builder.Default
    private List<Path> totalFiles = Lists.newArrayList();
    @Builder.Default
    private List<Path> skippedFiles = Lists.newArrayList();
    @Builder.Default
    private List<Path> ignoredFiles = Lists.newArrayList();
    private int skippedTrivial;
    private int totalNonTrivial;
    private StopWatch took;
}
