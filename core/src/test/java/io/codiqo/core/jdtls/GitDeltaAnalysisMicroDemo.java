package io.codiqo.core.jdtls;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import org.slf4j.LoggerFactory;

import com.google.common.collect.Maps;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import io.codiqo.api.DeltaAnalyzer;
import io.codiqo.api.IndexingSummary;
import io.codiqo.api.LanguageProcessors;
import io.codiqo.api.ModuleSet;
import io.codiqo.api.RunArgs;
import io.codiqo.api.Settings;
import io.codiqo.api.diff.CommitAnalysis;
import io.codiqo.api.logging.Log;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.core.DefaultLanguageProcessors;
import io.codiqo.core.JGitDeltaAnalyzer;
import io.codiqo.core.logging.SlfLogFactory;
import io.codiqo.util.Fetch;

public class GitDeltaAnalysisMicroDemo {
    public static void main(String[] args) throws Exception {
        LogFactory logFactory = new SlfLogFactory();
        Log log = logFactory.getLogger(GitDeltaAnalysisMicroDemo.class);
        Map<String, String> given = Maps.newHashMap();
        for (String name : Settings.names()) {
            Optional.ofNullable(System.getProperty(name)).ifPresent(value -> given.put(name, value));
        }
        RunArgs run = new RunArgs();
        Settings.bind(run, given);
        run.setCommitId(System.getProperty("codiqo.commitId"));
        run.validate();

        log.info("running with args: " + run);

        String[] infoByDefault = { "org.eclipse.jgit" };
        LoggerContext slf = (LoggerContext) LoggerFactory.getILoggerFactory();
        for (String it : infoByDefault) {
            slf.getLogger(it).setLevel(Level.INFO);
        }

        try (Fetch fetch = new Fetch(run)) {
            try (LanguageProcessors registry = new DefaultLanguageProcessors(logFactory, run, fetch)) {
                registry.load(ModuleSet.of());

                DeltaAnalyzer analyzer = new JGitDeltaAnalyzer(logFactory, run, ModuleSet.of());
                CommitAnalysis analysis = analyzer.analyze();
                IndexingSummary index = registry.index(ModuleSet.of(), analysis);
                registry.collectAndCapture(index, analysis);
            }
        } finally {
            if (Objects.nonNull(run.getGit())) {
                run.getGit().close();
            }
        }
    }
}
