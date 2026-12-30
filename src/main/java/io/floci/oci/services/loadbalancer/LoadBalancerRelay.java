package io.floci.oci.services.loadbalancer;

import io.vertx.core.Vertx;
import io.vertx.core.net.NetSocket;

import java.util.function.Consumer;

/**
 * One direction of a connection through a listener: copies what {@code source} reads to
 * {@code destination} and stops reading while the destination cannot take more. Both sockets have to
 * be paused and on the same event loop, the only thread that touches a relay.
 */
final class LoadBalancerRelay {

    private final Vertx vertx;
    private final NetSocket source;
    private final NetSocket destination;
    private final Runnable received;
    private final Runnable finished;
    private long buffers;
    private boolean waiting;
    private boolean ended;
    private boolean done;

    /**
     * @param received runs for every buffer the source reads
     * @param finished runs once, when the source ended and the bytes it still held have been written
     */
    LoadBalancerRelay(Vertx vertx, NetSocket source, NetSocket destination, Runnable received, Runnable finished) {
        this.vertx = vertx;
        this.source = source;
        this.destination = destination;
        this.received = received;
        this.finished = finished;
    }

    /** Sets the handlers of the source, which its caller then resumes. */
    void start(Consumer<Throwable> failed) {
        source.handler(buffer -> {
            received.run();
            buffers++;
            destination.write(buffer);
            if (destination.writeQueueFull()) {
                waiting = true;
                source.pause();
                destination.drainHandler(ignored -> {
                    waiting = false;
                    source.resume();
                    if (ended) {
                        finishOnceRead();
                    }
                });
            }
        });
        source.endHandler(ignored -> end());
        source.closeHandler(ignored -> end());
        source.exceptionHandler(error -> {
            failed.accept(error);
            end();
        });
    }

    /** The source ended: finishes as soon as what it still holds has been handed over. */
    void end() {
        ended = true;
        finishOnceRead();
    }

    /**
     * A socket reports its end at once, even with buffers still queued behind a pause, and resume()
     * delivers those in a later task: go on until a whole turn of the event loop brought none.
     */
    private void finishOnceRead() {
        if (waiting || done) {
            return;
        }
        long seen = buffers;
        vertx.runOnContext(ignored -> {
            if (buffers != seen) {
                finishOnceRead();
            } else if (!waiting && !done) {
                done = true;
                finished.run();
            }
        });
    }
}
