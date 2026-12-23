package io.codiqo.gradle;

import java.util.List;

import com.google.common.collect.Lists;

import io.codiqo.api.JvmProjectSpec;
import io.codiqo.client.model.DependencyModel;
import io.codiqo.client.model.MavenDependencyModel;
import io.codiqo.client.model.ModuleDependencyUsageModel;
import io.codiqo.gradle.model.DependencyData;
import io.codiqo.submit.ModuleDependencies;

/** A module's dependencies as Gradle's configurations resolved them, named by their Maven-ecosystem coordinates. */
public class GradleModuleDependencies implements ModuleDependencies {
    @Override
    public List<ModuleDependency> of(JvmProjectSpec module) {
        List<ModuleDependency> toReturn = Lists.newArrayList();
        for (DependencyData dependency : ((GradleProjectWrapper) module).getDependencies()) {
            MavenDependencyModel mavenDependencyModel = new MavenDependencyModel();
            mavenDependencyModel.setGroupId(dependency.getGroupId());
            mavenDependencyModel.setArtifactId(dependency.getArtifactId());
            mavenDependencyModel.setClassifier(dependency.getClassifier());
            mavenDependencyModel.setType(dependency.getType());

            DependencyModel dependencyModel = new DependencyModel();
            dependencyModel.setMavenInfo(mavenDependencyModel);
            dependencyModel.setName(dependency.getCoordinate());
            dependencyModel.setVersion(dependency.getVersion());

            ModuleDependencyUsageModel usage = new ModuleDependencyUsageModel();
            usage.setId(dependency.getCoordinate());
            usage.setScope(dependency.getScope());
            usage.setTransitive(dependency.getTransitive());
            toReturn.add(new ModuleDependency(dependencyModel, usage));
        }
        return toReturn;
    }
}
