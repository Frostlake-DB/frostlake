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
package dev.frostlake.storage;

import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * What holds rows a statement may take for itself on an engine whose sessions apply their changes beside each
 * other: a table's storage, and a stream, whose change records a statement that writes the stream's table adds to
 * and one that consumes the stream takes away. A statement that changes them takes the lock alone, and a thread
 * that holds the engine's data still while it reads shares it (see {@link RowReads}).
 */
public interface RowsLocked {

    /**
     * The lock on the rows.
     *
     * @return the lock
     */
    ReentrantReadWriteLock rowsLock();
}
