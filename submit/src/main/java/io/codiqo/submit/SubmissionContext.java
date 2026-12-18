package io.codiqo.submit;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import com.google.common.collect.Lists;
import com.google.common.collect.Maps;

import io.codiqo.api.IndexingSummary;
import io.codiqo.api.ModuleSet;
import io.codiqo.api.RunArgs;
import io.codiqo.api.code.CompilerFinding;
import io.codiqo.api.diff.CommitAnalysis;
import io.codiqo.api.logging.LogFactory;
import io.codiqo.api.metrics.DriverScaler;
import io.codiqo.client.model.AnalysisSubmissionModel;
import io.codiqo.client.model.ClientInfoModel;
import io.codiqo.client.model.DependencyRegistryModel;
import io.codiqo.client.model.ModuleFullCoverageModel;
import io.codiqo.client.model.ProjectModel;
import lombok.Builder;
import lombok.Getter;
import lombok.Setter;

@Getter
@Builder
public class SubmissionContext {
    private final RunArgs args;
    private final ModuleSet modules;
    private final IndexingSummary index;
    private final CommitAnalysis analysis;
    private final Path workTree;
    private final LogFactory logFactory;
    private final String projectCode;
    private final String projectName;
    private final ClientInfoModel clientInfo;

    /** the compiler findings (Error Prone) of the runs of the commit's build that passed, attached on added lines */
    @Builder.Default
    private final List<CompilerFinding> compilerFindings = Lists.newArrayList();

    private final AnalysisSubmissionModel submissionModel;
    private final DependencyRegistryModel dependencyRegistryModel;
    private final ProjectModel projectModel;

    @Builder.Default
    private final Map<String, ModuleQualityTracker> qualityTrackers = Maps.newConcurrentMap();
    @Builder.Default
    private final Map<String, ModuleFullCoverageModel> moduleFullCoverages = Maps.newHashMap();

    @Setter
    private int methodCapQuantileProd;
    @Setter
    private int methodCapQuantileTest;
    @Setter
    private int constructorCapQuantileProd;
    @Setter
    private int constructorCapQuantileTest;

    @Setter
    @Builder.Default
    private DriverScaler methodScalerProd = DriverScaler.EMPTY;
    @Setter
    @Builder.Default
    private DriverScaler methodScalerTest = DriverScaler.EMPTY;
    @Setter
    @Builder.Default
    private DriverScaler constructorScalerProd = DriverScaler.EMPTY;
    @Setter
    @Builder.Default
    private DriverScaler constructorScalerTest = DriverScaler.EMPTY;

    @Setter
    @Builder.Default
    private SampleMaxTracker methodMaxProd = new SampleMaxTracker();
    @Setter
    @Builder.Default
    private SampleMaxTracker methodMaxTest = new SampleMaxTracker();
    @Setter
    @Builder.Default
    private SampleMaxTracker constructorMaxProd = new SampleMaxTracker();
    @Setter
    @Builder.Default
    private SampleMaxTracker constructorMaxTest = new SampleMaxTracker();

    public ModuleQualityTracker trackerFor(String moduleId) {
        return qualityTrackers.computeIfAbsent(moduleId, _ -> new ModuleQualityTracker());
    }
    public static SubmissionContext create(
            RunArgs args,
            ModuleSet modules,
            IndexingSummary index,
            CommitAnalysis analysis,
            Path workTree,
            LogFactory logFactory,
            String projectCode,
            String projectName,
            ClientInfoModel clientInfo,
            List<CompilerFinding> compilerFindings) {

        AnalysisSubmissionModel submissionModel = new AnalysisSubmissionModel();
        DependencyRegistryModel dependencyRegistryModel = new DependencyRegistryModel();
        submissionModel.setDependencies(dependencyRegistryModel);

        ProjectModel projectModel = new ProjectModel();
        projectModel.setCode(projectCode);
        projectModel.setName(projectName);

        return SubmissionContext.builder()
                .args(args)
                .modules(modules)
                .index(index)
                .analysis(analysis)
                .workTree(workTree)
                .logFactory(logFactory)
                .projectCode(projectCode)
                .projectName(projectName)
                .clientInfo(clientInfo)
                .compilerFindings(compilerFindings)
                .submissionModel(submissionModel)
                .dependencyRegistryModel(dependencyRegistryModel)
                .projectModel(projectModel)
                .build();
    }
}
