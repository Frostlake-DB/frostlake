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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CountDownLatch;

/**
 * Ends the process when its server can no longer serve - the standalone server's answer to a listener that ended of
 * an Error. Whatever started the process - a supervisor, a container, a CI step - sees it end with status
 * {@value #STATUS} and can start it again, where a process left running would be taken for a server.
 *
 * <p>The exit is the orderly one: the shutdown hooks run, so the server stops and the engine saves what it persists.
 * A heap that is full may leave a hook unable to finish, so the exit is given {@link #DEFAULT_GRACE_MILLIS} and the
 * process is halted after that by a thread made beforehand, while there was memory to make it.
 */
public final class ExitOnServerFailure implements ServerFailureHandler {

    /**
     * The status the process ends with - the one the JVM itself ends with under {@code -XX:+ExitOnOutOfMemoryError},
     * so both ways of ending for want of memory read alike.
     */
    public static final int STATUS = 3;

    /** How long the orderly exit may take before the process is halted. */
    public static final long DEFAULT_GRACE_MILLIS = 10_000L;

    private static final Logger logger = LoggerFactory.getLogger(ExitOnServerFailure.class);

    /** Opened when the server has failed, which starts the halting thread's wait. */
    private final CountDownLatch failed = new CountDownLatch(1);

    public ExitOnServerFailure() {
        this(DEFAULT_GRACE_MILLIS);
    }

    /**
     * @param graceMillis how long the orderly exit may take before the process is halted
     */
    public ExitOnServerFailure(final long graceMillis) {
        final Thread halting = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    failed.await();
                    Thread.sleep(graceMillis);
                } catch (final InterruptedException early) {
                    if (failed.getCount() > 0) {
                        return;
                    }
                }
                Runtime.getRuntime().halt(STATUS);
            }
        }, "frostlake-exit-guard");
        halting.setDaemon(true);
        halting.start();
    }

    @Override
    public void serverFailed(final DatabaseHttpServer server, final Throwable cause) {
        failed.countDown();
        try {
            logger.error("The server on port {} can no longer serve ({}): the process ends with status {}",
                server.getPort(), cause, STATUS);
            System.exit(STATUS);
        } catch (final RuntimeException | Error unable) {
            // An exit that cannot even begin, for want of memory to begin it with.
            Runtime.getRuntime().halt(STATUS);
        }
    }
}
