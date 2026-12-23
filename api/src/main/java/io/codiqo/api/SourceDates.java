package io.codiqo.api;

import java.util.Date;
import java.util.Map;
import java.util.Optional;

import org.apache.commons.lang3.BooleanUtils;

import com.google.common.collect.Maps;

/**
 * When each module's indexed sources were last written, as the index walk found them. What a build produced before its
 * module's date (coverage data, compiled classes) describes other code than the one analysed.
 */
public final class SourceDates {
    private final Map<ProjectSpec, Date> newest = Maps.newHashMap();
    private final Map<ProjectSpec, Date> newestMain = Maps.newHashMap();

    public void add(ProjectSpec module, boolean test, Date date) {
        newest.merge(module, date, SourceDates::later);
        if (BooleanUtils.negate(test)) {
            newestMain.merge(module, date, SourceDates::later);
        }
    }
    /** the module's newest source, its tests included; empty when the walk indexed none */
    public Optional<Date> newest(ProjectSpec module) {
        return Optional.ofNullable(newest.get(module));
    }
    /** the module's newest source outside its test roots, which is what its main classes are compiled from */
    public Optional<Date> newestMain(ProjectSpec module) {
        return Optional.ofNullable(newestMain.get(module));
    }
    private static Date later(Date left, Date right) {
        return left.before(right) ? right : left;
    }
}
