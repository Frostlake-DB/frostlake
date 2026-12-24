/*
 * Copyright 2026 MLorek
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package dev.frostlake.http;

import com.sun.net.httpserver.HttpServer;

/**
 * The thread group a server starts its listeners in, so that the thread each listener accepts connections and reads
 * requests on - the JDK server's dispatcher, which that server makes as it starts - is a thread of this group. The
 * dispatcher is the JDK's own and is given no handler; a thread group is told when one of its threads ends of something
 * it did not catch, which for the dispatcher is an Error such as an exhausted heap. A listener without its dispatcher
 * keeps its port open and answers nothing, so the server is told at once (see
 * {@link DatabaseHttpServer#listenerEnded}).
 *
 * <p>The threads that serve the requests are made outside this group (see {@code DatabaseHttpServer.pool}): one of them
 * ending is its request's fault, and the pool replaces it.
 */
final class ListenerThreads extends ThreadGroup {

    /** The server whose listeners these are, until it stops. */
    private volatile DatabaseHttpServer server;

    /**
     * @param server the server to tell
     * @param port   the port the server listens on, which names the group
     */
    ListenerThreads(final DatabaseHttpServer server, final int port) {
        super("frostlake-http-listeners-" + port);
        this.server = server;
    }

    /**
     * Starts a listener on a thread of this group, and returns once it has started. The dispatcher it makes keeps the
     * JVM alive or does not as the calling thread does, as when that thread started the listener itself.
     *
     * @param listener the listener
     */
    void start(final HttpServer listener) {
        final Throwable[] refusal = new Throwable[1];
        final Thread starter = new Thread(this, new Runnable() {
            @Override
            public void run() {
                try {
                    listener.start();
                } catch (final RuntimeException | Error refused) {
                    refusal[0] = refused;
                }
            }
        }, getName() + "-start");
        starter.start();
        boolean interrupted = false;
        while (starter.isAlive()) {
            try {
                starter.join();
            } catch (final InterruptedException early) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        if (refusal[0] instanceof Error) {
            throw (Error) refusal[0];
        }
        if (refusal[0] != null) {
            throw (RuntimeException) refusal[0];
        }
    }

    /** Forgets the server, which has stopped: nothing is told of a listener ending from here on. */
    void release() {
        server = null;
    }

    @Override
    public void uncaughtException(final Thread thread, final Throwable cause) {
        try {
            super.uncaughtException(thread, cause);
        } catch (final RuntimeException | Error ignored) {
            // Reporting takes memory, which may be what ran out: the server is told all the same.
        } finally {
            final DatabaseHttpServer told = server;
            if (told != null) {
                told.listenerEnded(thread, cause);
            }
        }
    }
}
