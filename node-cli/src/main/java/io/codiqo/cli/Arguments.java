package io.codiqo.cli;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;

import com.google.common.collect.Maps;

import io.codiqo.api.BuildTool;
import io.codiqo.api.RunArgs;
import io.codiqo.api.Settings;

/**
 * What a command was given, {@code name=value} each, the last one of a name. A command takes out the names that are its
 * own, and what is left are the run's settings, under the names both plugins give them: {@link Settings#bind} refuses a
 * name no setting has, so a misspelt one is never lost without a word.
 */
public final class Arguments {
    /** installed dependencies are untracked, and leaving them out of the index walk spares it most of the files there are */
    private static final String INSTALLED = "node_modules,**/node_modules";

    private final Map<String, String> values = Maps.newHashMap();

    public Arguments(List<String> given) {
        for (String argument : given) {
            values.put(StringUtils.substringBefore(argument, "="), StringUtils.substringAfter(argument, "="));
        }
    }
    /**
     * A value of the command's own. A blank one is refused, where a blank setting is no value given: it is what a CI
     * passes for a variable it lost, and {@code codiqo.sourceHidden=} would then send the source code of a project that
     * hides it.
     */
    public Optional<String> take(String name) {
        Optional<String> toReturn = Optional.ofNullable(values.remove(name));
        if (toReturn.filter(StringUtils::isBlank).isPresent()) {
            throw new IllegalArgumentException(name + " is blank: give it a value, or leave it out");
        }
        return toReturn;
    }
    /** a switch of the command's own, read as strictly as a setting: {@link Boolean#parseBoolean} takes every word but "true" for off */
    public boolean flag(String name) {
        return take(name)
                .map(text -> Optional.ofNullable(BooleanUtils.toBooleanObject(text.strip()))
                        .orElseThrow(() -> new IllegalArgumentException(name + "=" + text + " is not true or false")))
                .orElse(false);
    }
    public String require(String name) {
        return take(name).orElseThrow(() -> new IllegalArgumentException(name + " is required"));
    }
    /** the run's settings, once the command has taken out every name of its own */
    public RunArgs runArgs() {
        RunArgs toReturn = new RunArgs();
        toReturn.setBuildTool(BuildTool.NODE);
        Settings.bind(toReturn, values);
        /** whatever a CI set for every build tool: hotspots rank the types a module declares, which the analysis of TypeScript does not collect */
        toReturn.setHotspotsEnabled(false);
        toReturn.setExcludePaths(StringUtils.isEmpty(toReturn.getExcludePaths()) ? INSTALLED : INSTALLED + "," + toReturn.getExcludePaths());
        toReturn.validate();
        return toReturn;
    }
}
