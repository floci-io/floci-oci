package io.floci.oci.core.common;

import org.jboss.logging.Logger;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * Runs the tasks of one key in submission order, one at a time, while tasks of different keys run
 * independently on {@code backing}. Container Instances and Compute key it by instance OCID, so one
 * instance's lifecycle steps and restart-policy checks never overlap, and a slow image pull for
 * one instance never delays another.
 */
public final class KeyedSerialExecutor {

    private static final Logger LOG = Logger.getLogger(KeyedSerialExecutor.class);

    private final Executor backing;
    private final Map<String, Deque<Runnable>> queues = new HashMap<>();

    public KeyedSerialExecutor(Executor backing) {
        this.backing = backing;
    }

    /** False when {@code task} was dropped, because the backing executor takes no more work. */
    public boolean execute(String key, Runnable task) {
        boolean idle;
        synchronized (queues) {
            Deque<Runnable> queue = queues.get(key);
            idle = queue == null;
            if (idle) {
                queue = new ArrayDeque<>();
                queues.put(key, queue);
            }
            queue.add(task);
        }
        if (!idle) {
            return true;
        }
        try {
            backing.execute(() -> drain(key));
            return true;
        } catch (RejectedExecutionException e) {
            synchronized (queues) {
                queues.remove(key);
            }
            LOG.warnv("Dropped the background work of {0}: {1}", key, e.getMessage());
            return false;
        }
    }

    private void drain(String key) {
        while (true) {
            Runnable next;
            synchronized (queues) {
                Deque<Runnable> queue = queues.get(key);
                next = queue.poll();
                if (next == null) {
                    queues.remove(key);
                    return;
                }
            }
            try {
                next.run();
            } catch (RuntimeException e) {
                LOG.warnv(e, "Background work of {0} failed", key);
            }
        }
    }
}
