package io.codiqo.submit;

import java.util.List;

import org.apache.commons.lang3.tuple.ImmutablePair;

import io.codiqo.api.JvmProjectSpec;
import io.codiqo.client.model.DependencyModel;
import io.codiqo.client.model.ModuleDependencyUsageModel;

/**
 * What a module depends on, as its build tool resolved it: the one part of a submission's project model that Maven and
 * Gradle describe differently. {@link ProjectModelPopulator} fills the rest alike for both.
 */
public interface ModuleDependencies {
    /** the module's resolved dependencies, in the order the build tool gives them */
    List<ModuleDependency> of(JvmProjectSpec module);

    /** a resolved dependency, and how one module uses it; the usage's id is the name the submission lists the dependency under */
    final class ModuleDependency extends ImmutablePair<DependencyModel, ModuleDependencyUsageModel> {
        private static final long serialVersionUID = 1L;

        public ModuleDependency(DependencyModel dependency, ModuleDependencyUsageModel usage) {
            super(dependency, usage);
        }
        public DependencyModel getDependency() {
            return getLeft();
        }
        public ModuleDependencyUsageModel getUsage() {
            return getRight();
        }
    }
}
