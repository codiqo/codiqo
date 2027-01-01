package io.codiqo.submit;

import java.io.File;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;

import org.apache.commons.lang3.StringUtils;

import io.codiqo.api.JvmProjectSpec;
import io.codiqo.api.PackageProjectSpec;
import io.codiqo.client.model.MavenModuleModel;
import io.codiqo.client.model.ModuleModel;
import io.codiqo.client.model.NpmModuleModel;
import io.codiqo.submit.ModuleDependencies.ModuleDependency;
import io.codiqo.util.RepositoryUrls;
import lombok.RequiredArgsConstructor;

/**
 * The project a submission belongs to: its default branch, its repository's URLs, and its modules with their source
 * roots and dependencies. It runs before every other populator, since the module metrics and the project's aggregates
 * are computed over the modules it lists, and a module missing here is missing from them without an error.
 */
@RequiredArgsConstructor
public class ProjectModelPopulator implements SubmissionPopulator {
    private final ModuleDependencies dependencies;

    @Override
    public void accept(SubmissionContext ctx) {
        if (StringUtils.isNotEmpty(ctx.getArgs().getDefaultBranch())) {
            ctx.getProjectModel().setDefaultBranch(ctx.getArgs().getDefaultBranch());
        }
        populateRepositoryUrls(ctx);
        populateModules(ctx);
        ctx.getSubmissionModel().setProject(ctx.getProjectModel());
    }
    private void populateModules(SubmissionContext ctx) {
        ctx.getModules().getProjects().forEach(spec -> {
            if (spec instanceof JvmProjectSpec module) {
                ModuleModel moduleModel = module(ctx.getWorkTree(), module);
                for (ModuleDependency dependency : dependencies.of(module)) {
                    String id = dependency.getUsage().getId();
                    ctx.getDependencyRegistryModel().getArtifacts().put(id, dependency.getDependency());
                    moduleModel.getDependencies().add(id);
                    moduleModel.getDependencyUsages().add(dependency.getUsage());
                }
                ctx.getProjectModel().getModules().add(moduleModel);
            } else if (spec instanceof PackageProjectSpec module) {
                ctx.getProjectModel().getModules().add(packageModule(ctx, module));
            }
        });
    }
    private static void populateRepositoryUrls(SubmissionContext ctx) {
        ctx.getArgs().getRemoteUrls().forEach(url -> {
            try {
                ctx.getProjectModel().getRepositoryUrls().add(RepositoryUrls.toUri(url));
            } catch (URISyntaxException err) {
                ctx.getLogFactory().getLogger(ProjectModelPopulator.class)
                        .warn("failed to parse repository URL: %s (%s)", RepositoryUrls.withoutCredentials(url), err.getReason());
            }
        });
    }
    private static ModuleModel module(Path workTree, JvmProjectSpec module) {
        Path projectDir = workTree.relativize(module.getBaseDirectory().toPath()).normalize();

        MavenModuleModel mavenModuleModel = new MavenModuleModel();
        mavenModuleModel.setGroupId(module.getGroupId());
        mavenModuleModel.setArtifactId(module.getArtifactId());
        mavenModuleModel.setVersion(module.getVersion());
        mavenModuleModel.setPackaging(module.getPackaging());
        module.parent().ifPresent(mavenModuleModel::setParent);

        ModuleModel toReturn = new ModuleModel();
        toReturn.setMavenInfo(mavenModuleModel);
        toReturn.setId(module.getId());
        toReturn.setName(module.getName());
        toReturn.setBaseDirectory(projectDir.toString());
        toReturn.getSourceRoots().addAll(relativeRoots(workTree.resolve(projectDir), module.getCompileSourceRoots()));
        toReturn.getTestSourceRoots().addAll(relativeRoots(workTree.resolve(projectDir), module.getTestCompileSourceRoots()));
        return toReturn;
    }
    private static ModuleModel packageModule(SubmissionContext ctx, PackageProjectSpec module) {
        NpmModuleModel npmModuleModel = new NpmModuleModel();
        npmModuleModel.setPackageName(module.getName());
        npmModuleModel.setVersion(module.getVersion());

        ModuleModel toReturn = new ModuleModel();
        toReturn.setNpmInfo(npmModuleModel);
        toReturn.setId(module.getId());
        toReturn.setName(module.getName());
        toReturn.setBaseDirectory(ctx.getWorkTree().relativize(module.getBaseDirectory().toPath()).normalize().toString());
        return toReturn;
    }
    private static List<String> relativeRoots(Path moduleDirectory, Collection<File> roots) {
        return roots.stream().map(root -> moduleDirectory.relativize(root.toPath()).normalize().toString()).toList();
    }
}
