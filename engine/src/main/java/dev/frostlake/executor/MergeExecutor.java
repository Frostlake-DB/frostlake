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

import dev.frostlake.EngineThreadLocal;
import dev.frostlake.executor.expressions.DefaultMarkerExpression;
import dev.frostlake.executor.expressions.Expression;
import dev.frostlake.executor.expressions.SubqueryExpression;
import dev.frostlake.executor.operators.MemoizedRows;
import dev.frostlake.executor.operators.StageOperator;
import dev.frostlake.metastore.model.Privilege;
import dev.frostlake.metastore.model.StreamVersionKind;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.metastore.model.TableColumn;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.security.SecurityManager;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.ResultSetColumn;
import dev.frostlake.storage.Row;
import dev.frostlake.storage.TableStorage;
import dev.frostlake.transaction.TransactionWriteSet;
import dev.frostlake.types.DataType;
import dev.frostlake.types.StatementResultWidths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.antlr.v4.runtime.ParserRuleContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * MERGE write-path query stage extracted from {@link QueryExecutor}: the full
 * {@code MERGE INTO target USING source ON ... WHEN [NOT] MATCHED ...} statement — source resolution
 * (VALUES / table / STREAM / subquery, with optional column aliases), ON-condition matching, the
 * WHEN MATCHED UPDATE/DELETE and WHEN NOT MATCHED INSERT clauses, and the buffered (deferred-apply)
 * vs. immediate write with stream tracking — plus the merged-context expression evaluation helpers and
 * the MERGE per-action count result. The statement is planned whole and run as one pipeline over the
 * target's rows ({@link SelectPlan}): the match, the one-update-per-row check, the WHEN MATCHED writes and
 * the WHEN NOT MATCHED inserts are its stages. Shared services (constraint enforcement, per-column value
 * resolution, CTE execution, stream/alias resolution, name/text helpers) stay on the owning executor
 * and are reached through {@code executor}; mutable per-query flags (deferred-apply, the nullable
 * late-wired stream manager) are read live so semantics stay byte-for-byte identical to the
 * pre-extraction code.
 */
final class MergeExecutor {

    private static final Logger logger = LoggerFactory.getLogger(MergeExecutor.class);

    private final QueryExecutor executor;
    private final TargetWriteGuards guards;

    MergeExecutor(final QueryExecutor executor) {
        this.executor = executor;
        this.guards = new TargetWriteGuards(executor);
    }

    // Per-statement, per-thread cache of the (invariant) MERGE evaluation shapes — at most a few
    // entries: the condition shape and the value shapes. Thread-local because this executor is a
    // per-engine singleton; cleared at every MERGE entry so no rows/tables outlive their statement.
    private final ThreadLocal<Map<String, MergeRowShape>> shapeCache =
        new EngineThreadLocal<Map<String, MergeRowShape>>() {
            @Override
            protected Map<String, MergeRowShape> initialValue() {
                return new HashMap<String, MergeRowShape>();
            }
        };

    /**
     * Whether a value a MERGE writes can be NULL, judged over the source relation as a select item is (see
     * {@link ResultNullability}): a number too wide for a NOT NULL column prints its type {@code {nullable}} when it
     * comes from a nullable source column, through an INSERT clause and an UPDATE alike (live-verified, as for INSERT;
     * see {@link QueryExecutor#enforceColumnConstraintsForDml}). A scalar subquery answers what it can answer, as
     * UPDATE's does (see {@link ScalarSubqueryNullability}).
     */
    private boolean mergeValueNullable(final Expression value, final Table sourceTable, final String sourceAlias) {
        if (value instanceof SubqueryExpression) {
            return ScalarSubqueryNullability.of(executor, (SubqueryExpression) value);
        }
        if (value instanceof DefaultMarkerExpression || sourceTable == null) {
            return false;
        }
        final Map<String, Table> aliases = new HashMap<>();
        aliases.put(sourceAlias != null ? sourceAlias : sourceTable.getName(), sourceTable);
        return new ResultNullability(sourceTable, aliases).of(value);
    }

    /** The target columns an INSERT clause writes from a value that can be NULL, one flag each; null when none. */
    private static boolean[] mergeNullableSources(final Table targetTable, final List<String> columnNames,
                                                  final List<Boolean> nullableValues) {
        boolean[] nullable = null;
        for (int i = 0; i < columnNames.size() && i < nullableValues.size(); i++) {
            if (nullableValues.get(i).booleanValue() && targetTable.hasColumn(columnNames.get(i))) {
                nullable = nullable != null ? nullable : new boolean[targetTable.columnCount()];
                nullable[targetTable.getColumnIndex(columnNames.get(i))] = true;
            }
        }
        return nullable;
    }

    private MergeRowShape shapeFor(final Table targetTable, final Table sourceTable,
                                   final String targetAlias, final String sourceAlias,
                                   final boolean unqualifiedFromSource) {
        final String key = System.identityHashCode(targetTable) + "|" + System.identityHashCode(sourceTable)
            + "|" + targetAlias + "|" + sourceAlias + "|" + unqualifiedFromSource;
        final Map<String, MergeRowShape> cache = shapeCache.get();
        MergeRowShape shape = cache.get(key);
        if (shape == null) {
            shape = MergeRowShape.build(targetTable, sourceTable, targetAlias, sourceAlias,
                unqualifiedFromSource,
                executor.getFunctionRegistry(), executor.getCatalog(), executor);
            cache.put(key, shape);
        }
        return shape;
    }

    /**
     * Execute MERGE from parsed context. The statement is planned whole — target and source resolved, names and
     * branch values judged — and then run as one pipeline over the target's rows: the match against the source,
     * the one-update-per-row check, the WHEN MATCHED updates and deletes, and the WHEN NOT MATCHED inserts.
     */
    Object executeMergeFromContext(final FrostlakeParser.MergeStatementContext ctx) {
        shapeCache.get().clear();
        try {
            // Ensure a transaction exists to buffer MERGE's writes into (autocommit then applies it at statement
            // end), or, where DML applies at once, to log them in: a MERGE that fails takes back what it wrote.
            if (!executor.getTransactionManager().hasActiveTransaction()
                    && !ExplainPlan.planning()) {
                executor.getTransactionManager().beginTransaction();
            }
            // WITH-prefixed DML is not Snowflake syntax (live-verified).
            final Map<String, ResultSet> cteResults = null;
            // Get target table
            final String targetTableName = executor.searchPathQualified(executor.resolveObjectName(ctx.objectName()));
            // The target is looked up the way a FROM clause looks a table up: a missing one is a missing
            // Object, named as written (live-verified).
            DmlTarget.requireTable(executor, targetTableName, "MERGE");
            final Table targetTable = executor.getCatalog().resolveTableAsWritten(targetTableName, "Object");
            // The key its rows are stored by, which the statistics of the statement's compilation read.
            targetTable.setQualifiedName(executor.getFullyQualifiedTableName(targetTableName));
            // An event table takes a MERGE that only deletes; one that inserts or updates writes rows into it.
            for (final FrostlakeParser.MergeClauseContext clause : ctx.mergeClause()) {
                if (clause.DELETE() == null) {
                    DmlTarget.refuseEventTable(targetTable, "MERGE");
                }
            }
            // A SQL function the statement calls is expanded into it (see CalledRoutineSources).
            CalledRoutineSources.require(ctx, executor);
            // A MERGE reads its target, then needs what its clauses do: INSERT, UPDATE and DELETE are asked in
            // that order, whatever order the clauses stand in (live-verified).
            executor.requirePrivilege(Privilege.SELECT, "TABLE", targetTableName, "Object");
            for (final Privilege written : new Privilege[] {Privilege.INSERT, Privilege.UPDATE, Privilege.DELETE}) {
                for (final FrostlakeParser.MergeClauseContext clause : ctx.mergeClause()) {
                    final boolean does = written == Privilege.INSERT ? clause.INSERT() != null
                        : written == Privilege.UPDATE ? clause.UPDATE() != null : clause.DELETE() != null;
                    if (does) {
                        executor.requirePrivilege(written, "TABLE", targetTableName);
                    }
                }
            }
            // Get optional target and source aliases. Both are direct identifier children of the
            // merge rule and either may be absent, so index alone cannot tell them apart: an
            // identifier before the USING token is the target's alias, after it the source's.
            String targetAlias = null;
            String sourceAlias = null;
            final int usingTokenIndex = ctx.USING().getSymbol().getTokenIndex();
            for (final FrostlakeParser.IdentifierContext aliasCtx : ctx.identifier()) {
                if (aliasCtx.getStart().getTokenIndex() < usingTokenIndex) {
                    targetAlias = executor.getIdentifier(aliasCtx);
                } else {
                    sourceAlias = executor.getIdentifier(aliasCtx);
                }
            }
            final String mergeTargetAlias = targetAlias;
            final String mergeSourceAlias = sourceAlias;
            // Get source data and source table structure
            List<Row> sourceRows = new ArrayList<>();
            Table sourceTable = null;
            String sourceDescription = "VALUES";
            final FrostlakeParser.MergeSourceContext mergeSource = ctx.mergeSource();
            if (mergeSource instanceof FrostlakeParser.MergeSourceValuesContext) {
                // USING (VALUES (...)) or USING VALUES ...: the list is a relation as a FROM item's is, its columns
                // COLUMN1 to COLUMNn unless the alias list renames them (live-verified).
                final FrostlakeParser.MergeSourceValuesContext valuesCtx =
                    (FrostlakeParser.MergeSourceValuesContext) mergeSource;
                final TableData values =
                    executor.valuesSource(valuesCtx.valueTupleList().valueTuple(), null, null, null);
                sourceRows = values.rows;
                sourceTable = values.table;
            } else if (mergeSource instanceof FrostlakeParser.MergeSourceTableContext) {
                // USING table_name — or a VIEW, a MATERIALIZED VIEW or a DYNAMIC TABLE, read as a FROM clause reads
                // it, or a STREAM, which is consumed on commit like INSERT ... SELECT FROM stream.
                final FrostlakeParser.MergeSourceTableContext tableCtx = (FrostlakeParser.MergeSourceTableContext) mergeSource;
                final String sourceTableName =
                    executor.searchPathQualified(executor.resolveObjectName(tableCtx.objectName()));
                // USING s AT(…) / BEFORE(…) / CHANGES(…) reads the source as a FROM item with the clause reads it.
                final TableData travelSource = tableCtx.timeTravelClause() == null ? null
                    : executor.identifierSourceAtTravelPoint(sourceTableName, sourceAlias, tableCtx.timeTravelClause(),
                        tableCtx.objectName().getStart());
                // Without an alias it answers to its own name, however far the statement qualifies it.
                final TableData namedSource = travelSource != null ? travelSource
                    : executor.planNamedSource(sourceTableName, sourceAlias != null ? sourceAlias
                        : FromSourceNames.lastPart(executor.resolveObjectNameParts(tableCtx.objectName())));
                if (namedSource != null) {
                    sourceRows = namedSource.rows;
                    sourceTable = namedSource.table;
                    sourceDescription = namedSource.describe();
                } else {
                    // Looked up the way a FROM clause looks a table up, before any row is read, so a missing
                    // source is a missing Object rather than missing storage (live-verified).
                    executor.requireSelect(sourceTableName);
                    sourceTable = executor.getCatalog().resolveTableAsWritten(sourceTableName, "Object");
                    final String fullyQualifiedSourceName = executor.getFullyQualifiedTableName(sourceTableName);
                    sourceTable.setQualifiedName(fullyQualifiedSourceName);
                    // Overlay-aware: a stage table populated by THIS transaction must be visible as the
                    // merge source (a raw scan saw only the committed base — empty for a fresh stage). Read
                    // when the match stage runs, as a query reads it: its row access policy keeps the rows the
                    // session may see and its masking policies mask them (live-verified).
                    sourceRows = new DeferredRows(new MemoizedRows(
                        executor.policedScan(sourceTable, fullyQualifiedSourceName)));
                    sourceDescription = "SCAN[" + sourceTable.getName() + "]";
                }
            } else if (mergeSource instanceof FrostlakeParser.MergeSourceSubqueryContext) {
                // USING (SELECT ...) — pass CTEs so subquery can reference them
                final FrostlakeParser.MergeSourceSubqueryContext subqueryCtx = (FrostlakeParser.MergeSourceSubqueryContext) mergeSource;
                // Planned here for its shape; its rows flow when the match stage runs.
                final PlannedQuery subquery = cteResults != null
                    ? executor.planSelectFromContext(subqueryCtx.selectStatement(), null, cteResults)
                    : executor.planSelectStatement(subqueryCtx.selectStatement());
                sourceRows = new DeferredRows(new MemoizedRows(QueryExecutor.plannedRows(subquery)));
                sourceDescription = "SUBQUERY{" + subquery.description + "}";
                // Create a table structure from the planned shape's columns
                final List<TableColumn> sourceColumns = new ArrayList<>();
                for (final ResultSetColumn rsCol : subquery.shape.getColumns()) {
                    // A column the subquery cannot make NULL is NOT NULL here, as a write from it prints it:
                    // USING (SELECT 12345 v) s writes s.v as {not null} (live-verified).
                    final TableColumn col = new TableColumn(rsCol.getName(), rsCol.getDataType(), rsCol.canBeNull(),
                        null, false, false, false);
                    // A branch value read through the source alias types like any other column, and so
                    // meets the compile-time match against the target's column — but only where the
                    // shape KNOWS the type. A projected bare NULL has none, and an untyped NULL is
                    // assignable to every column.
                    col.setStaticallyTyped(rsCol.getStaticType() != null);
                    sourceColumns.add(col);
                }
                sourceTable = new Table("SOURCE", sourceColumns, false);
                sourceTable.setCarriedFloors(subquery.shape.getCarriedFloors());
            }
            // Apply source column aliases if specified: USING (...) AS s (col1, col2, col3)
            if (ctx.identifierList() != null && sourceTable != null) {
                final List<String> aliases = new ArrayList<>();
                for (final FrostlakeParser.IdentifierContext idCtx : ctx.identifierList().identifier()) {
                    aliases.add(executor.getIdentifier(idCtx).toUpperCase(Locale.ROOT));
                }
                sourceTable = executor.applyColumnAliases(sourceTable, aliases);
            }
            final List<Row> mergeSourceRows = sourceRows;
            final Table mergeSourceTable = sourceTable;
            final String mergeSourceDescription = sourceDescription;
            // The target and the source each register a name (see FromSourceNames), and the same one twice
            // is refused: MERGE INTO t USING s t is "duplicate alias 'T'" (live-verified).
            final FromSourceNames sourceNames = new FromSourceNames(executor);
            sourceNames.register(targetAlias != null ? targetAlias
                : FromSourceNames.lastPart(executor.resolveObjectNameParts(ctx.objectName())));
            final String sourceName = sourceAlias != null ? sourceAlias : sourceNames.mergeSourceName(mergeSource);
            sourceNames.register(sourceName);
            sourceNames.rejectDuplicate();
            // The statement compiles once, before any row is read (see MergeCompilation).
            final RuntimeException subqueryRefusal = new MergeCompilation(executor).compile(ctx, targetTable,
                targetAlias, sourceTable, sourceAlias, true);
            // The source column each target column reads in an UPDATE or INSERT ALL BY NAME.
            final int[] byNamePositions = mergeSourceTable != null
                ? MergeByName.sourcePositions(targetTable, mergeSourceTable) : new int[0];
            // Track which source rows matched
            final Set<Integer> matchedSourceIndices = new HashSet<>();
            // Collect merge clauses (can have multiple WHEN MATCHED clauses with different conditions)
            final List<FrostlakeParser.MergeClauseContext> matchedClauses = new ArrayList<>();
            final List<FrostlakeParser.MergeClauseContext> notMatchedClauses = new ArrayList<>();
            for (final FrostlakeParser.MergeClauseContext clause : ctx.mergeClause()) {
                if (clause.MATCHED() != null && clause.NOT() == null) {
                    matchedClauses.add(clause);
                } else if (clause.NOT() != null && clause.MATCHED() != null) {
                    notMatchedClauses.add(clause);
                }
            }
            // Every value a branch writes is type-matched against its column before any row is read, as an
            // INSERT's is: WHEN MATCHED THEN UPDATE SET n = (1 = 1) is refused even when nothing matches.
            // A DECFLOAT value a branch writes into a VARIANT or a text column is held in the column's own form of it
            // (see DecfloatWrites); each such value is kept with its column's type.
            final Map<ParserRuleContext, DataType> decfloatValues = new HashMap<>();
            final Set<ParserRuleContext> jsonValues = rejectMistypedBranchValues(targetTable, targetAlias,
                sourceTable, sourceAlias, matchedClauses, notMatchedClauses, decfloatValues);
            // ... and judged by a projection policy as a projection is: UPDATE SET x = s.p and INSERT VALUES (s.p)
            // write the value into the target. The ON condition only uses the column.
            rejectRestrictedBranchValues(targetTable, targetAlias, sourceTable, sourceAlias, matchedClauses,
                notMatchedClauses);
            if (subqueryRefusal != null) {
                throw subqueryRefusal;
            }
            // A MERGE reads the rows of both its relations, and shows them by what it writes.
            if (!executor.aggregationFloors(targetTable).isEmpty()
                    || mergeSourceTable != null && !executor.aggregationFloors(mergeSourceTable).isEmpty()) {
                throw AggregationPolicyViolation.required();
            }
            // An EXPLAIN compiles the statement and reads no row (see ExplainPlan).
            if (ExplainPlan.planning()) {
                return null;
            }
            // Get ON condition (preserve whitespace for proper AND/OR parsing)
            final String onCondition = executor.getOriginalText(ctx.booleanExpr());
            // Get target table rows - use fully qualified name
            final String fullyQualifiedTargetName = executor.getFullyQualifiedTableName(targetTableName);
            // The PARTITIONS lock registers per STATEMENT KIND, not per matched row — a MERGE
            // locks its target table however its branches fire (live-verified).
            final var rewriteTxn = executor.getTransactionManager().getCurrentTransaction();
            if (rewriteTxn != null) {
                rewriteTxn.recordTableTouch(fullyQualifiedTargetName);
            }
            List<Row> targetRows = null;
            final TransactionWriteSet mergeWriteSet = executor.isDeferredApply()
                ? executor.getTransactionManager().getCurrentTransaction().getWriteSet() : null;
            // Deferred mode: the MERGE must see its TARGET through the transaction overlay — pending
            // updates applied, pending deletes removed, and this transaction's own pending INSERTS
            // matchable — otherwise a row inserted earlier in the same explicit transaction silently
            // never matches (its counts/updates are lost). Base rows keep their stable id (changes are
            // recorded by id); a pending insert has no id yet, so it carries its index in the write
            // set's insert list instead and is updated/removed in place there. Both lists stay null on
            // the immediate path.
            List<Long> targetRowIds = null;          // aligned with targetRows; null entry = pending insert
            List<Integer> targetPendingIdx = null;   // aligned with targetRows; -1 = base row
            if (executor.isDeferredApply()) {
                final TargetScan scan = TargetScan.of(executor, targetTable, fullyQualifiedTargetName, mergeWriteSet);
                final List<Row> pendingInsertRows = mergeWriteSet.pendingInserts(fullyQualifiedTargetName);
                targetRows = scan.with(pendingInsertRows);
                targetRowIds = scan.ids();
                targetPendingIdx = new ArrayList<>(Collections.nCopies(scan.rows().size(), Integer.valueOf(-1)));
                for (int i = 0; i < pendingInsertRows.size(); i++) {
                    targetRowIds.add(null);
                    targetPendingIdx.add(i);
                }
            } else {
                targetRows = TargetScan.of(executor, targetTable, fullyQualifiedTargetName, null).rows();
            }
            final List<Long> mergeTargetRowIds = targetRowIds;
            // A target row is judged only against the source rows its key equals, and a source row against the target
            // rows its key equals, as a hash join pairs them: the ON condition's equalities between a target column and
            // a source column key both sides.
            final int[][] onKeys = onKeyColumns(onCondition, targetTable, mergeSourceTable, mergeTargetAlias,
                mergeSourceAlias);
            final KeyBuckets sourceBuckets = onKeys == null ? null : KeyBuckets.of(valuesOf(mergeSourceRows), onKeys[1]);
            final List<Integer> mergeTargetPendingIdx = targetPendingIdx;
            // The plan over the target's rows; the source is the relation every stage reads beside them.
            final SelectPlan plan = new SelectPlan(executor, executor.getFunctionRegistry());
            plan.source(targetRows, "TARGET[" + targetTableName + "]");
            guards.police(plan, targetTable);
            final TargetSight sight = new TargetSight(executor, targetTable);
            // A target row whose chunk the clustering key's statistics prove the ON condition FALSE for joins no source.
            plan.add(new StageOperator("MERGE TARGET[" + targetTableName + "]") {
                @Override
                protected List<Row> apply(final List<Row> targets) {
                    // The chunks are described by the stored values, which a masked target's condition does not read.
                    return sight.isMasked() ? targets
                        : shapeFor(targetTable, mergeSourceTable, mergeTargetAlias, mergeSourceAlias, false).mayJoin(ExpressionEvaluator.parse(onCondition), targets);
                }
            });
            // A source row that joins to ANY target is "matched", so WHEN NOT MATCHED must skip it. Determine
            // this fully up front: the per-target update loop below stops at each target's FIRST matching
            // source, so relying on it to populate the matched set would leave a second source that matches
            // the same target unmarked — and it would then be wrongly INSERTed as a duplicate.
            plan.add(new StageOperator("MERGE MATCH[" + onCondition + "]{" + mergeSourceDescription + "}") {
                @Override
                protected List<Row> apply(final List<Row> stored) {
                    final List<Row> targets = sight.ofAll(stored);
                    final KeyBuckets targetBuckets = onKeys == null ? null : KeyBuckets.of(valuesOf(targets), onKeys[0]);
                    for (int sourceIdx = 0; sourceIdx < mergeSourceRows.size(); sourceIdx++) {
                        final Row sourceRow = mergeSourceRows.get(sourceIdx);
                        for (final Integer targetIdx : targetBuckets == null ? everyPosition(targets.size())
                                : targetBuckets.candidates(sourceRow.getValues(), onKeys[1])) {
                            if (evaluateMergeCondition(onCondition, targets.get(targetIdx.intValue()), sourceRow,
                                    targetTable, mergeSourceTable, mergeTargetAlias, mergeSourceAlias)) {
                                matchedSourceIndices.add(sourceIdx);
                                break;
                            }
                        }
                    }
                    return stored;
                }
            });
            // Snowflake refuses a MERGE whose target row more than one source row would change when one of them
            // updates it: two updates, or an update and a delete, leave the row's fate to the order the sources
            // are read in (see DuplicateRowRefusal). A row that only deletes, however many sources delete it, or
            // a duplicate join whose clauses all fall through, is fine, so the count is taken over the source
            // rows whose first WHEN MATCHED clause that holds updates or deletes (live-verified).
            // ERROR_ON_NONDETERMINISTIC_MERGE = FALSE lets one source win arbitrarily instead.
            if (errorOnNondeterministicMerge() && !matchedClauses.isEmpty()) {
                plan.add(new StageOperator("MERGE CHECK[one changing source per updated target row]") {
                    @Override
                    protected List<Row> apply(final List<Row> targets) {
                        for (int targetIdx = 0; targetIdx < targets.size(); targetIdx++) {
                            final Row targetRow = sight.of(targets.get(targetIdx));
                            int changingSources = 0;
                            boolean updated = false;
                            for (final Integer sourceIdx : sourceBuckets == null
                                    ? everyPosition(mergeSourceRows.size())
                                    : sourceBuckets.candidates(targetRow.getValues(), onKeys[0])) {
                                final Row sourceRow = mergeSourceRows.get(sourceIdx.intValue());
                                if (!evaluateMergeCondition(onCondition, targetRow, sourceRow, targetTable,
                                        mergeSourceTable, mergeTargetAlias, mergeSourceAlias)) {
                                    continue;
                                }
                                final FrostlakeParser.MergeClauseContext fired = firstMatchedClause(matchedClauses,
                                    targetRow, sourceRow, targetTable, mergeSourceTable, mergeTargetAlias,
                                    mergeSourceAlias);
                                if (fired != null) {
                                    changingSources++;
                                    updated |= fired.UPDATE() != null;
                                }
                            }
                            if (changingSources > 1 && updated) {
                                throw DuplicateRowRefusal.of(targetTable, targetRow);
                            }
                        }
                        return targets;
                    }
                });
            }
            // inserted, updated, deleted
            final long[] counts = new long[3];
            // Whether the statement has looked for another session's lock on its target: before its first write.
            final boolean[] lockChecked = new boolean[1];
            // Each matched target's write - its new image or its deletion - is settled before any row is written, so
            // a hybrid table's keys are judged whole (see TargetWriteGuards). The rows the stages read are the ones
            // the row access policy let the session see; each is found in the target by identity.
            final RowPositions targetPositions = new RowPositions(targetRows);
            final List<Row> scannedTargets = targetRows;
            plan.add(new StageOperator("WHEN MATCHED[" + matchedClauses.size() + " clauses]") {
                @Override
                protected List<Row> apply(final List<Row> targets) {
                    final List<Row> changed = new ArrayList<>();
                    final List<Row> images = new ArrayList<>();
                    final List<Integer> changedAt = new ArrayList<>();
                    final List<Row> deleted = new ArrayList<>();
                    final List<Integer> deletedAt = new ArrayList<>();
                    for (final Row targetRow : targets) {
                        final Row seenRow = sight.of(targetRow);
                        // Check if this target row matches any source row
                        for (final Integer sourceIdx : sourceBuckets == null ? everyPosition(mergeSourceRows.size())
                                : sourceBuckets.candidates(seenRow.getValues(), onKeys[0])) {
                            final Row sourceRow = mergeSourceRows.get(sourceIdx.intValue());
                            if (evaluateMergeCondition(onCondition, seenRow, sourceRow, targetTable, mergeSourceTable,
                                    mergeTargetAlias, mergeSourceAlias)) {
                                matchedSourceIndices.add(sourceIdx);
                                // Try each WHEN MATCHED clause until one matches
                                boolean acted = false;
                                for (final FrostlakeParser.MergeClauseContext matchedClause : matchedClauses) {
                                    // Check optional AND condition
                                    boolean conditionMatches = true;
                                    if (matchedClause.booleanExpr() != null) {
                                        final String additionalCondition =
                                            executor.getOriginalText(matchedClause.booleanExpr());
                                        conditionMatches = evaluateMergeCondition(additionalCondition, seenRow,
                                            sourceRow, targetTable, mergeSourceTable, mergeTargetAlias, mergeSourceAlias);
                                    }
                                    if (conditionMatches) {
                                        if (matchedClause.UPDATE() != null) {
                                            // Every value reads the target row as it was, in the order written,
                                            // and the row is written once (live-verified).
                                            final List<Object> newValues = new ArrayList<>(targetRow.getValues());
                                            final List<Integer> writtenColumns = new ArrayList<>();
                                            final boolean[] nullableWritten =
                                                new boolean[targetTable.columnCount()];
                                            final boolean[] foldedWritten =
                                                new boolean[targetTable.columnCount()];
                                            if (MergeByName.isByName(matchedClause)) {
                                                // Every target column takes the source column of its name.
                                                for (int c = 0; c < byNamePositions.length; c++) {
                                                    if (byNamePositions[c] >= 0) {
                                                        final Object value =
                                                            sourceRow.getValue(byNamePositions[c]);
                                                        DeferredFault.read(value);
                                                        newValues.set(c, value);
                                                        writtenColumns.add(Integer.valueOf(c));
                                                        nullableWritten[c] = mergeSourceTable
                                                            .columnAt(byNamePositions[c]).isNullable();
                                                    }
                                                }
                                            }
                                            for (final FrostlakeParser.AssignmentContext assign
                                                    : MergeByName.isByName(matchedClause)
                                                    ? Collections.<FrostlakeParser.AssignmentContext>emptyList()
                                                    : matchedClause.assignmentList().assignment()) {
                                                // Handle qualified identifiers (table.column) or simple identifiers
                                                final String colName = ParseTreeText.namePartText(assign.namePart());
                                                final String valueExpr = executor.getOriginalText(assign.booleanExpr());
                                                final int colIndex = targetTable.getColumnIndex(colName);
                                                // Evaluate using merged table context (as evaluateMergeCondition does)
                                                final Object newValue =
                                                    ExpressionEvaluator.parse(valueExpr)
                                                            instanceof DefaultMarkerExpression
                                                    ? executor.declaredDefaultFor(targetTable, colIndex,
                                                        fullyQualifiedTargetName)
                                                    : evaluateMergeValue(valueExpr, seenRow, sourceRow, targetTable,
                                                        mergeSourceTable, mergeTargetAlias, mergeSourceAlias);
                                                newValues.set(colIndex, jsonValues.contains(assign.booleanExpr())
                                                    ? JsonTextWrites.storedOnColumn(newValue,
                                                        executor.getFunctionRegistry(), targetTableName,
                                                        targetTable.columnsView().get(colIndex).getName())
                                                    : decfloatValues.containsKey(assign.booleanExpr())
                                                    ? DecfloatWrites.stored(newValue,
                                                        decfloatValues.get(assign.booleanExpr()))
                                                    : newValue);
                                                writtenColumns.add(Integer.valueOf(colIndex));
                                                nullableWritten[colIndex] = mergeValueNullable(
                                                    ExpressionEvaluator.parse(valueExpr), mergeSourceTable,
                                                    mergeSourceAlias);
                                                foldedWritten[colIndex] =
                                                    FoldedAggregateSources.foldsWithItsConversion(executor, valueExpr);
                                            }
                                            final Row updatedRow = new Row(newValues);
                                            executor.enforceColumnConstraintsForDml(targetTable, updatedRow, false,
                                                targetTableName, null, JsonTextWrites.keptAsWritten(targetTable,
                                                    jsonColumns(targetTable, MergeByName.isByName(matchedClause)
                                                        ? Collections.<FrostlakeParser.AssignmentContext>emptyList()
                                                        : matchedClause.assignmentList().assignment(), jsonValues),
                                                    writtenColumns), nullableWritten,
                                                foldedWritten);
                                            changed.add(targetRow);
                                            images.add(QueryMemory.charge(updatedRow, targetRow));
                                            changedAt.add(targetPositions.take(targetRow));
                                            counts[1]++;
                                            acted = true;
                                            break;
                                        } else if (matchedClause.DELETE() != null) {
                                            deleted.add(targetRow);
                                            deletedAt.add(targetPositions.take(targetRow));
                                            acted = true;
                                            break;
                                        }
                                    }
                                }
                                // The first source whose clause acts settles the row; a source no clause takes leaves
                                // it to the next one that joins it.
                                if (acted) {
                                    break;
                                }
                            }
                        }
                    }
                    if (!changed.isEmpty() || !deleted.isEmpty()) {
                        requireUnlockedOnce(lockChecked, fullyQualifiedTargetName, targetTable);
                    }
                    if (guards.holdsKeys(targetTable)) {
                        // Each key is judged over the table as the statement leaves it: the images written and the
                        // deleted rows gone.
                        guards.requireUpdate(targetTable, fullyQualifiedTargetName, without(scannedTargets, deleted),
                            changed, images);
                        guards.requireDelete(targetTable, fullyQualifiedTargetName,
                            withImages(scannedTargets, changed, images), deleted);
                    }
                    for (int i = 0; i < changed.size(); i++) {
                        final int position = changedAt.get(i).intValue();
                        final Row updatedRow = images.get(i);
                        if (executor.isDeferredApply()) {
                            final Long targetRowId = mergeTargetRowIds.get(position);
                            if (targetRowId != null) {
                                mergeWriteSet.recordUpdate(fullyQualifiedTargetName, targetRowId, updatedRow);
                            } else {
                                // Matched one of this transaction's own pending inserts.
                                mergeWriteSet.setPendingInsert(fullyQualifiedTargetName,
                                    mergeTargetPendingIdx.get(position), updatedRow);
                            }
                        } else {
                            final TableStorage written =
                                executor.getStorageEngine().getTableStorage(fullyQualifiedTargetName);
                            final Row oldRow = written.getRow(position).copy();
                            written.update(position, updatedRow);
                            if (executor.getTransactionManager().hasActiveTransaction()) {
                                executor.getTransactionManager().getCurrentTransaction().logUpdate(
                                    fullyQualifiedTargetName, position, written.getRowId(position), oldRow,
                                    updatedRow);
                            }
                            if (executor.getStreamManager() != null) {
                                executor.getStreamManager().trackUpdate(fullyQualifiedTargetName, oldRow, updatedRow,
                                    written.getRowId(position));
                            }
                        }
                    }
                    // Deleted from the last position back, so the positions before each stay where they were.
                    final List<Integer> order = new ArrayList<>();
                    for (int i = 0; i < deleted.size(); i++) {
                        order.add(Integer.valueOf(i));
                    }
                    Collections.sort(order, new Comparator<Integer>() {
                        @Override
                        public int compare(final Integer left, final Integer right) {
                            return deletedAt.get(right.intValue()).compareTo(deletedAt.get(left.intValue()));
                        }
                    });
                    for (final Integer i : order) {
                        final int position = deletedAt.get(i.intValue()).intValue();
                        final Row deletedRow = deleted.get(i.intValue());
                        if (executor.isDeferredApply()) {
                            final Long targetRowId = mergeTargetRowIds.get(position);
                            if (targetRowId != null) {
                                mergeWriteSet.recordDelete(fullyQualifiedTargetName, targetRowId);
                            } else {
                                // Deleting one of this transaction's own pending inserts: drop it from the write
                                // set (the last position first keeps the remaining pending indices valid).
                                mergeWriteSet.removePendingInsert(fullyQualifiedTargetName,
                                    mergeTargetPendingIdx.get(position));
                            }
                        } else {
                            final TableStorage written =
                                executor.getStorageEngine().getTableStorage(fullyQualifiedTargetName);
                            final long deletedId = written.getRowId(position);
                            if (executor.getTransactionManager().hasActiveTransaction()) {
                                executor.getTransactionManager().getCurrentTransaction().logDelete(
                                    fullyQualifiedTargetName, position, deletedId, written.getRow(position));
                            }
                            written.delete(position);
                            // Track stream changes
                            if (executor.getStreamManager() != null) {
                                executor.getStreamManager().trackDelete(fullyQualifiedTargetName, deletedRow, deletedId);
                            }
                        }
                    }
                    counts[2] = deleted.size();
                    return targets;
                }
            });
            // Process WHEN NOT MATCHED clauses: a source that matched no target uses the FIRST NOT MATCHED
            // clause whose condition holds (multiple conditional INSERTs are allowed — earlier ones must not
            // be dropped). Omitted columns get their DEFAULT / AUTOINCREMENT, exactly like a plain INSERT.
            plan.add(new StageOperator("WHEN NOT MATCHED[" + notMatchedClauses.size() + " clauses]") {
                @Override
                protected List<Row> apply(final List<Row> targets) {
                    // An inserted row is judged against the keys the table holds as the statement writes it, what its
                    // WHEN MATCHED clauses and the transaction changed included, as an INSERT's row is.
                    final DeferredInsertGuard insertGuard = executor.isDeferredApply() && !notMatchedClauses.isEmpty()
                        ? new DeferredInsertGuard(targetTable,
                            executor.getStorageEngine().getTableStorage(fullyQualifiedTargetName), mergeWriteSet,
                            fullyQualifiedTargetName,
                            executor.getStorageEngine().isEnforcePrimaryKey(),
                            executor.getStorageEngine().isEnforceUniqueKey())
                        : null;
                    for (int sourceIdx = 0; sourceIdx < mergeSourceRows.size(); sourceIdx++) {
                        if (matchedSourceIndices.contains(sourceIdx)) {
                            continue;
                        }
                        final Row sourceRow = mergeSourceRows.get(sourceIdx);
                        for (final FrostlakeParser.MergeClauseContext notMatchedClause : notMatchedClauses) {
                            if (notMatchedClause.booleanExpr() != null) {
                                final String additionalCondition = executor.getOriginalText(notMatchedClause.booleanExpr());
                                final Row dummyTargetRow = new Row(new ArrayList<>());
                                if (!evaluateMergeCondition(additionalCondition, dummyTargetRow, sourceRow,
                                        targetTable, mergeSourceTable, mergeTargetAlias, mergeSourceAlias, true)) {
                                    continue;   // condition failed — try the next NOT MATCHED clause
                                }
                            }
                            // First matching NOT MATCHED clause for this source wins.
                            if (notMatchedClause.INSERT() != null) {
                                List<Object> values = new ArrayList<>();
                                final Set<String> jsonInserted = new HashSet<>();
                                // Which listed values can be NULL, which a range refusal prints (see below).
                                final List<Boolean> nullableValues = new ArrayList<>();
                                if (notMatchedClause.valueTuple() != null) {
                                    final Row emptyTargetRow = new Row(new ArrayList<>());
                                    final List<FrostlakeParser.BooleanExprContext> valueExprs =
                                        notMatchedClause.valueTuple().valueList().booleanExpr();
                                    for (int v = 0; v < valueExprs.size(); v++) {
                                        // A bare DEFAULT travels as the MARKER and is substituted per target
                                        // column below, the same way INSERT … VALUES does it.
                                        final String valueText = executor.getOriginalText(valueExprs.get(v));
                                        final Expression parsedValue = ExpressionEvaluator.parse(valueText);
                                        nullableValues.add(mergeValueNullable(parsedValue, mergeSourceTable,
                                            mergeSourceAlias));
                                        try {
                                            final Object computed = parsedValue instanceof DefaultMarkerExpression
                                                ? parsedValue
                                                : evaluateMergeValue(valueText, emptyTargetRow, sourceRow,
                                                    targetTable, mergeSourceTable, mergeTargetAlias, mergeSourceAlias,
                                                    true);
                                            if (jsonValues.contains(valueExprs.get(v))) {
                                                jsonInserted.add(mergeInsertColumnName(notMatchedClause, targetTable,
                                                    v));
                                                values.add(JsonTextWrites.stored(computed,
                                                    executor.getFunctionRegistry()));
                                            } else if (decfloatValues.containsKey(valueExprs.get(v))) {
                                                values.add(DecfloatWrites.stored(computed,
                                                    decfloatValues.get(valueExprs.get(v))));
                                            } else {
                                                values.add(computed);
                                            }
                                        } catch (final RuntimeException failed) {
                                            // A VALUES item that cannot be computed is a DML failure on the
                                            // column it feeds, live-verified — the target as the MERGE wrote it. A
                                            // subquery computed ahead of the rows raises its fault as it is.
                                            throw DmlWriteTarget.isRowTimeFailure(failed)
                                                    && !SubqueryAhead.isAhead(failed)
                                                ? DmlWriteTarget.failedOnColumn(targetTableName,
                                                    mergeInsertColumnName(notMatchedClause, targetTable, v).toUpperCase(Locale.ROOT),
                                                    failed)
                                                : failed;
                                        }
                                    }
                                } else if (MergeByName.isByName(notMatchedClause)) {
                                    // In the target's column order, each from the source column of its name.
                                    for (final int position : byNamePositions) {
                                        if (position >= 0) {
                                            final Object value = sourceRow.getValue(position);
                                            DeferredFault.read(value);
                                            values.add(value);
                                            nullableValues.add(Boolean.valueOf(
                                                mergeSourceTable.columnAt(position).isNullable()));
                                        }
                                    }
                                } else {
                                    values = new ArrayList<>(sourceRow.getValues());
                                    // Writing reads every cell, so a fault a relation deferred raises here.
                                    for (final Object value : values) {
                                        DeferredFault.read(value);
                                    }
                                }
                                // Value-by-column-name (explicit list, else positional), then build the row applying
                                // DEFAULT / AUTOINCREMENT to omitted columns via the shared insertColumnValue.
                                // Keyed by each column's CANONICAL spelling, the listed name resolved through the
                                // target's own lookup: INSERT ("x", "X") fills two different columns.
                                final List<String> columnNames = new ArrayList<>();
                                if (notMatchedClause.mergeInsertColumnList() != null) {
                                    for (final FrostlakeParser.MergeInsertColumnContext mic : notMatchedClause.mergeInsertColumnList().mergeInsertColumn()) {
                                        // An optional target-alias qualifier (t.col) may precede the column; the
                                        // last identifier is the column name.
                                        final List<FrostlakeParser.IdentifierContext> parts = mic.identifier();
                                        final String listed = executor.getIdentifier(parts.get(parts.size() - 1));
                                        columnNames.add(targetTable.hasColumn(listed)
                                            ? targetTable.getColumn(listed).getName() : listed);
                                    }
                                } else {
                                    // Positionally, every column but a virtual one (see VirtualColumns).
                                    for (final TableColumn col : targetTable.getColumns()) {
                                        if (!col.isVirtual()) {
                                            columnNames.add(col.getName());
                                        }
                                    }
                                }
                                final Map<String, Object> valueMap = new HashMap<>();
                                for (int i = 0; i < columnNames.size() && i < values.size(); i++) {
                                    valueMap.put(columnNames.get(i), values.get(i));
                                }
                                final List<Object> orderedValues = new ArrayList<>();
                                for (final TableColumn col : targetTable.getColumns()) {
                                    final String key = col.getName();
                                    // A column covered by the INSERT clause keeps its explicit value — even NULL;
                                    // DEFAULT / AUTOINCREMENT apply only to columns omitted from it (Snowflake).
                                    if (valueMap.containsKey(key)
                                            && !(valueMap.get(key) instanceof DefaultMarkerExpression)) {
                                        orderedValues.add(valueMap.get(key));
                                    } else {
                                        orderedValues.add(executor.insertColumnValue(col, fullyQualifiedTargetName,
                                            null, targetTable, orderedValues));
                                    }
                                }
                                final Row newRow = QueryMemory.charge(new Row(orderedValues), sourceRow);
                                boolean[] jsonRead = null;
                                for (int c = 0; c < targetTable.columnCount(); c++) {
                                    if (jsonInserted.contains(targetTable.columnsView().get(c).getName())) {
                                        jsonRead = jsonRead != null ? jsonRead
                                            : new boolean[targetTable.columnCount()];
                                        jsonRead[c] = true;
                                    }
                                }
                                executor.enforceColumnConstraintsForDml(targetTable, newRow, false, targetTableName,
                                    null, jsonRead, mergeNullableSources(targetTable, columnNames, nullableValues));
                                guards.refuseOrphanRow(targetTable, fullyQualifiedTargetName, newRow);
                                requireUnlockedOnce(lockChecked, fullyQualifiedTargetName, targetTable);
                                if (executor.isDeferredApply()) {
                                    insertGuard.validate(newRow);
                                    mergeWriteSet.recordInsert(fullyQualifiedTargetName, newRow);
                                } else {
                                    final TableStorage written =
                                        executor.getStorageEngine().getTableStorage(fullyQualifiedTargetName);
                                    written.insert(newRow);
                                    if (executor.getTransactionManager().hasActiveTransaction()) {
                                        final int stored = written.getRowCount() - 1;
                                        executor.getTransactionManager().getCurrentTransaction().logInsert(
                                            fullyQualifiedTargetName, stored, written.getRowId(stored), newRow);
                                    }
                                    if (executor.getStreamManager() != null) {
                                        executor.getStreamManager().trackInsert(fullyQualifiedTargetName, newRow,
                                            written.getRowId(written.getRowCount() - 1));
                                    }
                                }
                                counts[0]++;
                            }
                            break;
                        }
                    }
                    return targets;
                }
            });
            executor.recordPlan(plan);
            plan.execute();
            logger.info("Executed MERGE on table: {}", targetTableName);
            executor.noteStatementTarget(fullyQualifiedTargetName, StreamVersionKind.MERGE);
            // LAST_ALTERED moves for the statement, whether or not a branch fired.
            targetTable.markDmlRan(StatementClock.commitInstant());
            return mergeCountResult(ctx, counts[0], counts[1], counts[2]);
        } catch (final Exception e) {
            // The frame that used to be appended to the message is diagnosis, not part of what Snowflake
            // reports, so it goes to the log and the failure propagates with its own message.
            logger.error("MERGE failed", e);
            throw StatementErrors.propagate(e);
        }
    }

    /**
     * The MERGE result: one count column for each KIND of action the statement WRITES, in the order inserted,
     * updated, deleted. The columns follow the WHEN clauses, not what happened: a MERGE whose only clause is a
     * WHEN MATCHED UPDATE answers {@code number of rows updated} = 0 when nothing matched, and never a column for
     * a kind of action it has no clause for.
     */
    private ResultSet mergeCountResult(final FrostlakeParser.MergeStatementContext ctx, final long inserted,
                                       final long updated, final long deleted) {
        boolean writesInsert = false;
        boolean writesUpdate = false;
        boolean writesDelete = false;
        for (final FrostlakeParser.MergeClauseContext clause : ctx.mergeClause()) {
            writesInsert |= clause.INSERT() != null;
            writesUpdate |= clause.UPDATE() != null;
            writesDelete |= clause.DELETE() != null;
        }
        final List<ResultSetColumn> columns = new ArrayList<>();
        final List<Object> values = new ArrayList<>();
        if (writesInsert) {
            columns.add(new ResultSetColumn("number of rows inserted", StatementResultWidths.DML_COUNT));
            values.add(inserted);
        }
        if (writesUpdate) {
            columns.add(new ResultSetColumn("number of rows updated", StatementResultWidths.DML_COUNT));
            values.add(updated);
        }
        if (writesDelete) {
            columns.add(new ResultSetColumn("number of rows deleted", StatementResultWidths.DML_COUNT));
            values.add(deleted);
        }
        final List<Row> rows = new ArrayList<>();
        rows.add(new Row(values));
        return new ResultSet(columns, rows).markUpdateCount(inserted + updated + deleted);
    }

    /**
     * ERROR_ON_NONDETERMINISTIC_MERGE, as reported by a live account's {@code SHOW PARAMETERS}: a
     * BOOLEAN whose default is TRUE. Setting it FALSE lets a duplicate join pick one source row.
     */
    private boolean errorOnNondeterministicMerge() {
        final SecurityManager securityManager = executor.getSecurityManager();
        final Object configured = securityManager == null ? null
            : securityManager.getSessionContext().getSessionParameter("ERROR_ON_NONDETERMINISTIC_MERGE");
        if (configured == null) {
            return true;
        }
        if (configured instanceof Boolean) {
            return ((Boolean) configured).booleanValue();
        }
        return !"FALSE".equalsIgnoreCase(String.valueOf(configured));
    }

    /**
     * The FIRST WHEN MATCHED clause whose optional {@code AND} predicate holds for this target/source pair, or null
     * where none does.
     */
    private FrostlakeParser.MergeClauseContext firstMatchedClause(
            final List<FrostlakeParser.MergeClauseContext> matchedClauses, final Row targetRow, final Row sourceRow,
            final Table targetTable, final Table sourceTable, final String targetAlias, final String sourceAlias) {
        for (final FrostlakeParser.MergeClauseContext clause : matchedClauses) {
            if (clause.booleanExpr() != null
                    && !evaluateMergeCondition(executor.getOriginalText(clause.booleanExpr()), targetRow,
                        sourceRow, targetTable, sourceTable, targetAlias, sourceAlias)) {
                continue;
            }
            return clause;
        }
        return null;
    }

    /**
     * The columns the ON condition keys the target and the source by (see QueryExecutor#dmlJoinKeyColumns), or null.
     * The names are the ones the condition reads the two relations by; a source that is the target itself keys
     * nothing.
     */
    private int[][] onKeyColumns(final String onCondition, final Table targetTable, final Table sourceTable,
                                 final String targetAlias, final String sourceAlias) {
        if (onCondition == null || sourceTable == null || sourceTable == targetTable) {
            return null;
        }
        final Map<String, Table> aliasToTable = new HashMap<>();
        aliasToTable.put(targetTable.getName().toUpperCase(Locale.ROOT), targetTable);
        aliasToTable.put(sourceTable.getName().toUpperCase(Locale.ROOT), sourceTable);
        if (targetAlias != null) {
            aliasToTable.put(targetAlias.toUpperCase(Locale.ROOT), targetTable);
        }
        if (sourceAlias != null) {
            aliasToTable.put(sourceAlias.toUpperCase(Locale.ROOT), sourceTable);
        }
        final List<Table> tables = new ArrayList<>();
        tables.add(targetTable);
        tables.add(sourceTable);
        try {
            return executor.dmlJoinKeyColumns(ExpressionEvaluator.parse(onCondition), targetTable, sourceTable,
                aliasToTable, tables);
        } catch (final RuntimeException notKeyed) {
            return null;
        }
    }

    /** Each row's values. */
    private static List<List<Object>> valuesOf(final List<Row> rows) {
        final List<List<Object>> values = new ArrayList<>(rows.size());
        for (final Row row : rows) {
            values.add(row.getValues());
        }
        return values;
    }

    /** The positions 0 to {@code size - 1}, in order. */
    private static List<Integer> everyPosition(final int size) {
        final List<Integer> every = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            every.add(Integer.valueOf(i));
        }
        return every;
    }

    private boolean evaluateMergeCondition(final String condition, final Row targetRow, final Row sourceRow,
                                          final Table targetTable, final Table sourceTable,
                                          final String targetAlias, final String sourceAlias) {
        return evaluateMergeCondition(condition, targetRow, sourceRow, targetTable, sourceTable, targetAlias,
            sourceAlias, false);
    }

    /**
     * Whether a MERGE condition holds for a target/source pair. A fault the condition raises — a cast that fails,
     * a division by zero — is the statement's, as it is a join's: the MERGE fails and writes nothing
     * (live-verified).
     *
     * @param sourceOnly whether only the source is in scope, as in a WHEN NOT MATCHED condition
     */
    private boolean evaluateMergeCondition(final String condition, final Row targetRow, final Row sourceRow,
                                          final Table targetTable, final Table sourceTable,
                                          final String targetAlias, final String sourceAlias,
                                          final boolean sourceOnly) {
        if (condition == null) {
            return false;
        }
        // The merged schema and its evaluator are per-STATEMENT facts (see MergeRowShape) — per
        // pair only the values list is refilled.
        final Object result = shapeFor(targetTable, sourceTable, targetAlias, sourceAlias, sourceOnly)
            .evaluate(condition, targetRow, sourceRow);
        if (result instanceof Boolean) {
            return ((Boolean) result).booleanValue();
        }
        if (result == null) {
            return false;
        }
        final String s = result.toString();
        return !"false".equalsIgnoreCase(s) && !"0".equals(s);
    }

    /**
     * The compile-time type match of every value a MERGE branch writes (see {@link ColumnTypeFamilies}). An
     * UPDATE SET value is judged against its column in the table's column order, an INSERT value against
     * the column it feeds, each typed with the target and the source in scope. A DEFAULT, or a value the
     * static channel cannot type, is left to the row.
     */
    private Set<ParserRuleContext> rejectMistypedBranchValues(final Table targetTable, final String targetAlias,
            final Table sourceTable, final String sourceAlias,
            final List<FrostlakeParser.MergeClauseContext> matchedClauses,
            final List<FrostlakeParser.MergeClauseContext> notMatchedClauses,
            final Map<ParserRuleContext, DataType> decfloatValues) {
        final Set<ParserRuleContext> jsonValues = new HashSet<>();
        final Map<String, Table> aliasToTable = new HashMap<>();
        final List<Table> allTables = new ArrayList<>();
        aliasToTable.put((targetAlias != null ? targetAlias : targetTable.getName()).toUpperCase(Locale.ROOT), targetTable);
        allTables.add(targetTable);
        if (sourceTable != null) {
            // A table merged into itself is still read through its source alias: MERGE INTO t USING t s … SET a = s.b
            // types s.b as t's column.
            aliasToTable.put((sourceAlias != null ? sourceAlias : sourceTable.getName()).toUpperCase(Locale.ROOT), sourceTable);
            if (sourceTable != targetTable) {
                allTables.add(sourceTable);
            }
        }
        final ExpressionEvaluator scope = new ExpressionEvaluator(targetTable, executor.getFunctionRegistry(),
            executor.getCatalog(), executor);
        scope.setMultiTableContext(aliasToTable, allTables);
        for (final FrostlakeParser.MergeClauseContext clause : matchedClauses) {
            if (clause.assignmentList() == null) {
                continue;
            }
            final Map<String, ParserRuleContext> assigned = new HashMap<>();
            for (final FrostlakeParser.AssignmentContext assign : clause.assignmentList().assignment()) {
                final String named = ParseTreeText.namePartText(assign.namePart());
                assigned.put(targetTable.hasColumn(named) ? targetTable.getColumn(named).getName() : named,
                    assign.booleanExpr());
            }
            for (final TableColumn column : targetTable.getColumns()) {
                final ParserRuleContext value = assigned.get(column.getName());
                if (value != null) {
                    requireDefaultOfNoColumns(column, value);
                    rejectMistypedValue(scope, column, value, jsonValues, decfloatValues);
                }
            }
        }
        for (final FrostlakeParser.MergeClauseContext clause : notMatchedClauses) {
            if (clause.valueTuple() == null || clause.valueTuple().valueList() == null) {
                continue;
            }
            final List<FrostlakeParser.BooleanExprContext> values = clause.valueTuple().valueList().booleanExpr();
            for (int i = 0; i < values.size(); i++) {
                final TableColumn column = targetTable.getColumn(mergeInsertColumnName(clause, targetTable, i));
                if (column != null) {
                    rejectMistypedValue(scope, column, values.get(i), jsonValues, decfloatValues);
                }
            }
        }
        return jsonValues;
    }

    /**
     * Refuses a branch that writes values a projection policy restricts (see
     * {@code QueryExecutor#rejectRestrictedAssignments}), with the target and the source in scope.
     */
    private void rejectRestrictedBranchValues(final Table targetTable, final String targetAlias,
                                              final Table sourceTable, final String sourceAlias,
                                              final List<FrostlakeParser.MergeClauseContext> matchedClauses,
                                              final List<FrostlakeParser.MergeClauseContext> notMatchedClauses) {
        final Map<String, Table> aliasToTable = new HashMap<>();
        final List<Table> allTables = new ArrayList<>();
        aliasToTable.put((targetAlias != null ? targetAlias : targetTable.getName()).toUpperCase(Locale.ROOT), targetTable);
        allTables.add(targetTable);
        if (sourceTable != null) {
            aliasToTable.put((sourceAlias != null ? sourceAlias : sourceTable.getName()).toUpperCase(Locale.ROOT), sourceTable);
            if (sourceTable != targetTable) {
                allTables.add(sourceTable);
            }
        }
        final List<ParserRuleContext> values = new ArrayList<>();
        for (final FrostlakeParser.MergeClauseContext clause : matchedClauses) {
            if (clause.assignmentList() != null) {
                for (final FrostlakeParser.AssignmentContext assign : clause.assignmentList().assignment()) {
                    values.add(assign.booleanExpr());
                }
            }
        }
        for (final FrostlakeParser.MergeClauseContext clause : notMatchedClauses) {
            if (clause.valueTuple() != null && clause.valueTuple().valueList() != null) {
                values.addAll(clause.valueTuple().valueList().booleanExpr());
            }
        }
        executor.rejectRestrictedAssignments(values, targetTable, aliasToTable, allTables);
    }

    /**
     * The columns a WHEN MATCHED UPDATE writes a text read as JSON (see JsonTextWrites), one flag per column of the
     * target; null when it writes none.
     */
    private static boolean[] jsonColumns(final Table targetTable,
                                         final List<FrostlakeParser.AssignmentContext> assignments,
                                         final Set<ParserRuleContext> jsonValues) {
        boolean[] json = null;
        for (final FrostlakeParser.AssignmentContext assign : assignments) {
            if (jsonValues.contains(assign.booleanExpr())) {
                final int index = targetTable.getColumnIndex(ParseTreeText.namePartText(assign.namePart()));
                if (index >= 0) {
                    json = json != null ? json : new boolean[targetTable.columnCount()];
                    json[index] = true;
                }
            }
        }
        return json;
    }

    /**
     * Refuse {@code SET c = DEFAULT} in a matched branch for a column whose default reads other columns, as an UPDATE
     * refuses it while the statement compiles (live-verified; see ColumnReadingDefaults). A DEFAULT in an insert
     * branch is computed over the row it inserts.
     */
    private void requireDefaultOfNoColumns(final TableColumn column, final ParserRuleContext value) {
        final Expression parsed;
        try {
            parsed = ExpressionEvaluator.parse(executor.getOriginalText(value));
        } catch (final RuntimeException unparsed) {
            return;
        }
        if (parsed instanceof DefaultMarkerExpression) {
            final List<String> read = ColumnReadingDefaults.columnsRead(column.getDefaultValue());
            if (read != null && !read.isEmpty()) {
                throw ColumnReadingDefaults.inUpdate(column.getName(), read.get(0));
            }
        }
    }

    /**
     * One branch value against its column; see {@link #rejectMistypedBranchValues}. A text read as JSON when the row
     * is written (see JsonTextWrites) is taken into {@code jsonValues} instead, and a DECFLOAT its column holds in a
     * form of its own (see DecfloatWrites) into {@code decfloatValues}, with the column's type.
     */
    private void rejectMistypedValue(final ExpressionEvaluator scope, final TableColumn column,
                                     final ParserRuleContext value, final Set<ParserRuleContext> jsonValues,
                                     final Map<ParserRuleContext, DataType> decfloatValues) {
        final Expression parsed;
        final DataType sourceType;
        try {
            parsed = ExpressionEvaluator.parse(executor.getOriginalText(value));
            if (parsed instanceof DefaultMarkerExpression) {
                return;
            }
            sourceType = scope.inferStaticType(parsed);
        } catch (final RuntimeException untyped) {
            return;
        }
        if (JsonTextWrites.readAsJson(column, parsed, sourceType, executor.getFunctionRegistry())) {
            jsonValues.add(value);
            return;
        }
        ColumnTypeFamilies.rejectMismatch(column, sourceType);
        if (DecfloatWrites.reshapes(sourceType, column.getDataType())) {
            decfloatValues.put(value, column.getDataType());
        }
    }

    /** The target column the {@code index}-th VALUES item of a MERGE's INSERT feeds, by its canonical name. */
    private String mergeInsertColumnName(final FrostlakeParser.MergeClauseContext clause,
                                         final Table targetTable, final int index) {
        if (clause.mergeInsertColumnList() != null) {
            final List<FrostlakeParser.MergeInsertColumnContext> columns =
                clause.mergeInsertColumnList().mergeInsertColumn();
            if (index < columns.size()) {
                final List<FrostlakeParser.IdentifierContext> parts = columns.get(index).identifier();
                return executor.getIdentifier(parts.get(parts.size() - 1));
            }
        }
        final List<String> written = VirtualColumns.writtenNames(targetTable);
        if (written != null) {
            return index < written.size() ? written.get(index) : "?";
        }
        return index < targetTable.columnCount()
            ? targetTable.columnsView().get(index).getName() : "?";
    }

    private Object evaluateMergeValue(final String expr, final Row targetRow, final Row sourceRow,
                                      final Table targetTable, final Table sourceTable,
                                      final String targetAlias, final String sourceAlias) {
        return evaluateMergeValue(expr, targetRow, sourceRow, targetTable, sourceTable,
            targetAlias, sourceAlias, false);
    }

    /**
     * A SET or INSERT value for a target/source pair, read through the pair's merged shape (see {@link MergeRowShape}).
     * What it raises is the statement's: a conversion's own sentence, a subquery's refusal.
     */
    private Object evaluateMergeValue(final String expr, final Row targetRow, final Row sourceRow,
                                      final Table targetTable, final Table sourceTable,
                                      final String targetAlias, final String sourceAlias,
                                      final boolean unqualifiedFromSource) {
        return shapeFor(targetTable, sourceTable, targetAlias, sourceAlias, unqualifiedFromSource)
            .evaluate(expr, targetRow, sourceRow);
    }

    /** A table's rows without those a statement deletes, by identity. */
    private static List<Row> without(final List<Row> rows, final List<Row> deleted) {
        final Set<Row> leaving = Collections.newSetFromMap(new IdentityHashMap<Row, Boolean>());
        leaving.addAll(deleted);
        final List<Row> kept = new ArrayList<>(rows.size());
        for (final Row row : rows) {
            if (!leaving.contains(row)) {
                kept.add(row);
            }
        }
        return kept;
    }

    /** A table's rows with the images a statement writes standing where the rows it changes stood, by identity. */
    private static List<Row> withImages(final List<Row> rows, final List<Row> changed, final List<Row> images) {
        final Map<Row, Row> imageOf = new IdentityHashMap<>();
        for (int i = 0; i < changed.size(); i++) {
            imageOf.put(changed.get(i), images.get(i));
        }
        final List<Row> after = new ArrayList<>(rows.size());
        for (final Row row : rows) {
            final Row image = imageOf.get(row);
            after.add(image != null ? image : row);
        }
        return after;
    }

    /**
     * A MERGE waits for another session's transaction that holds its target before its first write, whichever
     * clause writes it — an insert of a NOT MATCHED clause too; one that writes nothing takes nothing (live-verified).
     */
    private void requireUnlockedOnce(final boolean[] checked, final String fullyQualifiedName, final Table target) {
        if (!checked[0]) {
            executor.requireTableUnlocked(fullyQualifiedName, target.getName());
            checked[0] = true;
        }
    }
}
