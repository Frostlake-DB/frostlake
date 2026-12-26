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

import dev.frostlake.metastore.CounterDraw;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.transaction.ScriptedRequest;

import java.util.List;
import java.util.Map;

/**
 * What the calling thread was doing when a task's run or an alert's evaluation began that logs its own statements, for
 * the thread to go on with once the run has ended.
 */
final class RunLogging {

    /** Whether the run began on a thread of its own, inside no statement. */
    boolean ownThread;
    /** The request the run began in, or null. */
    ScriptedRequest request;
    /** What the statement around the run had recorded for its own record. */
    List<CounterDraw> draws;
    Map<String, ResultSet> results;
    Map<String, List<String>> answers;
    /** The checkpoints that statement owed already (see CheckpointDebt). */
    boolean owed;
    boolean owedUnlogged;
}
