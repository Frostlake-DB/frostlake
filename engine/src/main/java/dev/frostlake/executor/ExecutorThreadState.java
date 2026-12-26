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

import dev.frostlake.metastore.model.Stream;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.transaction.StreamReadScope;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What a {@link QueryExecutor} keeps about the statement a thread is running: statements of several sessions run
 * beside each other on one executor, each on its own thread, so none of this is the executor's own.
 */
final class ExecutorThreadState {

    /** True while CREATE VIEW compiles its body in the view's own schema. */
    boolean compilingViewBody;

    /** The select reading a MATCH_RECOGNIZE's input, whose rows no aggregation policy guards; null for none. */
    FrostlakeParser.SelectClauseContext unpolicedSelect;

    /** Whether the view body planned next is read so (see DuplicateBlindReading); taken by planRelationBody. */
    boolean duplicateBlindView;

    /**
     * Marks the DML window during which a stream read registers on the current transaction, its offset advancing
     * when that transaction commits; a plain SELECT reads a stream without consuming it.
     */
    boolean consumingStreamContext;

    /**
     * Where the transaction a statement ended had begun, while that statement runs: a CTAS reads and consumes its
     * streams up to there, as a read inside the transaction would; null otherwise.
     */
    Long endedTransactionStart;

    /** Set by WAL replay only: the instant the next statement calls "now". */
    Instant pendingStatementInstant;

    /** What the last outermost statement called "now". */
    Instant lastStatementInstant;

    /**
     * Depth of correlated / lateral re-execution: non-zero while a subquery runs with an outer context, whose names a
     * plan-time scope walk cannot see.
     */
    int lateralExecutionDepth;

    /** The SELECT whose projection list is the statement's result. */
    FrostlakeParser.SelectStatementContext outermostSelect;

    /**
     * The results of the current flow chain's already-executed stages, in order, or null when no chain is
     * executing.
     */
    List<ResultSet> flowChainResults;

    /** Whether the query executing declares a table's columns, a CTAS's source. */
    boolean declaresTableColumns;

    /**
     * The streams the source SELECT of a CTAS read, which has no transaction to register them on: consumed once
     * the table is created and filled, so a failed CTAS consumes none.
     */
    final List<Stream> ctasStreamsRead = new ArrayList<Stream>();

    /** Where each of those streams was read up to. */
    final Map<Stream, StreamReadScope> ctasStreamScopes = new IdentityHashMap<Stream, StreamReadScope>();

    /**
     * The tables the DML statement running asked to find free of other sessions' transactions before it wrote them,
     * each with the name a refusal gives it: a statement that computes beside other sessions' asks again for the same
     * ones once it holds the engine's data alone.
     */
    final List<String[]> requiredUnlocked = new ArrayList<String[]>();

    /** The streams the running statement read and found free without taking them, to look for again. */
    final List<RequiredStream> requiredStreams = new ArrayList<RequiredStream>();

    // What the bodies being planned are read for. The statements of several sessions over one view or one procedure
    // share its parse tree, so a mark another thread could see would drop that session's DISTINCT too.

    /** The derived tables' bodies planned for a select counting their rows (see GeneratorRowReads#countsThrough). */
    final Set<FrostlakeParser.SelectStatementContext> countedThroughBodies = Collections.newSetFromMap(
        new IdentityHashMap<FrostlakeParser.SelectStatementContext, Boolean>());

    /** The relation bodies planned for a reader that cannot tell duplicate rows apart (see DuplicateBlindReading). */
    final Set<FrostlakeParser.SelectStatementContext> duplicateBlindBodies = Collections.newSetFromMap(
        new IdentityHashMap<FrostlakeParser.SelectStatementContext, Boolean>());

    /** The SELECT DISTINCT blocks planned without their DISTINCT for such a reader (see DuplicateBlindReading). */
    final Set<FrostlakeParser.SelectClauseContext> redundantDistincts = Collections.newSetFromMap(
        new IdentityHashMap<FrostlakeParser.SelectClauseContext, Boolean>());

    /** The grouped blocks planned without their grouping for such a reader (see DuplicateBlindReading). */
    final Set<FrostlakeParser.SelectClauseContext> redundantGroupings = Collections.newSetFromMap(
        new IdentityHashMap<FrostlakeParser.SelectClauseContext, Boolean>());

    /** The blocks passing their rows through to such a reader, readers of the same kind (see DuplicateBlindReading). */
    final Set<FrostlakeParser.SelectClauseContext> blindReaders = Collections.newSetFromMap(
        new IdentityHashMap<FrostlakeParser.SelectClauseContext, Boolean>());

    ExecutorThreadState() {
    }
}
