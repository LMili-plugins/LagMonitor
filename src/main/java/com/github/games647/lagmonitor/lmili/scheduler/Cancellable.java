package com.github.games647.lagmonitor.lmili.scheduler;

/** Platform-neutral handle for a scheduled task. */
public interface Cancellable {
    void cancel();

    boolean isCancelled();
}
