package io.codiqo.gradle.model;

import java.io.Serializable;
import java.util.List;

import com.google.common.collect.Lists;

import io.codiqo.submit.outcome.ModuleBuild;
import lombok.Data;

/** one project's {@link ModuleBuild}, as the daemon read it from the task graph and the state of its tasks */
@Data
public class ModuleBuildData implements Serializable {
    private static final long serialVersionUID = 1L;

    private String id;
    private String baseDirectory;
    private boolean aggregator;
    private boolean parent;
    private ModuleBuild.Result result;
    private List<String> inputs = Lists.newArrayList();
    private List<String> downstream = Lists.newArrayList();
    private List<String> compilerOutputs = Lists.newArrayList();
}
