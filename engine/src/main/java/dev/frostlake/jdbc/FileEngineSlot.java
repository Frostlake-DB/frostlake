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

package dev.frostlake.jdbc;

import dev.frostlake.DatabaseEngine;

/**
 * The place of one {@code jdbc:frostlake:file:} data directory among the directories this JVM has open: the engine
 * behind it with the lock it holds on the directory and the hook that shuts it down at exit.
 *
 * <p>Its monitor is what a connection and a close of the directory exclude each other by. The engine is opened
 * holding it, so connections asked for meanwhile wait for that one engine while other directories open and close
 * freely; it is shut down and its directory released holding it too, so a connection asked for meanwhile waits for
 * the directory to be free and then opens it anew. A place whose engine was closed, or could not be opened, is
 * used up: the directory's next connection takes a new one.
 */
final class FileEngineSlot {

    /** The engine, once opened; guarded by this place's monitor. */
    private DatabaseEngine engine;
    private Thread shutdownHook;
    private DataDirectoryLock directoryLock;

    /** Whether the place is used up; guarded by this place's monitor. */
    private boolean closed;

    /** The engine behind the directory, or null while none was opened. */
    DatabaseEngine engine() {
        return engine;
    }

    /** The hook that shuts the engine down when the JVM exits. */
    Thread shutdownHook() {
        return shutdownHook;
    }

    /** The lock held on the directory while the engine is open. */
    DataDirectoryLock directoryLock() {
        return directoryLock;
    }

    /** Whether the engine was closed or could not be opened. */
    boolean isClosed() {
        return closed;
    }

    /** The directory is open: its engine, the lock held on it and the hook registered for it. */
    void opened(final DatabaseEngine opened, final DataDirectoryLock lock, final Thread hook) {
        this.engine = opened;
        this.directoryLock = lock;
        this.shutdownHook = hook;
    }

    /** The place is used up. */
    void close() {
        this.closed = true;
    }
}
