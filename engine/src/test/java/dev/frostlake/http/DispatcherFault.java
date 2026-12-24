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

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * Ends a listener's dispatcher with an Error, when a test says so and not when a heap happens to fill. The JDK server
 * writes a trace line on its dispatcher as it takes note of an exchange that was answered; while this is armed, that
 * line is written to a logging handler that throws there, as an allocation failing there would throw. The first
 * request a listener of the named group answers is therefore the last its dispatcher lives to note.
 *
 * <p>Closing it takes the handler away and puts the JDK server's logging back as it was.
 */
final class DispatcherFault extends Handler implements AutoCloseable {

    /** The name the JDK server logs under. */
    private static final String JDK_SERVER_LOGGER = "com.sun.net.httpserver";

    /** Held here: the logging framework keeps a logger only while something else does. */
    private final Logger jdkServerLogger = Logger.getLogger(JDK_SERVER_LOGGER);
    private final Level levelBefore = jdkServerLogger.getLevel();
    private final String groupPrefix;
    private final Error fault;
    private final AtomicBoolean thrown = new AtomicBoolean();

    private DispatcherFault(final String groupPrefix, final Error fault) {
        this.groupPrefix = groupPrefix;
        this.fault = fault;
    }

    /**
     * Arms the fault for the listeners whose thread group's name starts with a prefix (see ListenerThreads): the
     * group of one server, by its port, or of every server of the JVM.
     *
     * @param groupPrefix how the group's name starts
     * @param fault       the Error to end the dispatcher with, thrown once
     * @return the armed fault, to close when the test is done
     */
    static DispatcherFault arm(final String groupPrefix, final Error fault) {
        final DispatcherFault armed = new DispatcherFault(groupPrefix, fault);
        armed.setLevel(Level.ALL);
        armed.jdkServerLogger.addHandler(armed);
        armed.jdkServerLogger.setLevel(Level.ALL);
        return armed;
    }

    @Override
    public void publish(final LogRecord line) {
        final ThreadGroup group = Thread.currentThread().getThreadGroup();
        if (group != null && group.getName().startsWith(groupPrefix) && thrown.compareAndSet(false, true)) {
            throw fault;
        }
    }

    @Override
    public void flush() {
        // Nothing is kept to write.
    }

    @Override
    public void close() {
        jdkServerLogger.removeHandler(this);
        jdkServerLogger.setLevel(levelBefore);
    }
}
