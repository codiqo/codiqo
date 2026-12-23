package io.codiqo.core;

import java.util.Optional;

import io.codiqo.api.ClassGraphSpec;

/**
 * An empty {@link ClassGraphSpec} for the source-only degraded path: a failed build resolves no compiled classpath, so
 * no call is resolved. The units still carry the syntactic metrics the volume scorer needs.
 */
public class NoOpClassGraphSpec implements ClassGraphSpec {
    @Override
    public Optional<CallTarget> resolve(String className, String name, String descriptor, Optional<String> outerInstance) {
        return Optional.empty();
    }
    @Override
    public void close() {
    }
}
