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

package dev.frostlake.executor;

import java.util.List;

/**
 * Where a refresh of a dynamic table that will be logged read its inputs: the inputs as they stood, and the place in
 * the write-ahead log at which they stood so.
 */
final class LoggedRefreshLook {

    /** The inputs, each stored table told by how many rows it held and some of them. */
    final List<LoggedRefreshInput> inputs;
    /** How many records the log had taken (see {@link DynamicTableLogSink#position}). */
    final long position;
    /** The last checkpoint then. */
    final long checkpoint;
    /** Whether the log and that checkpoint held everything the engine held. */
    final boolean held;
    /** The identity the engine's next stored row was to take. */
    final long nextRowIdentity;

    LoggedRefreshLook(final List<LoggedRefreshInput> inputs, final long position, final long checkpoint,
                      final boolean held, final long nextRowIdentity) {
        this.inputs = inputs;
        this.position = position;
        this.checkpoint = checkpoint;
        this.held = held;
        this.nextRowIdentity = nextRowIdentity;
    }
}
