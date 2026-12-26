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

package dev.frostlake.transaction;

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.jdbc.DirectConnection;
import dev.frostlake.storage.ResultSet;

import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Three sessions of one engine, numbered from 0, for a test of what they do beside each other: the sessions of a
 * concurrent engine, or in-process connections, with the engine's sessions computing beside each other or one at a
 * time. A statement answers its rows as {@code a|b ;; c}, an update its count, a refusal {@code REFUSED} and its
 * text.
 */
final class EngineSessions {

    /** The longest a test waits for anything, in milliseconds. */
    static final long LONG_WAIT_MILLIS = 60000L;

    private final DatabaseEngine engine;
    private final ConcurrentDatabaseEngine concurrent;
    private final SessionContext[] sessions;
    private final DirectConnection[] connections;

    /**
     * @param direct         whether the sessions are in-process connections
     * @param parallelWrites whether the engine's sessions compute beside each other
     * @param settings       further engine properties, name then value
     */
    EngineSessions(final boolean direct, final boolean parallelWrites, final String... settings) {
        final Properties properties = new Properties();
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        for (int i = 0; i + 1 < settings.length; i += 2) {
            properties.setProperty(settings[i], settings[i + 1]);
        }
        engine = new DatabaseEngine(new EngineConfig(properties));
        if (direct) {
            concurrent = null;
            sessions = null;
            connections = new DirectConnection[] {new DirectConnection(engine), new DirectConnection(engine),
                new DirectConnection(engine)};
        } else {
            concurrent = ConcurrentDatabaseEngine.sharing(engine);
            sessions = new SessionContext[] {concurrent.createSession(), concurrent.createSession(),
                concurrent.createSession()};
            connections = null;
        }
    }

    DatabaseEngine engine() {
        return engine;
    }

    void close() throws SQLException {
        if (connections != null) {
            for (final DirectConnection connection : connections) {
                connection.close();
            }
        }
        if (concurrent != null) {
            concurrent.shutdown();
        }
        engine.shutdown();
    }

    /** Runs a statement in one session. */
    String say(final int side, final String sql) {
        final StringBuilder out = new StringBuilder();
        try {
            if (connections != null) {
                try (Statement statement = connections[side].createStatement()) {
                    if (!statement.execute(sql)) {
                        return String.valueOf(statement.getUpdateCount());
                    }
                    final java.sql.ResultSet rows = statement.getResultSet();
                    while (rows.next()) {
                        out.append(out.length() == 0 ? "" : " ;; ");
                        for (int i = 1; i <= rows.getMetaData().getColumnCount(); i++) {
                            out.append(i == 1 ? "" : "|").append(rows.getString(i));
                        }
                    }
                    return out.toString();
                }
            }
            final ResultSet rows = concurrent.executeQuery(sql, sessions[side]);
            while (rows.next()) {
                out.append(out.length() == 0 ? "" : " ;; ");
                for (int i = 0; i < rows.getColumnCount(); i++) {
                    out.append(i == 0 ? "" : "|").append(rows.getValue(i));
                }
            }
            return out.toString();
        } catch (final SQLException | RuntimeException refused) {
            return "REFUSED " + refused.getMessage();
        }
    }

    /** Runs each statement in every session. */
    void sayAll(final String... statements) {
        for (final String sql : statements) {
            for (int side = 0; side < 3; side++) {
                say(side, sql);
            }
        }
    }

    /** Starts a statement on a thread of its own; its answer lands in {@code answered}. */
    Thread sent(final int side, final String sql, final String[] answered) {
        final Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                answered[0] = say(side, sql);
            }
        }, "engine-session-" + side);
        thread.start();
        return thread;
    }

    /** Returns once the thread's statement runs inside a method of the class named. */
    static void awaitInside(final Thread thread, final String className, final String[] answered) {
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(LONG_WAIT_MILLIS);
        while (System.nanoTime() < deadline && thread.isAlive()) {
            for (final StackTraceElement frame : thread.getStackTrace()) {
                if (className.equals(frame.getClassName())) {
                    return;
                }
            }
            Thread.yield();
        }
        fail("the statement never reached " + className + ": " + answered[0]);
    }

    /** Returns once the thread's statement runs inside a method of that name of a class whose name begins so. */
    static void awaitInsideMethod(final Thread thread, final String classPrefix, final String method,
                                  final String[] answered) {
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(LONG_WAIT_MILLIS);
        while (System.nanoTime() < deadline && thread.isAlive()) {
            for (final StackTraceElement frame : thread.getStackTrace()) {
                if (frame.getClassName().startsWith(classPrefix) && method.equals(frame.getMethodName())) {
                    return;
                }
            }
            Thread.yield();
        }
        fail("the statement never reached " + classPrefix + "." + method + ": " + answered[0]);
    }

    static void join(final Thread thread, final String what) throws InterruptedException {
        thread.join(LONG_WAIT_MILLIS);
        assertFalse(thread.isAlive(), what);
    }
}
