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

package dev.frostlake;

import org.slf4j.simple.SimpleServiceProvider;

import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

/**
 * The simple logger of the tests' JVMs, its file kept to a size: a run of the suite refuses tens of thousands of
 * statements on purpose, each a stack trace, and the logger appends to a file without end. The build names this
 * provider ({@code slf4j.provider}); a JVM started any other way logs as {@code simplelogger.properties} says.
 */
public final class CappedTestLogProvider extends SimpleServiceProvider {

    private static final String LOG_FILE = "db-engine-test.log";

    /** The most the file holds: the log starts over where the next line would pass it. */
    private static final long MOST_BYTES = 32L << 20;

    @Override
    public void initialize() {
        // The simple logger writes to a file it opens itself or to the standard error it finds as it starts.
        System.setProperty("org.slf4j.simpleLogger.logFile", "System.err");
        System.setProperty("org.slf4j.simpleLogger.cacheOutputStream", "true");
        final PrintStream standard = System.err;
        try {
            System.setErr(new PrintStream(new CappedLogFile(LOG_FILE, MOST_BYTES), true, StandardCharsets.UTF_8));
            super.initialize();
        } catch (final IOException unwritable) {
            throw new UncheckedIOException(unwritable);
        } finally {
            System.setErr(standard);
        }
    }
}
