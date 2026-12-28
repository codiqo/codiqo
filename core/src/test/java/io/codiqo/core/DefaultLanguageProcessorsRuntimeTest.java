package io.codiqo.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.common.collect.Lists;

import io.codiqo.api.BuildTool;
import io.codiqo.api.LanguageSpec;
import io.codiqo.api.LanguageSupport;
import io.codiqo.api.RunArgs;
import io.codiqo.api.SourceLanguage;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.api.review.ReviewLanguage;
import io.codiqo.core.logging.SlfLogFactory;
import io.codiqo.util.Fetch;

class DefaultLanguageProcessorsRuntimeTest {
    @Test
    void everyRegisteredLanguageDownloadsItsRuntime(@TempDir Path cache) throws Exception {
        List<String> downloaded = Lists.newArrayList();
        RunArgs args = new RunArgs();
        try (Fetch fetch = new Fetch(args, cache)) {
            DefaultLanguageProcessors.downloadRuntime(new SlfLogFactory(), args, fetch, List.of(new Recording("first", downloaded), new Recording("second", downloaded)));
        }

        assertEquals(List.of("first", "second"), downloaded);
    }

    private static final class Recording implements LanguageSupport {
        private final String name;
        private final List<String> downloaded;

        private Recording(String name, List<String> downloaded) {
            this.name = name;
            this.downloaded = downloaded;
        }
        @Override
        public Set<BuildTool> buildTools() {
            return EnumSet.allOf(BuildTool.class);
        }
        @Override
        public SourceLanguage language() {
            throw new UnsupportedOperationException();
        }
        @Override
        public ReviewLanguage review() {
            throw new UnsupportedOperationException();
        }
        @Override
        public void requireRuntime(RunArgs args) {
            throw new UnsupportedOperationException();
        }
        @Override
        public void downloadRuntime(LogFactory logFactory, RunArgs args, Fetch fetch) {
            downloaded.add(name);
        }
        @Override
        public LanguageSpec analysis(LogFactory logFactory, RunArgs args, Fetch fetch) {
            throw new UnsupportedOperationException();
        }
    }
}
