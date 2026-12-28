package io.codiqo.node;

import java.time.LocalDate;

import org.apache.commons.lang3.tuple.ImmutableTriple;

/** a published Node version, the day it came out, and the name of its long-term-support line, empty when it has none */
public final class Release extends ImmutableTriple<String, LocalDate, String> {
    private static final long serialVersionUID = 1L;

    public Release(String version, LocalDate released, String lts) {
        super(version, released, lts);
    }
    public String getVersion() {
        return getLeft();
    }
    public LocalDate getReleased() {
        return getMiddle();
    }
    public String getLts() {
        return getRight();
    }
}
