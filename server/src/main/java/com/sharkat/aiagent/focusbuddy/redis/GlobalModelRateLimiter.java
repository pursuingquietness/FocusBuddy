package com.sharkat.aiagent.focusbuddy.redis;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

public interface GlobalModelRateLimiter {
    Permit acquire(UUID attemptId);

    enum Reason { GLOBAL_RATE_LIMITED, GLOBAL_LIMITER_UNAVAILABLE, GLOBAL_PERMIT_EXPIRED }

    final class Denied extends RuntimeException {
        private final Reason reason;

        public Denied(Reason reason) {
            super(reason.name());
            this.reason = reason;
        }

        public Reason reason() { return reason; }

        public static Denied find(Throwable failure) {
            for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                if (cause instanceof Denied denied) return denied;
            }
            return null;
        }
    }

    /** A replay can report the original deadline but cannot mint a second sender. */
    final class Permit implements AutoCloseable {
        public enum State { APPROVED, ACTUAL_HTTP_SENT, APPROVED_UNSENT, REPLAYED }
        private final long deadlineNanos;
        private final BooleanSupplier currentGeneration;
        private final Consumer<State> record;
        private final AtomicReference<State> state;

        public Permit(long deadlineNanos, boolean replayed, BooleanSupplier currentGeneration, Consumer<State> record) {
            this.deadlineNanos = deadlineNanos;
            this.currentGeneration = currentGeneration;
            this.record = record;
            state = new AtomicReference<>(replayed ? State.REPLAYED : State.APPROVED);
        }

        public long remainingNanos() { return Math.max(0, deadlineNanos - System.nanoTime()); }

        // Called at the Netty write boundary. The generation check reads only local state.
        public void startSending() {
            if (state.get() != State.APPROVED) throw new Denied(Reason.GLOBAL_PERMIT_EXPIRED);
            if (!currentGeneration.getAsBoolean()) {
                close();
                throw new Denied(Reason.GLOBAL_LIMITER_UNAVAILABLE);
            }
            if (remainingNanos() == 0 || !state.compareAndSet(State.APPROVED, State.ACTUAL_HTTP_SENT)) {
                close();
                throw new Denied(Reason.GLOBAL_PERMIT_EXPIRED);
            }
            record.accept(State.ACTUAL_HTTP_SENT);
        }

        @Override
        public void close() {
            if (state.compareAndSet(State.APPROVED, State.APPROVED_UNSENT)) record.accept(State.APPROVED_UNSENT);
        }
    }
}
