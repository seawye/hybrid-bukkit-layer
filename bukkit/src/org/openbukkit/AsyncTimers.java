// SPDX-License-Identifier: GPL-3.0-only
package org.openbukkit;

import java.util.concurrent.ScheduledThreadPoolExecutor;

final class AsyncTimers {
    private AsyncTimers() {}

    static ScheduledThreadPoolExecutor create(String name) {
        var timer = new ScheduledThreadPoolExecutor(1, r -> {
            Thread thread = new Thread(r, name);
            thread.setDaemon(true);
            return thread;
        });
        // Plugin unload can cancel thousands of timers with deadlines hours away.
        timer.setRemoveOnCancelPolicy(true);
        return timer;
    }
}
