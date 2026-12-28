package io.codiqo.core.typescript;

import java.io.IOException;
import java.util.EnumSet;
import java.util.Set;

import org.apache.commons.lang3.SystemUtils;

import io.codiqo.api.BuildTool;
import io.codiqo.api.LanguageSpec;
import io.codiqo.api.LanguageSupport;
import io.codiqo.api.RunArgs;
import io.codiqo.api.SourceLanguage;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.api.review.ReviewLanguage;
import io.codiqo.lang.config.FileKinds;
import io.codiqo.util.Fetch;

/** TypeScript and JavaScript as codiqo registers them: the TypeScript compiler, Istanbul coverage and the project's ESLint. */
public class TypeScriptLanguageSupport implements LanguageSupport {
    @Override
    public SourceLanguage language() {
        return FileKinds.TYPESCRIPT;
    }
    @Override
    public Set<BuildTool> buildTools() {
        return EnumSet.of(BuildTool.NODE);
    }
    @Override
    public ReviewLanguage review() {
        return new TypeScriptReviewLanguage();
    }
    /** Node is downloaded, not taken from the machine, and only unpacked with the system's tar */
    @Override
    public void requireRuntime(RunArgs args) throws IOException {
        if (SystemUtils.IS_OS_WINDOWS) {
            throw new IOException("TypeScript is analysed on Linux and macOS only");
        }
    }
    @Override
    public void downloadRuntime(LogFactory logFactory, RunArgs args, Fetch fetch) throws IOException {
        TypeScriptLanguageSpec.typescript(logFactory, fetch);
        TypeScriptLanguageSpec.node(logFactory, fetch);
    }
    @Override
    public LanguageSpec analysis(LogFactory logFactory, RunArgs args, Fetch fetch) {
        return new TypeScriptLanguageSpec(logFactory, args, fetch);
    }
}
