package io.codiqo.llm.review;

import java.util.Objects;

import org.apache.commons.lang3.BooleanUtils;

import io.codiqo.api.RunArgs;
import io.codiqo.util.ProgressStage;

/**
 * The calls {@link LlmRelay} has passed to the model, written to the build progress file
 * ({@link ProgressStage#modelCalls}) when one starts, when its first data comes, when it ends, and at most every
 * {@link RunArgs#REVIEW_MODEL_PROGRESS_INTERVAL} while the rest arrives. The first data is written however soon after
 * the start it comes: held back by the interval, a model that stalled right after it would never show when. The reviewers call in parallel, so a line is
 * written under the same lock its counts are read under: written outside it, an older count could land last, and the
 * watcher, which reads the last line, would show a call that had already ended.
 */
public final class ModelActivity {
    private final RunArgs args;

    private int open;
    private int answered;
    private int failed;
    private long lastDataAt;
    private long lastWrittenAt;

    public ModelActivity(RunArgs args) {
        this.args = Objects.requireNonNull(args);
    }
    public synchronized Call start() {
        open++;
        write();
        return new Call();
    }
    private synchronized void received(boolean first) {
        lastDataAt = System.currentTimeMillis();
        if (BooleanUtils.or(new boolean[] { first, lastDataAt - lastWrittenAt >= RunArgs.REVIEW_MODEL_PROGRESS_INTERVAL.toMillis() })) {
            write();
        }
    }
    private synchronized void ended(boolean wasAnswered) {
        open--;
        if (wasAnswered) {
            answered++;
        } else {
            failed++;
        }
        write();
    }
    private void write() {
        lastWrittenAt = System.currentTimeMillis();
        ProgressStage.modelCalls(args, open, answered, failed, lastDataAt);
    }

    /** One call; closed without {@link #answered()}, whether refused, cut short or given up by its agent, it failed. */
    public final class Call implements AutoCloseable {
        private boolean receiving;
        private boolean answered;

        private Call() {
        }
        public void received() {
            ModelActivity.this.received(BooleanUtils.isFalse(receiving));
            receiving = true;
        }
        public void answered() {
            answered = true;
        }
        @Override
        public void close() {
            ended(answered);
        }
    }
}
