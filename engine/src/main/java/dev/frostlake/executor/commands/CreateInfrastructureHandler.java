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

package dev.frostlake.executor.commands;

import dev.frostlake.executor.ConditionalDdlOutcome;
import dev.frostlake.executor.FileFormatClause;
import dev.frostlake.executor.FileFormatReference;
import dev.frostlake.executor.ParseTreeText;
import dev.frostlake.executor.QueryExecutor;
import dev.frostlake.executor.SqlCompilationError;
import dev.frostlake.executor.SqlIdentifiers;
import dev.frostlake.executor.StageDirectoryRefresh;
import dev.frostlake.executor.StatementClock;
import dev.frostlake.executor.StorageIntegrationReference;
import dev.frostlake.executor.WarehouseReference;
import dev.frostlake.executor.WrittenInteger;
import dev.frostlake.executor.copy.StreamingDataSource;
import dev.frostlake.executor.expressions.TaskConditionWalk;
import dev.frostlake.executor.udf.TemporaryObjectStatements;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.CreationGrants;
import dev.frostlake.metastore.FutureGrants;
import dev.frostlake.metastore.GrantNames;
import dev.frostlake.metastore.InstanceFamilies;
import dev.frostlake.metastore.NameTakenException;
import dev.frostlake.metastore.QualifiedName;
import dev.frostlake.metastore.StatementSession;
import dev.frostlake.metastore.model.ComputePool;
import dev.frostlake.metastore.model.ComputePoolState;
import dev.frostlake.metastore.model.CortexSearchService;
import dev.frostlake.metastore.model.FileFormat;
import dev.frostlake.metastore.model.Integration;
import dev.frostlake.metastore.model.Pipe;
import dev.frostlake.metastore.model.Privilege;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Sequence;
import dev.frostlake.metastore.model.Stage;
import dev.frostlake.metastore.model.StageType;
import dev.frostlake.metastore.model.Task;
import dev.frostlake.metastore.model.Warehouse;
import dev.frostlake.metastore.model.WarehouseSize;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.storage.ResultSetColumn;
import dev.frostlake.task.TaskGraphs;

import org.antlr.v4.runtime.CharStream;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.misc.Interval;
import org.antlr.v4.runtime.tree.ParseTree;
import org.antlr.v4.runtime.tree.TerminalNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Handles CREATE for infrastructure objects — TASK, PIPE, SEQUENCE, WAREHOUSE, STAGE — extracted from
 * {@link DDLCommandHandler}, which keeps the CREATE dispatch and delegates here. Shared schema/parsing
 * helpers are reached via the {@code ddl} back-reference.
 */
public class CreateInfrastructureHandler implements CommandHandler {

    private static final Logger logger = LoggerFactory.getLogger(CreateInfrastructureHandler.class);

    private final DDLCommandHandler ddl;
    private final Catalog catalog;
    private final QueryExecutor queryExecutor;

    CreateInfrastructureHandler(final DDLCommandHandler ddl, final Catalog catalog, final QueryExecutor queryExecutor) {
        this.ddl = ddl;
        this.catalog = catalog;
        this.queryExecutor = queryExecutor;
    }

    @Override
    public Catalog getCatalog() {
        return catalog;
    }

    @Override
    public QueryExecutor getQueryExecutor() {
        return queryExecutor;
    }

    public Object handleCreateTask(final FrostlakeParser.CreateStatementContext ctx, final boolean ifNotExists) {
        final String[] taskParts = queryExecutor.createdNameParts(ctx);
        final String taskQualifiedName = QualifiedName.join(taskParts);
        final String taskName = ddl.extractObjectName(taskQualifiedName);
        final boolean orReplace = ctx.or_replace() != null;
        final boolean orAlter = ctx.or_alter() != null;
        TaskBodySyntax.requireOneStatement(ctx);

        try {
            DDLCommandHandler.refuseTakenName(!orReplace && !orAlter && !ifNotExists,
                hasTaskNamed(ddl.resolveSchemaFromQualifiedName(taskQualifiedName), taskName), taskParts);
            ddl.checkCreatePrivilege(Privilege.CREATE_TASK,
                ddl.resolveSchemaFromQualifiedName(taskQualifiedName));
            final Schema schema = ddl.resolveSchemaFromQualifiedName(taskQualifiedName);
            if (orReplace || orAlter && hasTaskNamed(schema, taskName)) {
                queryExecutor.requireOwnershipToReplace("TASK", taskParts);
            }
            if (orAlter && ctx.tagList() != null) {
                InlineTags.refuseOnOrAlter(ctx.tagList(), queryExecutor);
            }
            final String sqlText = taskBodyText(ctx.taskBody());

            // The first step reads the statement alone — a property named twice, a name no task carries, a
            // value of the wrong kind, a warehouse, integration or user that does not exist — and refuses even
            // when IF NOT EXISTS finds the task already there (live-verified).
            final List<TaskPropertySetting> settings = new ArrayList<>();
            if (ctx.warehouseClause() != null) {
                settings.add(TaskProperties.warehouseSetting(ctx.warehouseClause(),
                    ddl.extractWarehouseName(ctx.warehouseClause())));
            }
            if (ctx.taskOptions() != null) {
                settings.addAll(TaskProperties.settings(ctx.taskOptions().taskOption()));
            }
            final TaskProperties properties = new TaskProperties(catalog, schema);
            properties.compile(settings);
            if (ctx.WHEN() != null && ctx.booleanExpr() != null) {
                TaskConditionWalk.require(ddl.getOriginalText(ctx.booleanExpr()));
            }
            final Task task = new Task(taskName, null, null, sqlText, null);
            // The owner is worked out here, for the checks that read it; the future grants apply only once the
            // task is added, so CREATE OR ALTER and a refused CREATE OR REPLACE leave the grants on the task that
            // stays as they were.
            final CreationGrants grantsOfNew = FutureGrants.ofNew(catalog, "TASK", schema, task.getName());
            task.setOwner(grantsOfNew.owner());
            String runAs = null;
            if (ctx.taskExecuteAs() != null) {
                runAs = TaskProperties.runAsUser(ctx.taskExecuteAs(), queryExecutor);
                properties.requireRunAsUser(task, runAs);
            }
            if (ifNotExists && hasTaskNamed(schema, taskName)) {
                ConditionalDdlOutcome.createSkipped();
                logger.debug("Task already exists (IF NOT EXISTS): {}", taskName);
                return null;
            }

            // The second step weighs the values and the graph. A task being replaced stays until the new one
            // has passed every check, so a refused statement leaves it as it was.
            task.setCreatedByUser(catalog.currentUserForStage());
            properties.apply(task, settings);
            task.setExecuteAsUser(runAs);
            if (ctx.WHEN() != null && ctx.booleanExpr() != null) {
                task.setCondition(ddl.getOriginalText(ctx.booleanExpr()));
            }
            // A COMMENT among the options wins over a standalone comment clause.
            if (task.getComment() == null) {
                final String comment = ddl.extractCommentFromList(ctx.commentClause());
                if (comment != null) {
                    task.setComment(comment);
                }
            }
            properties.requireConsistentOverlap();
            final List<FrostlakeParser.QualifiedNameContext> after = ctx.afterClause() != null
                ? ctx.afterClause().qualifiedName() : new ArrayList<FrostlakeParser.QualifiedNameContext>();
            for (final FrostlakeParser.QualifiedNameContext predecessor : after) {
                task.addPredecessor(getText(predecessor).toUpperCase(Locale.ROOT));
            }
            properties.requireScheduleFits(task);
            if (properties.finalizeGiven()) {
                properties.requireFinalizer(task);
            }
            if (orReplace && !after.isEmpty() && TaskGraphs.finalizerOf(schema, task) != null) {
                throw new RuntimeException("Cannot replace task " + schema.getDatabaseName() + "." + schema.getName()
                    + "." + task.getName() + " with a non-root task because it has a finalizer task. Please remove "
                    + "the finalizer task first.");
            }
            if (!after.isEmpty()) {
                final List<String> resolved = properties.requirePredecessors(task, after);
                task.getPredecessors().clear();
                for (final String predecessor : resolved) {
                    task.addPredecessor(QualifiedName.join(predecessor));
                }
            }
            properties.requireRootSettings(task);
            properties.requireServerlessSettings(task);
            // The graph of a root that runs is not changed: no child is added under one of its tasks, and no child
            // of it is recreated or redefined (a root that runs is weighed below, by CREATE OR ALTER).
            final List<Task> graphs = new ArrayList<>(properties.namedPredecessors(after));
            if ((orAlter || orReplace) && hasTaskNamed(schema, taskName)) {
                final Task standing = schema.getTaskExact(taskName);
                if (!TaskGraphs.isRoot(standing) || standing.isFinalizer()) {
                    graphs.add(standing);
                }
            }
            properties.requireSuspendedRoots(graphs);
            // The tags are written right after the name, before every property, and each has to exist.
            if (ctx.tagList() != null) {
                InlineTags.apply(task, ctx.tagList(), queryExecutor);
            }
            if (ctx.attachedContacts() != null) {
                AttachedContacts.apply(task, "TASK", ctx.attachedContacts(), catalog);
            }
            if (orAlter && hasTaskNamed(schema, taskName)) {
                // The task there becomes what the statement writes: a property it leaves out is unset, while its
                // state, its runs and its tags stay (live-verified, documented). A root that runs is changed only
                // while it runs alone, and is made to run after others only once suspended.
                final Task standing = schema.getTaskExact(taskName);
                if (TaskGraphs.isRoot(standing) && !standing.isFinalizer()) {
                    if (after.isEmpty()) {
                        properties.requireSuspendedGraph(standing);
                    } else {
                        properties.requireSuspendedRoots(Collections.singletonList(standing));
                    }
                }
                standing.redefineAs(task);
                ConditionalDdlOutcome.alteredInPlace();
                logger.trace("Altered task: {}", taskQualifiedName);
                return null;
            }
            if (orReplace && hasTaskNamed(schema, taskName)) {
                schema.dropTask(taskName);
            }
            schema.addTask(task);
            grantsOfNew.apply();
            logger.trace("Created task: {}", taskQualifiedName);
        } catch (final RuntimeException e) {
            ddl.handleIfNotExists(ifNotExists, e, "object", taskParts);
            logger.debug("Task already exists (IF NOT EXISTS): {}", taskName);
        }
        return null;
    }

    /**
     * The SQL a task body runs, as written: any statement — a query or DML, a CALL, an EXECUTE IMMEDIATE, a
     * scripting block, a DDL statement — kept as its own text and re-issued when the task runs.
     */
    private String taskBodyText(final FrostlakeParser.TaskBodyContext body) {
        if (body == null) {
            throw new RuntimeException("Task body is required");
        }
        return ParseTreeText.taskBodyText(body);
    }

    /** Whether the schema holds a task of exactly that name. */
    private static boolean hasTaskNamed(final Schema schema, final String name) {
        for (final Task candidate : schema.getTasks()) {
            if (candidate.getName().equals(name)) {
                return true;
            }
        }
        return false;
    }

    /** Whether the schema holds a pipe of exactly that name. */
    private static boolean hasPipeNamed(final Schema schema, final String name) {
        for (final Pipe candidate : schema.getPipes()) {
            if (candidate.getName().equals(name)) {
                return true;
            }
        }
        return false;
    }

    public Object handleCreatePipe(final FrostlakeParser.CreateStatementContext ctx, final boolean ifNotExists) {
        final String pipeQualifiedName = getText(ctx.qualifiedName());
        final Schema pipeSchema = catalog.resolveOwningSchema(pipeQualifiedName);
        final String pipeName = QualifiedName.parse(pipeQualifiedName).last();
        if (ctx.or_replace() != null) {
            queryExecutor.requireOwnershipToReplace("PIPE", qualifiedNameParts(ctx.qualifiedName()));
            ddl.checkCreatePrivilege(Privilege.CREATE_PIPE, pipeSchema);
        }
        try {
            DDLCommandHandler.refuseTakenName(ctx.or_replace() == null && !ifNotExists,
                hasPipeNamed(pipeSchema, pipeName), qualifiedNameParts(ctx.qualifiedName()));
            ddl.checkCreatePrivilege(Privilege.CREATE_PIPE, pipeSchema);
            // Extract COPY statement text
            final String copyStatement = ddl.getOriginalText(ctx.copyStatement());
            // The COPY's names resolve in the pipe's schema, as they do when the pipe loads.
            final String[] priorScope = catalog.currentSessionScope();
            catalog.beginSessionScope(pipeSchema.getDatabaseName(), pipeSchema.getName());
            final Stage pipeStage;
            final FrostlakeParser.StreamingDataSourceContext streamingSource;
            try {
                streamingSource = StreamingDataSource.of(requirePipeCopyParses(ctx.copyStatement()));
                if (streamingSource != null) {
                    StreamingDataSource.require(streamingSource);
                }
                pipeStage = validatePipeCopyBody(ctx.copyStatement());
                requirePipeCopyPrivileges(ctx.copyStatement(), pipeStage);
            } finally {
                catalog.restoreSessionScope(priorScope);
            }

            // Parse pipe options
            Boolean autoIngestWritten = null;
            boolean autoIngest = false;
            String awsSnsTopicArn = null;
            String errorIntegration = null;
            String integration = null;
            String optionComment = null;

            if (ctx.pipeOptions() != null) {
                for (final FrostlakeParser.PipeOptionContext optionCtx : ctx.pipeOptions().pipeOption()) {
                    if (optionCtx.AUTO_INGEST() != null) {
                        autoIngest = optionCtx.booleanValue().TRUE() != null;
                        autoIngestWritten = Boolean.valueOf(autoIngest);
                    } else if (optionCtx.AWS_SNS_TOPIC() != null) {
                        awsSnsTopicArn = ddl.extractStringLiteral(optionCtx.STRING_LITERAL());
                    } else if (optionCtx.ERROR_INTEGRATION() != null) {
                        errorIntegration = optionCtx.STRING_LITERAL() != null
                            ? ddl.extractStringLiteral(optionCtx.STRING_LITERAL())
                            : getText(optionCtx.identifier());
                    } else if (optionCtx.INTEGRATION() != null) {
                        integration = ddl.extractStringLiteral(optionCtx.STRING_LITERAL());
                    } else if (optionCtx.COMMENT() != null) {
                        optionComment = ddl.extractStringLiteral(optionCtx.STRING_LITERAL());
                    }
                }
            }

            // An integration the pipe names has to exist and to be a queue of the right direction.
            final IntegrationReferences references = new IntegrationReferences(catalog);
            if (errorIntegration != null) {
                references.requirePipeError(errorIntegration);
            }
            if (integration != null) {
                references.requirePipeNotification(integration, autoIngestWritten, pipeStage);
            } else if (autoIngest) {
                references.requireNotificationFor(pipeStage);
            }

            // An SNS topic feeds automatic ingestion: without AUTO_INGEST = TRUE the pipe is refused.
            if (awsSnsTopicArn != null && !autoIngest) {
                throw new RuntimeException("Pipe Notifications bind failure \"Cannot set AWS SNS topic for pipe without"
                    + " auto_ingest\"");
            }

            // Create pipe with notification channel if AWS SNS topic is provided
            final Pipe pipe;
            if (awsSnsTopicArn != null) {
                pipe = new Pipe(pipeName, copyStatement, autoIngest, awsSnsTopicArn);
                pipe.setAwsSnsTopicArn(awsSnsTopicArn);
            } else {
                pipe = new Pipe(pipeName, copyStatement, autoIngest);
            }

            if (errorIntegration != null) {
                pipe.setErrorIntegration(errorIntegration);
            }
            if (integration != null) {
                pipe.setIntegration(integration);
            }

            final String comment = optionComment != null ? optionComment
                : ddl.extractCommentFromList(ctx.commentClause());
            if (comment != null) {
                pipe.setComment(comment);
            }

            pipe.setStreaming(streamingSource != null);
            final CreationGrants grantsOfNew = FutureGrants.ofNew(catalog, "PIPE", pipeSchema, pipe.getName());
            pipe.setOwner(grantsOfNew.owner());
            if (ctx.or_replace() != null && hasPipeNamed(pipeSchema, pipeName)) {
                // The new pipe is judged whole before the old one goes.
                pipeSchema.dropPipeExact(pipeName);
            }
            pipeSchema.addPipe(pipe);
            grantsOfNew.apply();
            logger.trace("Created pipe: {}", pipeName);
        } catch (final RuntimeException e) {
            ddl.handleIfNotExists(ifNotExists, e, "object", ctx.qualifiedName());
            logger.debug("Pipe already exists (IF NOT EXISTS): {}", pipeName);
        }
        return null;
    }

    /**
     * The compile-time checks a real account runs over a pipe's COPY body at CREATE: the target
     * table must exist (its own sentence, without the usual "or not authorized"), the stage must
     * exist, a user stage is refused outright, and the pipe-incompatible copy options
     * (VALIDATION_MODE, FILES) are refused by name. Deeper option-VALUE validation (bad ON_ERROR
     * values, unknown format options) belongs to the engine-wide option-value surface and is not
     * pipe-specific.
     */
    /**
     * A pipe's COPY read as the COPY statement it is, at its own place in the statement: the body is kept as text
     * where the pipe is parsed, and a fault in it refuses the pipe as it refuses the COPY on its own, {@code CREATE
     * PIPE pp AS COPY INTO ct FROM @cs FILE_FORMAT = (, TYPE = CSV)} at the comma and then at the list's closing
     * parenthesis (live-verified). The text before the COPY is read as blanks, its line breaks kept, so each place
     * the parse names is the statement's own.
     *
     * @return the COPY as parsed, or null when the body holds none
     */
    private FrostlakeParser.CopyIntoStatementContext requirePipeCopyParses(
            final FrostlakeParser.CopyStatementContext copyCtx) {
        if (copyCtx == null || copyCtx.getStart() == null || copyCtx.getStop() == null) {
            return null;
        }
        final CharStream source = copyCtx.getStart().getInputStream();
        final int start = copyCtx.getStart().getStartIndex();
        final int stop = copyCtx.getStop().getStopIndex();
        if (source == null || start < 0 || stop < start) {
            return null;
        }
        final StringBuilder placed = new StringBuilder(stop + 1);
        final String before = start == 0 ? "" : source.getText(Interval.of(0, start - 1));
        for (int i = 0; i < before.length(); i++) {
            final char written = before.charAt(i);
            placed.append(written == '\n' || written == '\r' ? written : ' ');
        }
        placed.append(source.getText(Interval.of(start, stop)));
        return StreamingDataSource.loadIn(QueryExecutor.parsed(placed.toString()));
    }

    private Stage validatePipeCopyBody(final FrostlakeParser.CopyStatementContext copyCtx) {
        if (copyCtx == null) {
            return null;
        }
        requirePipeTargetTableExists(copyCtx);
        final Stage stage = requirePipeStageExists(copyCtx);
        refusePipeOnlyCopyOptions(copyCtx);
        return stage;
    }

    /** COPY INTO's target must exist when the PIPE is created, live-verified wording. */
    private void requirePipeTargetTableExists(final FrostlakeParser.CopyStatementContext copyCtx) {
        final List<String> parts = pipeTargetParts(copyCtx);
        if (parts.isEmpty()) {
            return;
        }
        final String written = String.join(".", parts);
        final Schema container = ddl.resolveSchemaFromQualifiedName(QualifiedName.join(parts.toArray(new String[0])));
        // Named exactly: a quoted name in another case is another table, which is not there.
        if (container.tableExact(parts.get(parts.size() - 1)) == null) {
            throw new RuntimeException(SqlCompilationError.of(
                "Table '" + written + "' does not exist"));
        }
        ColumnChecks.refuseLoadInto(container.tableExact(parts.get(parts.size() - 1)), "CREATE PIPE");
    }

    /** The canonical parts of the table a pipe's COPY loads, as the COPY names it; empty when it names none. */
    private static List<String> pipeTargetParts(final FrostlakeParser.CopyStatementContext copyCtx) {
        final List<String> parts = new ArrayList<>();
        final FrostlakeParser.QualifiedNameContext target = copyCtx.qualifiedName();
        if (target == null) {
            return parts;
        }
        parts.add(ParseTreeText.namePartText(target.nameStartPart()));
        for (final FrostlakeParser.NamePartContext part : target.namePart()) {
            parts.add(ParseTreeText.namePartText(part));
        }
        return parts;
    }

    /**
     * What a pipe's COPY asks of the role creating the pipe, as Snowflake's CREATE PIPE page lists it: READ on an
     * internal stage the COPY reads, USAGE on an external one, and SELECT and INSERT on the table it loads. The pipe
     * loads with its owner's rights later, so they are asked of the creator now.
     */
    private void requirePipeCopyPrivileges(final FrostlakeParser.CopyStatementContext copyCtx, final Stage stage) {
        if (copyCtx == null || queryExecutor.getSecurityManager() == null) {
            return;
        }
        if (stage != null) {
            final List<String> stageParts = pipeStageParts(copyCtx);
            queryExecutor.requirePrivilege(stage.getUrl() != null ? Privilege.USAGE : Privilege.READ, "STAGE",
                stageParts.toArray(new String[0]), null);
        }
        final List<String> target = pipeTargetParts(copyCtx);
        if (!target.isEmpty()) {
            queryExecutor.requireOnRelation(Privilege.INSERT, String.join(".", target));
            queryExecutor.requireOnRelation(Privilege.SELECT, String.join(".", target));
        }
    }

    /** VALIDATION_MODE and FILES are not valid inside a pipe's COPY, live-verified single line. */
    private void refusePipeOnlyCopyOptions(final FrostlakeParser.CopyStatementContext copyCtx) {
        if (copyCtx.copyRestOfStatement() == null || copyCtx.copyRestOfStatement().children == null) {
            return;
        }
        for (final ParseTree child : copyCtx.copyRestOfStatement().children) {
            if (!(child instanceof TerminalNode)) {
                continue;
            }
            final int type = ((TerminalNode) child).getSymbol().getType();
            if (type == FrostlakeParser.VALIDATION_MODE || type == FrostlakeParser.FILES) {
                throw new RuntimeException(SqlCompilationError.PREFIX + " Invalid copy option '"
                    + child.getText().toUpperCase(Locale.ROOT) + "' in pipe definition.");
            }
        }
    }

    /**
     * A pipe's COPY must read from a stage that exists — a missing one refuses at CREATE with the
     * stage's own does-not-exist shape, live-verified. The pipe body is parsed loosely
     * ({@code copyRestOfStatement} keeps raw tokens), so the named-stage reference is read off the
     * token stream: the first {@code @} followed by an identifier chain. A user stage ({@code @~})
     * is refused outright; a table stage ({@code @%t}) resolves implicitly and is not checked.
     *
     * @return the named stage, or null when the pipe reads a table's own
     */
    private Stage requirePipeStageExists(final FrostlakeParser.CopyStatementContext copyCtx) {
        final List<String> parts = pipeStageParts(copyCtx);
        if (parts.isEmpty()) {
            return null;
        }
        return ddl.resolveSchemaFromQualifiedName(QualifiedName.join(parts.toArray(new String[0])))
            .getStageExact(parts.get(parts.size() - 1));
    }

    /**
     * The canonical parts of the named stage a pipe's COPY reads, read off the body's tokens as
     * {@link #requirePipeStageExists} describes; empty for a table's stage or a body naming none. A user stage is
     * refused.
     */
    private static List<String> pipeStageParts(final FrostlakeParser.CopyStatementContext copyCtx) {
        final List<String> parts = new ArrayList<>();
        if (copyCtx == null || copyCtx.copyRestOfStatement() == null
                || copyCtx.copyRestOfStatement().children == null) {
            return parts;
        }
        boolean inStageName = false;
        boolean expectPart = false;
        for (final ParseTree child : copyCtx.copyRestOfStatement().children) {
            if (!(child instanceof TerminalNode)) {
                continue;
            }
            final int type = ((TerminalNode) child).getSymbol().getType();
            final String text = child.getText();
            if (!inStageName) {
                if (type == FrostlakeParser.AT) {
                    inStageName = true;
                    expectPart = true;
                }
                continue;
            }
            if (type == FrostlakeParser.TILDE) {
                throw new RuntimeException(SqlCompilationError.PREFIX
                    + " Stage: '~' cannot be a user stage in the pipe definition.");
            }
            if (type == FrostlakeParser.PERCENT) {
                return new ArrayList<>();
            }
            if (expectPart && (type == FrostlakeParser.IDENTIFIER
                    || type == FrostlakeParser.QUOTED_IDENTIFIER
                    || text.matches("[A-Za-z_][A-Za-z0-9_$]*"))) {
                parts.add(SqlIdentifiers.canonicalText(text));
                expectPart = false;
                continue;
            }
            if (!expectPart && type == FrostlakeParser.DOT) {
                expectPart = true;
                continue;
            }
            break;
        }
        return parts;
    }

    public Object handleCreateSequence(final FrostlakeParser.CreateStatementContext ctx, final boolean ifNotExists) {
        CreatedObjectProperties.requireSequenceProperties(ctx);
        final String[] sequenceParts = queryExecutor.createdNameParts(ctx);
        final String sequenceQualifiedName = QualifiedName.join(sequenceParts);
        final String sequenceName = ddl.extractObjectName(sequenceQualifiedName);
        // A clone continues from where its source stands: the same next value, step, ordering and comment.
        final Sequence cloneSource = ctx.CLONE() == null ? null
            : ddl.resolveSchemaFromQualifiedName(queryExecutor.copySourceName(ctx))
                .getSequence(ddl.extractObjectName(queryExecutor.copySourceName(ctx)));
        final Schema sequenceSchema = ddl.resolveSchemaFromQualifiedName(sequenceQualifiedName);
        if (ctx.or_replace() != null) {
            queryExecutor.requireOwnershipToReplace("SEQUENCE", sequenceParts);
        }
        // A plain CREATE of a name a sequence already holds is refused for the name ahead of the privilege
        // (live-verified).
        if (ctx.or_replace() != null || ifNotExists || !sequenceSchema.hasSequenceExact(sequenceName)) {
            ddl.checkCreatePrivilege(Privilege.CREATE_SEQUENCE, sequenceSchema);
        }
        try {
            long startValue = 1;
            long increment = 1;
            boolean order = false; // Default is NOORDER

            if (ctx.sequenceOptions() != null) {
                // A bound given twice was refused with the statement's other repeats (see WrittenPropertyRepeats).
                for (final FrostlakeParser.SequenceOptionContext optionCtx : ctx.sequenceOptions().sequenceOption()) {
                    if (optionCtx.START() != null) {
                        startValue = WrittenInteger.longOfProperty((optionCtx.MINUS() != null ? "-" : "")
                            + optionCtx.INTEGER_LITERAL().getText(), "SEQUENCE_START");
                    } else if (optionCtx.INCREMENT() != null) {
                        increment = WrittenInteger.longOfProperty((optionCtx.MINUS() != null ? "-" : "")
                            + optionCtx.INTEGER_LITERAL().getText(), "SEQUENCE_INCREMENT");
                        // A zero step refuses with the single-quoted property shape; negatives run.
                        if (increment == 0L) {
                            throw new RuntimeException(SqlCompilationError.invalidValueForProperty(
                                "0", "SEQUENCE_INCREMENT"));
                        }
                    } else if (optionCtx.ORDER() != null) {
                        order = true;
                    } else if (optionCtx.NOORDER() != null) {
                        order = false;
                    }
                }
            }

            String comment = ddl.extractCommentFromList(ctx.commentClause());
            if (comment == null && ctx.sequenceOptions() != null) {
                // COMMENT may sit inline among the options (CREATE SEQUENCE s START=5 COMMENT 'x' INCREMENT=10).
                for (final FrostlakeParser.SequenceOptionContext optionCtx : ctx.sequenceOptions().sequenceOption()) {
                    if (optionCtx.commentClause() != null) {
                        comment = ddl.extractComment(optionCtx.commentClause());
                    } else if (CreatedObjectProperties.commentList(optionCtx)) {
                        // A list of properties is taken, the comment holding the parser's word for it.
                        comment = ListValues.PROPERTY_LIST;
                    }
                }
            }
            final Sequence sequence = cloneSource != null
                ? new Sequence(sequenceName, cloneSource.peekNextValue(), cloneSource.getIncrement(),
                    cloneSource.isOrder(), cloneSource.getComment())
                : new Sequence(sequenceName, startValue, increment, order, comment);

            final Schema schema = sequenceSchema;
            schema.requireCreatable(Privilege.CREATE_SEQUENCE);
            final CreationGrants grantsOfNew = FutureGrants.ofNew(catalog, "SEQUENCE", schema,
                sequence.getName());
            sequence.setOwner(grantsOfNew.owner());
            if (ctx.or_replace() != null && schema.hasSequenceExact(sequenceName)) {
                // The new sequence is judged whole before the old one goes. A sequence whose name differs only in case
                // is another sequence, which OR REPLACE leaves alone.
                schema.dropSequenceExact(sequenceName);
            }
            schema.addSequence(sequence);
            grantsOfNew.apply();
            logger.trace("Created sequence: {} with START={}, INCREMENT={}", sequenceQualifiedName, startValue, increment);
        } catch (final RuntimeException e) {
            ddl.handleIfNotExists(ifNotExists, e, "object", sequenceParts);
            logger.debug("Sequence already exists (IF NOT EXISTS): {}", sequenceName);
        }
        return null;
    }

    /**
     * CREATE COMPUTE POOL. The name must be upper case; MIN_NODES, MAX_NODES and INSTANCE_FAMILY
     * are required and reported missing in that order; MIN_NODES is at least 1 and no greater than
     * MAX_NODES; INSTANCE_FAMILY must name a family from the account catalog. Every rejection uses
     * a real account's wording.
     */
    public Object handleCreateComputePool(final FrostlakeParser.CreateStatementContext ctx,
            final boolean ifNotExists) {
        final String poolName = getText(ctx.identifier(0));
        if (!poolName.equals(poolName.toUpperCase(Locale.ROOT))) {
            throw new RuntimeException(
                "Invalid compute pool name: '" + poolName + "'. Name must be uppercase.");
        }
        if (ifNotExists && catalog.hasComputePoolExact(poolName)) {
            ConditionalDdlOutcome.createSkipped();
            logger.debug("Compute pool already exists (IF NOT EXISTS): {}", poolName);
            return null;
        }
        AccountPrivileges.requireOnAccount(queryExecutor, catalog, Privilege.CREATE_COMPUTE_POOL);
        final ComputePool pool = new ComputePool(poolName);
        Integer minNodes = null;
        Integer maxNodes = null;
        String instanceFamily = null;
        for (final FrostlakeParser.ComputePoolOptionContext option : ctx.computePoolOption()) {
            if (option.MIN_NODES() != null) {
                minNodes = WrittenInteger.ofParameter(option.INTEGER_LITERAL().getText(), "MIN_NODES");
            } else if (option.MAX_NODES() != null) {
                maxNodes = WrittenInteger.ofParameter(option.INTEGER_LITERAL().getText(), "MAX_NODES");
            } else if (option.INSTANCE_FAMILY() != null) {
                instanceFamily = getText(option.identifier()).toUpperCase(Locale.ROOT);
            } else if (option.AUTO_RESUME() != null) {
                pool.setAutoResume("TRUE".equalsIgnoreCase(option.booleanValue().getText()));
            } else if (option.INITIALLY_SUSPENDED() != null) {
                if ("TRUE".equalsIgnoreCase(option.booleanValue().getText())) {
                    pool.setState(ComputePoolState.SUSPENDED);
                }
            } else if (option.AUTO_SUSPEND_SECS() != null) {
                pool.setAutoSuspendSecs(WrittenInteger.ofParameter(option.INTEGER_LITERAL().getText(), "AUTO_SUSPEND_SECS"));
            } else if (option.COMMENT() != null) {
                pool.setComment(ddl.extractStringLiteral(option.STRING_LITERAL()));
            } else if (option.PLACEMENT_GROUP() != null) {
                // Placement groups are a region registry this engine has none of, so the lookup
                // fails exactly as a real account's does.
                final String group = ddl.extractStringLiteral(option.STRING_LITERAL());
                throw new RuntimeException("Invalid value '" + group + "' for property"
                    + " 'PLACEMENT_GROUP':\nPlacement group '" + group
                    + "' does not exist in this region.");
            } else if (option.BACKUP_INSTANCE_FAMILIES() != null) {
                final List<String> families = new ArrayList<>();
                for (final TerminalNode family : option.stringLiteralList().STRING_LITERAL()) {
                    families.add(ddl.extractStringLiteral(family));
                }
                pool.setBackupInstanceFamilies(families);
            }
        }
        final List<String> missing = new ArrayList<>();
        if (minNodes == null) {
            missing.add("MIN_NODES");
        }
        if (maxNodes == null) {
            missing.add("MAX_NODES");
        }
        if (instanceFamily == null) {
            missing.add("INSTANCE_FAMILY");
        }
        if (!missing.isEmpty()) {
            throw new RuntimeException(SqlCompilationError.of("Missing option(s): " + missing));
        }
        if (minNodes.intValue() < 1) {
            throw new RuntimeException(SqlCompilationError.of(
                "invalid value '" + minNodes + "' for property 'MIN_NODES'"));
        }
        if (minNodes.intValue() > maxNodes.intValue()) {
            throw new RuntimeException(SqlCompilationError.of(
                "invalid property combination 'MIN_NODES'='" + minNodes
                + "' and 'MAX_NODES'='" + maxNodes + "'"));
        }
        if (!InstanceFamilies.isValid(instanceFamily)) {
            throw new RuntimeException("Invalid instance family " + instanceFamily
                + ". Please refer to Snowflake documentation for supported instance families.");
        }
        // Backup families obey the same rules at CREATE as at ALTER: each must be in the catalog
        // and none may match the primary.
        for (final String backup : pool.getBackupInstanceFamilies()) {
            if (!InstanceFamilies.isValid(backup)) {
                throw new RuntimeException("Invalid instance family " + backup
                    + ". Please refer to Snowflake documentation for supported instance families.");
            }
            if (backup.equalsIgnoreCase(instanceFamily)) {
                throw new RuntimeException("Invalid BACKUP_INSTANCE_FAMILIES for compute pool:"
                    + " BACKUP_INSTANCE_FAMILIES contains '" + backup
                    + "' which matches the primary INSTANCE_FAMILY. Each backup must be different"
                    + " from the primary.");
            }
        }
        pool.setMinNodes(minNodes.intValue());
        pool.setMaxNodes(maxNodes.intValue());
        pool.setInstanceFamily(instanceFamily);
        if (ctx.FOR() != null && ctx.APPLICATION() != null) {
            pool.setApplication(getText(ctx.identifier(1)));
        }
        if (ctx.tagList() != null) {
            InlineTags.apply(pool, ctx.tagList(), queryExecutor);
        }
        catalog.createComputePool(pool);
        // What was granted on a dropped pool of the name is not granted on this one.
        GrantNames.created(catalog, "COMPUTE_POOL", pool.getName());
        logger.trace("Created compute pool: {}", poolName);
        return null;
    }

    /**
     * What a warehouse's type implies at creation: a Snowpark-optimized warehouse is MEDIUM unless the statement
     * sizes it or gives it a 1X memory constraint, and an adaptive warehouse takes no INITIALLY_SUSPENDED.
     */
    private static void applyWarehouseTypeDefaults(final Warehouse warehouse,
                                                   final FrostlakeParser.WarehousePropertiesContext properties) {
        boolean sized = false;
        for (final FrostlakeParser.WarehousePropertyContext property : properties.warehouseProperty()) {
            if (property.WAREHOUSE_SIZE() != null) {
                sized = true;
            }
            if (property.INITIALLY_SUSPENDED() != null && "ADAPTIVE".equals(warehouse.getWarehouseType())) {
                throw new RuntimeException(SqlCompilationError.of(
                    "invalid property 'INITIALLY_SUSPENDED' for 'WAREHOUSE'"));
            }
        }
        // The 16X default constraint needs a MEDIUM warehouse; a 1X one stays X-Small.
        if (!sized && "SNOWPARK-OPTIMIZED".equals(warehouse.getWarehouseType())
                && !warehouse.getResourceConstraint().startsWith("MEMORY_1X")) {
            warehouse.setSize(WarehouseSize.MEDIUM);
        }
    }

    /**
     * What CREATE INTERACTIVE WAREHOUSE writes after the name: the properties before and after the tags, each given
     * once, the tags, and the tables to attach, which must all be there.
     */
    private void applyInteractiveWarehouseClauses(final FrostlakeParser.CreateStatementContext ctx,
                                                  final Warehouse warehouse) {
        final List<FrostlakeParser.WarehousePropertyContext> properties = new ArrayList<>();
        if (ctx.warehouseProperties() != null) {
            properties.addAll(ctx.warehouseProperties().warehouseProperty());
        }
        properties.addAll(ctx.warehouseProperty());
        final List<String> names = new ArrayList<>();
        for (final FrostlakeParser.WarehousePropertyContext property : properties) {
            names.add(InteractiveWarehouses.nameOf(property));
        }
        PropertyDuplicates.reject(names);
        ddl.applyCreatedWarehouseProperties(warehouse, properties);
        if (ctx.tagList() != null) {
            InlineTags.apply(warehouse, ctx.tagList(), queryExecutor);
        }
        if (ctx.warehouseTableList() != null) {
            InteractiveWarehouses.changeTables(warehouse, ctx.warehouseTableList(), true, queryExecutor);
        }
    }

    public Object handleCreateWarehouse(final FrostlakeParser.CreateStatementContext ctx, final boolean ifNotExists) {
        final String warehouseName = getText(ctx.identifier(0));
        AccountPrivileges.requireOnAccount(queryExecutor, catalog, Privilege.CREATE_WAREHOUSE);
        if (ctx.or_replace() != null && catalog.hasWarehouseExact(warehouseName)) {
            // Replacing a warehouse needs OWNERSHIP of it, as dropping it does.
            queryExecutor.requireWarehousePrivilege(null, catalog.getWarehouseExact(warehouseName));
        }
        try {
            WarehouseSize size = WarehouseSize.X_SMALL;
            if (ctx.warehouseProperties() != null && ctx.INTERACTIVE() == null) {
                size = ddl.parseWarehouseSize(ctx.warehouseProperties());
            }

            if (ctx.or_replace() == null) {
                catalog.requireWarehouseNameFree(warehouseName);
            }
            // A refused property leaves no warehouse behind, and the one to replace as it was.
            final Warehouse warehouse = new Warehouse(warehouseName, size);
            if (ctx.INTERACTIVE() != null) {
                warehouse.makeInteractive();
                applyInteractiveWarehouseClauses(ctx, warehouse);
            } else if (ctx.warehouseProperties() != null) {
                ddl.applyWarehouseProperties(warehouse, ctx.warehouseProperties());
                applyWarehouseTypeDefaults(warehouse, ctx.warehouseProperties());
            }

            final String comment = ddl.extractCommentFromList(ctx.commentClause());
            if (comment != null) {
                warehouse.setComment(comment);
            }
            if (ctx.or_replace() != null) {
                try { catalog.dropWarehouseExact(warehouseName); } catch (final RuntimeException ignored) {}
            }
            catalog.addWarehouse(warehouse);
            // What was granted on a dropped warehouse of the name is not granted on this one.
            GrantNames.created(catalog, "WAREHOUSE", warehouse.getName());
            // A new warehouse becomes the session's current warehouse.
            catalog.useWarehouse(warehouseName);

            logger.trace("Created warehouse: {}", warehouseName);
        } catch (final RuntimeException e) {
            ddl.handleIfNotExists(ifNotExists, e, "object");
            // The warehouse that was already there becomes the session's current one all the same (live-verified).
            catalog.useWarehouse(warehouseName);
            logger.debug("Warehouse already exists (IF NOT EXISTS): {}", warehouseName);
        }
        return null;
    }

    /**
     * The CREATE STAGE option vocabulary a real account accepts — anything else refuses with the
     * invalid-property shape. The cloud-side names are accepted and inert (the engine cannot reach
     * a real bucket); unmeasured names are deliberately NOT refused here.
     */
    private static final Set<String> STAGE_OPTION_NAMES = Set.of(
        "CREDENTIALS", "STORAGE_INTEGRATION", "DIRECTORY", "COPY_OPTIONS",
        "AWS_ROLE", "AWS_EXTERNAL_ID", "SNOWFLAKE_IAM_USER", "ENCRYPTION", StageEndpoint.PROPERTY);

    /** The switch for private connectivity to an external stage's storage, TRUE or FALSE. */
    static final String PRIVATE_LINK = "USE_PRIVATELINK_ENDPOINT";

    /**
     * USE_PRIVATELINK_ENDPOINT's value: TRUE or FALSE written bare; any other value is refused as written, a list as
     * no value at all (live-verified).
     *
     * @param list  the list written for it, or null
     * @param value the value written for it, or null
     * @return the switch
     */
    static boolean privateLinkValue(final FrostlakeParser.ParenOptionListContext list,
                                    final FrostlakeParser.CopyOptionValueContext value) {
        if (value != null && value.booleanValue() != null) {
            return value.booleanValue().TRUE() != null;
        }
        if (value == null) {
            throw new RuntimeException("Invalid value specified for property '" + PRIVATE_LINK + "'");
        }
        throw new RuntimeException(SqlCompilationError.invalidValueForParameter(
            ParseTreeText.getOriginalText(value), PRIVATE_LINK));
    }

    /** Whether a word names a stage property a CREATE STAGE or an ALTER STAGE … SET takes by a plain name. */
    static boolean isStageOption(final String name) {
        return STAGE_OPTION_NAMES.contains(name);
    }

    /**
     * The CREATE privilege a new object of a schema asks, unless the statement makes a temporary one, which needs
     * no privilege on the schema it is named in (live-verified); nothing is created in INFORMATION_SCHEMA either way.
     */
    private void requireCreateUnlessTemporary(final FrostlakeParser.CreateStatementContext ctx,
                                              final Privilege createPrivilege, final String qualifiedName) {
        final Schema schema = ddl.resolveSchemaFromQualifiedName(qualifiedName);
        if (TemporaryObjectStatements.isTemporary(ctx)) {
            schema.requireCreatable(createPrivilege);
        } else {
            ddl.checkCreatePrivilege(createPrivilege, schema);
        }
    }

    /**
     * CREATE [OR REPLACE] GIT REPOSITORY: ORIGIN and API_INTEGRATION are required, each missing one named (live's
     * {@code Missing option(s): [ORIGIN]}), then the API integration is judged ({@link ExternalFunctions}). A
     * repository whose integration passes is refused all the same: it would be cloned from its ORIGIN, which this
     * engine does not reach.
     *
     * @param ctx the statement
     * @return null, as every CREATE handler answers
     */
    public Object handleCreateGitRepository(final FrostlakeParser.CreateStatementContext ctx) {
        final String repositoryName = queryExecutor.createdObjectName(ctx);
        ddl.resolveSchemaFromQualifiedName(repositoryName);
        boolean origin = false;
        FrostlakeParser.QualifiedNameContext integration = null;
        for (final FrostlakeParser.GitRepositoryOptionContext option : ctx.gitRepositoryOption()) {
            if (option.optionName == null) {
                continue;
            }
            final String name = SqlIdentifiers.canonical(option.optionName);
            if ("ORIGIN".equals(name) && option.STRING_LITERAL() != null) {
                origin = true;
            } else if ("API_INTEGRATION".equals(name) && option.qualifiedName() != null) {
                integration = option.qualifiedName();
            } else if (!"GIT_CREDENTIALS".equals(name) || option.qualifiedName() == null) {
                throw ExternalFunctions.unknownOption(option.optionName.getStart());
            }
        }
        final List<String> missing = new ArrayList<>();
        if (!origin) {
            missing.add("ORIGIN");
        }
        if (integration == null) {
            missing.add("API_INTEGRATION");
        }
        if (!missing.isEmpty()) {
            throw new RuntimeException(SqlCompilationError.of("Missing option(s): " + missing));
        }
        ExternalFunctions.requireGitIntegration(catalog, integration);
        throw new RuntimeException(SqlCompilationError.of("Git repository "
            + SqlIdentifiers.spellCanonical(ddl.extractObjectName(repositoryName))
            + " cannot be created: its ORIGIN is not reached from this engine."));
    }

    /**
     * The CREDENTIALS are judged before the stage's name is, once the statement's FILE_FORMAT, DIRECTORY and
     * ENCRYPTION lists are judged by their own shape (see StageCredentials).
     */
    private void requireWellFormedCredentials(final FrostlakeParser.StagePropertiesContext properties) {
        if (properties == null) {
            return;
        }
        StageValueShapes.require(properties.stageOption());
        String url = properties.URL() != null && properties.STRING_LITERAL() != null
            ? ddl.extractStringLiteral(properties.STRING_LITERAL()) : null;
        final List<ParserRuleContext> credentials = new ArrayList<>();
        for (final FrostlakeParser.StageOptionContext option : properties.stageOption()) {
            if (option.identifier() == null || option.identifier().getText().startsWith("\"")) {
                continue;
            }
            if (StageCredentials.names(option.identifier())) {
                credentials.add(option.parenOptionList() != null ? option.parenOptionList()
                    : option.copyOptionValue());
            } else if ("URL".equalsIgnoreCase(option.identifier().getText()) && option.copyOptionValue() != null
                    && option.copyOptionValue().STRING_LITERAL() != null) {
                url = ddl.extractStringLiteral(option.copyOptionValue().STRING_LITERAL());
            }
        }
        final RuntimeException refusal = StageCredentials.refusal(credentials, CloudStageUrls.withoutLeadingBlanks(url));
        if (refusal == null) {
            return;
        }
        for (final FrostlakeParser.StageOptionContext option : properties.stageOption()) {
            if (option.parenOptionList() != null && option.FILE_FORMAT() != null) {
                FileFormatClause.read(option.parenOptionList(), new FileFormat("WRITTEN", "CSV"), true);
            } else if (option.ENCRYPTION() != null) {
                StageEncryption.judge(option.constantList() != null ? ListValues.CONSTANT_LIST
                    : option.booleanValue() == null ? null
                    : option.booleanValue().getText().toUpperCase(Locale.ROOT), option.parenOptionList(), null,
                    false, true);
            } else if (option.parenOptionList() != null && option.identifier() != null
                    && "DIRECTORY".equalsIgnoreCase(option.identifier().getText())) {
                StageDirectoryOptions.read(option.parenOptionList(), true);
            }
        }
        throw refusal;
    }

    public Object handleCreateStage(final FrostlakeParser.CreateStatementContext ctx, final boolean ifNotExists) {
        final String[] stageParts = queryExecutor.createdNameParts(ctx);
        final String stageName = QualifiedName.join(stageParts);
        if (ctx.or_replace() != null) {
            queryExecutor.requireOwnershipToReplace("STAGE", stageParts);
            // Asked before the stage a replacement drops is gone.
            requireCreateUnlessTemporary(ctx, Privilege.CREATE_STAGE, stageName);
        }
        requireWellFormedCredentials(ctx.stageProperties());
        final boolean orAlter = ctx.or_alter() != null;
        if (orAlter && ctx.tagList() != null) {
            // A CREATE OR ALTER sets no tags: each one it names must exist, and then the clause is refused.
            InlineTags.requireApplicable(ctx.tagList(), queryExecutor);
            InlineTags.refuseOnOrAlter(ctx.tagList(), queryExecutor);
        }
        try {
            DDLCommandHandler.refuseTakenName(ctx.or_replace() == null && ctx.or_alter() == null && !ifNotExists
                    && !TemporaryObjectStatements.isTemporary(ctx),
                ddl.resolveSchemaFromQualifiedName(stageName).hasStageExact(ddl.extractObjectName(stageName)),
                stageParts);
            // The tags are judged once the name is, IF NOT EXISTS over a stage there judging them too (live-verified).
            if (ctx.tagList() != null) {
                InlineTags.requireApplicable(ctx.tagList(), queryExecutor);
                InlineTags.requireOneValueEach(ctx.tagList(), queryExecutor);
            }
            requireCreateUnlessTemporary(ctx, Privilege.CREATE_STAGE, stageName);
            // A URL-less CREATE STAGE makes an internal named stage (Snowflake's default when URL is omitted);
            // a URL (except file://) denotes an external stage.
            final boolean hasProps = ctx.stageProperties() != null;
            // The stage stands on its location without the blanks written ahead of it, and tells it as written.
            String writtenUrl = hasProps && ctx.stageProperties().URL() != null
                ? ddl.extractStringLiteral(ctx.stageProperties().STRING_LITERAL()) : null;
            String fileFormat = "CSV";
            boolean encryptionGiven = false;
            FrostlakeParser.ParenOptionListContext encryptionGroup = null;
            String encryptionWritten = null;
            String comment = null;
            boolean sawFileFormat = false;
            boolean sawCloudAccessOption = false;
            Integration storageIntegration = null;
            String endpoint = null;
            boolean credentials = false;
            String awsKeyId = null;
            StageDirectoryOptions directory = null;
            Boolean privateLink = null;
            final Map<String, String> formatOptions = new LinkedHashMap<>();
            final Map<String, String> copyOptions = new LinkedHashMap<>();

            if (hasProps) {
                for (final FrostlakeParser.StageOptionContext option : ctx.stageProperties().stageOption()) {
                    if (option.FILE_FORMAT() != null) {
                        // A SECOND FILE_FORMAT group conflicts on its parameters, live-verified
                        // (single-line refusal naming the parameter).
                        if (sawFileFormat) {
                            throw new RuntimeException(SqlCompilationError.PREFIX
                                + " conflicting values file format parameter 'TYPE'");
                        }
                        sawFileFormat = true;
                        // FILE_FORMAT = 'name' | db.schema.name | (TYPE=X ... | FORMAT_NAME=...)
                        if (option.constantList() != null) {
                            // A list of constants names a format by the parser's word for it (live-verified).
                            throw new RuntimeException(SqlCompilationError.doesNotExist("File format",
                                ListValues.CONSTANT_LIST));
                        }
                        if (option.STRING_LITERAL() != null) {
                            fileFormat = ddl.extractStringLiteral(option.STRING_LITERAL());
                            FileFormatReference.require(catalog, SqlIdentifiers.canonicalText(fileFormat));
                            formatOptions.put("FORMAT_NAME", fileFormat);
                        } else if (option.qualifiedName() != null) {
                            fileFormat = getText(option.qualifiedName());
                            FileFormatReference.require(catalog, fileFormat);
                            // The listing keeps the name as the statement wrote it.
                            formatOptions.put("FORMAT_NAME", ddl.getOriginalText(option.qualifiedName()));
                        } else if (option.parenOptionList() != null) {
                            // Read and judged as every FILE_FORMAT list is (see FileFormatClause): the format
                            // FORMAT_NAME names wins, else TYPE as written, and the options are kept as a named
                            // format keeps its own.
                            final FileFormatClause written = FileFormatClause.read(option.parenOptionList(),
                                new FileFormat("WRITTEN", "CSV"), true);
                            if (written.writtenType() != null) {
                                // Listed as written, beside a FORMAT_NAME too (live-verified).
                                formatOptions.put("TYPE", written.writtenType());
                            }
                            if (written.formatName() != null) {
                                written.judgeBesideName(FileFormatReference.resolve(catalog,
                                    SqlIdentifiers.canonicalText(written.formatName())).getType());
                                fileFormat = written.formatName();
                                formatOptions.put("FORMAT_NAME", written.formatNameWritten());
                            } else if (written.writtenType() != null) {
                                fileFormat = written.writtenType();
                            }
                            formatOptions.putAll(written.format().getOptions());
                        }
                    } else if (option.ENCRYPTION() != null) {
                        // Judged once the location, which may be written after it, is known (see StageEncryption).
                        encryptionGiven = true;
                        encryptionGroup = option.parenOptionList();
                        // A list of constants is no property list, named by the parser's word for it.
                        encryptionWritten = option.constantList() != null ? ListValues.CONSTANT_LIST
                            : option.booleanValue() == null ? null
                            : option.booleanValue().getText().toUpperCase(Locale.ROOT);
                    } else if (option.COMMENT() != null && option.parenOptionList() != null
                            && option.parenOptionList().parenOption().isEmpty()) {
                        throw new RuntimeException(SqlCompilationError.invalidValueForParameter(
                            ListValues.CONSTANT_LIST, "COMMENT"));
                    } else if (option.COMMENT() != null && option.parenOptionList() != null) {
                        // A list of properties is taken, the comment holding the parser's word for it
                        // (live-verified).
                        comment = ListValues.PROPERTY_LIST;
                    } else if (option.COMMENT() != null && option.constantList() != null) {
                        throw CreatedObjectProperties.listedTextValue("COMMENT",
                            option.constantList().propertyListConstant());
                    } else if (option.COMMENT() != null && option.NULL() != null) {
                        // A COMMENT of NULL sets none (live-verified).
                        comment = null;
                    } else if (option.COMMENT() != null) {
                        comment = ddl.extractStringLiteral(option.STRING_LITERAL());
                    } else if (option.COPY_OPTIONS() != null) {
                        if (option.stageCopyOptionList() != null) {
                            copyOptions.putAll(StageCopyOptions.read(option.stageCopyOptionList()));
                        }
                    } else if (option.identifier() != null) {
                        if (option.identifier().getText().startsWith("\"")) {
                            // A quoted word is no property's name, whatever it spells (live-verified).
                            throw ParameterRegistry.invalidProperty(option.identifier().getText(), "STAGE");
                        }
                        final String key = ParseTreeText.getIdentifier(option.identifier()).toUpperCase(Locale.ROOT);
                        if ("URL".equals(key) && option.copyOptionValue() != null
                                && option.copyOptionValue().STRING_LITERAL() != null) {
                            // Stage options come in ANY order live, URL included. The grammar anchors
                            // URL first, so one written after another option arrives here instead.
                            writtenUrl = ddl.extractStringLiteral(option.copyOptionValue().STRING_LITERAL());
                            continue;
                        }
                        if (PRIVATE_LINK.equals(key)) {
                            // TRUE or FALSE, judged against the location once it is known.
                            privateLink = privateLinkValue(option.parenOptionList(), option.copyOptionValue());
                            continue;
                        }
                        if (!STAGE_OPTION_NAMES.contains(key)) {
                            // Named as written: invalid property 'foo' for 'STAGE' (live-verified).
                            throw ParameterRegistry.invalidProperty(option.identifier().getText(), "STAGE");
                        }
                        if ("ENCRYPTION".equals(key)) {
                            // A value of another kind than the grammar's own ENCRYPTION alternative reads.
                            encryptionGiven = true;
                            encryptionGroup = option.parenOptionList();
                            encryptionWritten = option.copyOptionValue() == null ? null
                                : ParseTreeText.getOriginalText(option.copyOptionValue());
                            continue;
                        }
                        if (StageEndpoint.PROPERTY.equals(key)) {
                            // Judged once the location, which may be written after it, is known (see StageEndpoint).
                            endpoint = StageEndpoint.read(option.copyOptionValue());
                            continue;
                        }
                        if ("STORAGE_INTEGRATION".equals(key)) {
                            // The integration is looked up before the stage's own shape is judged.
                            storageIntegration = StorageIntegrationReference.require(catalog,
                                queryExecutor.getSecurityManager(), option.copyOptionValue());
                        }
                        if ("CREDENTIALS".equals(key) || "STORAGE_INTEGRATION".equals(key)) {
                            sawCloudAccessOption = true;
                            if ("CREDENTIALS".equals(key)) {
                                credentials = true;
                                awsKeyId = StageCredentials.awsKeyId(option.parenOptionList());
                            }
                        } else if ("DIRECTORY".equals(key)) {
                            directory = StageDirectoryOptions.read(option.parenOptionList(), true);
                        } else if ("COPY_OPTIONS".equals(key) && option.parenOptionList() != null) {
                            copyOptions.putAll(StageCopyOptions.read(option.parenOptionList()));
                        }
                    }
                }
            }

            final String url = CloudStageUrls.withoutLeadingBlanks(writtenUrl);
            if (orAlter && directory != null && directory.namesRefreshOnCreate()) {
                throw new RuntimeException(SqlCompilationError.of(
                    "Invalid operation Cannot use REFRESH_ON_CREATE option in CREATE OR ALTER STAGE."));
            }
            // The group is judged where its stage's location is known, before the location's own checks.
            final StageEncryption judgedEncryption = encryptionGiven
                ? StageEncryption.judge(encryptionWritten, encryptionGroup, url, url == null, true) : null;

            final boolean temporary = ctx.TEMPORARY() != null || ctx.TEMP() != null;
            // A CREATE OR ALTER changes the stage of its own lifetime there is, and makes one where there is none.
            final Stage existing = orAlter ? StageCreateOrAlter.existing(
                ddl.resolveSchemaFromQualifiedName(stageName), ddl.extractObjectName(stageName), temporary) : null;
            // Cloud access options make no sense without a location, live-verified wording; an internal stage a
            // CREATE OR ALTER changes refuses credentials as its own (see StageCreateOrAlter).
            if (sawCloudAccessOption && url == null && (existing == null || existing.getUrl() != null)) {
                throw new RuntimeException(SqlCompilationError.of("invalid stage ("
                    + ddl.extractObjectName(stageName).toUpperCase(Locale.ROOT) + "): location not specified"));
            }

            if (existing != null && (storageIntegration != null || url == null
                    || !url.regionMatches(true, 0, "gcs://", 0, 6))) {
                StageCreateOrAlter.requireSameProvider(existing, url);
            }
            CloudStageUrls.require(url);
            StorageIntegrationReference.requireLocation(storageIntegration, url);
            // A GCS stage reaches its bucket through a storage integration alone (live-verified); its CREDENTIALS
            // were refused already (see StageCredentials).
            if (storageIntegration == null && url != null && url.regionMatches(true, 0, "gcs://", 0, 6)) {
                throw new RuntimeException(SqlCompilationError.of("Creation of stages with direct credentials,"
                    + " including accessing public stages, has been forbidden for GCS stages. See your account"
                    + " administrator for details."));
            }
            StageEndpoint.require(endpoint, url);
            CloudStageUrls.refuseBlankLedLocalLocation(writtenUrl);
            CloudStageUrls.requireLocation(url, queryExecutor.getEngineConfig() == null
                || queryExecutor.getEngineConfig().isStageFileUrlEnabled(), true);
            CloudStageUrls.requireDeployment(url);
            if (existing != null) {
                StageCreateOrAlter.requireKept(existing, url, credentials, Boolean.TRUE.equals(privateLink),
                    judgedEncryption == null ? null : judgedEncryption.type());
            }
            if (privateLink != null && (existing == null || existing.getUrl() != null)) {
                StageCreateOrAlter.requirePrivateLinkLocation(url);
            }
            if (existing != null) {
                existing.setUrl(url);
                existing.setWrittenUrl(url != null && !url.equals(writtenUrl) ? writtenUrl : null);
                existing.setFileFormat(fileFormat);
                existing.getFileFormatOptions().clear();
                existing.getFileFormatOptions().putAll(formatOptions);
                existing.getCopyOptions().clear();
                existing.getCopyOptions().putAll(copyOptions);
                existing.setEncryptionType(judgedEncryption == null ? null : judgedEncryption.type());
                existing.setCredentials(credentials);
                existing.setAwsKeyId(awsKeyId);
                existing.setEndpoint(endpoint);
                existing.setStorageIntegration(storageIntegration == null ? null : storageIntegration.getName());
                existing.setEncryptionKey(judgedEncryption != null && judgedEncryption.key());
                existing.setPrivateLink(Boolean.TRUE.equals(privateLink));
                existing.setComment(comment);
                // A directory table it turns on registers nothing before its first refresh.
                if (directory != null) {
                    existing.setDirectoryDeclared(true);
                }
                existing.switchDirectory(directory != null && directory.enables());
                existing.setDirectoryAutoRefresh(directory != null && directory.autoRefreshes());
                ConditionalDdlOutcome.alteredInPlace();
                logger.trace("Altered stage in place: {}", stageName);
                return null;
            }
            // A replacement drops the stage it replaces once the new one is judged whole, so a refused statement
            // leaves that stage as it was (live-verified).
            if (ctx.or_replace() != null) {
                try {
                    // A temporary stage replaces its session's own, never the permanent stage it hides.
                    catalog.dropStageFor(stageName, temporary);
                } catch (final RuntimeException ignored) {
                    // No stage of that name to replace.
                }
            }

            final StageType type = (url == null || url.startsWith("file://")) ? StageType.INTERNAL : StageType.EXTERNAL;
            catalog.createStage(stageName, type, url, fileFormat, false, comment, temporary);
            if (url == null) {
                // A new internal stage is empty on a real account too.
                queryExecutor.resetInternalStageDir(stageName);
            }

            final Stage created = catalog.getStage(stageName);
            if (url != null && !url.equals(writtenUrl)) {
                created.setWrittenUrl(writtenUrl);
            }
            created.setPrivateLink(Boolean.TRUE.equals(privateLink));
            if (ctx.tagList() != null) {
                InlineTags.apply(created, ctx.tagList(), queryExecutor);
            }
            created.getFileFormatOptions().putAll(formatOptions);
            created.getCopyOptions().putAll(copyOptions);
            created.setEncryptionType(judgedEncryption == null ? null : judgedEncryption.type());
            created.setCredentials(credentials);
            created.setAwsKeyId(awsKeyId);
            created.setEndpoint(endpoint);
            created.setStorageIntegration(storageIntegration == null ? null : storageIntegration.getName());
            created.setEncryptionKey(judgedEncryption != null && judgedEncryption.key());
            if (directory != null) {
                directory.applyTo(created);
                // A directory table enabled at creation registers the files its stage already holds, unless
                // REFRESH_ON_CREATE says otherwise; one enabled later registers none before its first refresh. A new
                // internal stage holds none, so its replayed CREATE registers none either: the files on disk then are
                // the ones the statements after it staged.
                final boolean replayedInternal = url == null && StatementClock.isReplay();
                // A CREATE OR ALTER registers none either.
                if (directory.enables() && directory.refreshesOnCreate() && !replayedInternal && !orAlter) {
                    final Schema owner = catalog.resolveOwningSchema(stageName);
                    StageDirectoryRefresh.refresh(queryExecutor, created,
                        owner.getDatabaseName() + "." + owner.getName() + "." + created.getName(), "");
                }
            }

            final String statementComment = ddl.extractCommentFromList(ctx.commentClause());
            if (statementComment != null) {
                final Stage stage = catalog.getStage(stageName);
                stage.setComment(statementComment);
            }

            logger.trace("Created stage: {}", stageName);
        } catch (final RuntimeException e) {
            ddl.handleIfNotExists(ifNotExists, e, "object", stageParts);
            logger.debug("Stage already exists (IF NOT EXISTS): {}", stageName);
        }
        return null;
    }

    /**
     * CREATE CORTEX SEARCH SERVICE. WAREHOUSE and TARGET_LAG are required and reported the way a real
     * account reports them — {@code Missing option(s): [WAREHOUSE]} — rather than as a syntax error, so
     * the grammar accepts the options in any order and the check lives here.
     *
     * <p>The searched column and every attribute column must be projected by the defining query, which
     * is run once at create time both to establish that column list and to reject a bad name the way
     * live does: as an {@code invalid identifier}.
     */
    public Object handleCreateCortexSearchService(final FrostlakeParser.CreateStatementContext ctx,
                                                  final boolean ifNotExists) {
        final String serviceName = getText(ctx.qualifiedName());
        final String searchColumn = SqlIdentifiers.canonical(ctx.identifier(0));
        final List<String> attributeColumns = new ArrayList<>();
        if (ctx.identifierList() != null) {
            for (final FrostlakeParser.IdentifierContext attribute : ctx.identifierList().identifier()) {
                attributeColumns.add(SqlIdentifiers.canonical(attribute));
            }
        }

        final List<String> primaryKey = new ArrayList<>();
        if (ctx.cortexSearchPrimaryKey() != null) {
            for (final FrostlakeParser.IdentifierContext column
                    : ctx.cortexSearchPrimaryKey().identifierList().identifier()) {
                primaryKey.add(SqlIdentifiers.canonical(column));
            }
        }

        String warehouse = null;
        String targetLag = null;
        String embeddingModel = null;
        String comment = null;
        String refreshMode = null;
        boolean inheritPolicies = false;
        // Each property once, and only the properties a service has (live-verified: "duplicate property
        // 'WAREHOUSE';", "invalid property 'X' for 'CORTEX_SEARCH_SERVICE'").
        final Set<String> named = new HashSet<>();
        for (final FrostlakeParser.CortexSearchCreateOptionContext written : ctx.cortexSearchCreateOption()) {
            final FrostlakeParser.CortexSearchOptionContext option = written.cortexSearchOption();
            final String property = option != null ? option.getStart().getText().toUpperCase(Locale.ROOT)
                : SqlIdentifiers.canonical(written.identifier());
            if (!named.add(property)) {
                throw new RuntimeException(SqlCompilationError.of("duplicate property '" + property + "';"));
            }
            if (option == null) {
                if ("INHERIT_DATA_GOVERNANCE_POLICIES".equals(property)) {
                    if (written.TRUE() == null && written.FALSE() == null && written.NULL() == null) {
                        throw new RuntimeException(SqlCompilationError.of("invalid value ["
                            + written.getChild(2).getText() + "] for parameter '" + property + "'"));
                    }
                    inheritPolicies = written.TRUE() != null;
                } else if ("REFRESH_MODE".equals(property) && written.STRING_LITERAL() != null) {
                    refreshMode = ddl.extractStringLiteral(written.STRING_LITERAL()).toUpperCase(Locale.ROOT);
                } else if (!"INITIALIZE".equals(property) || written.STRING_LITERAL() == null) {
                    throw new RuntimeException(SqlCompilationError.of("invalid property '" + property
                        + "' for 'CORTEX_SEARCH_SERVICE'"));
                }
            } else if (option.WAREHOUSE() != null) {
                warehouse = SqlIdentifiers.canonical(option.identifier());
            } else if (option.TARGET_LAG() != null) {
                targetLag = ddl.extractStringLiteral(option.STRING_LITERAL());
            } else if (option.EMBEDDING_MODEL() != null) {
                embeddingModel = ddl.extractStringLiteral(option.STRING_LITERAL());
            } else if (option.COMMENT() != null) {
                comment = ddl.extractStringLiteral(option.STRING_LITERAL());
            }
        }
        if (warehouse == null) {
            throw new RuntimeException(SqlCompilationError.of("Missing option(s): [WAREHOUSE]"));
        }
        if (targetLag == null) {
            throw new RuntimeException(SqlCompilationError.of("Missing option(s): [TARGET_LAG]"));
        }
        WarehouseReference.require(catalog, warehouse);
        ddl.checkCreatePrivilege(Privilege.CREATE_CORTEX_SEARCH_SERVICE, ddl.resolveSchemaFromQualifiedName(serviceName));

        // The name's parts off the parse tree: a quoted name keeps its case, and is that service alone.
        final String[] serviceParts = qualifiedNameParts(ctx.qualifiedName());
        final Schema serviceSchema = catalog.requireOwningSchema(QualifiedName.of(serviceParts));
        final String ownName = serviceParts[serviceParts.length - 1];
        if (ctx.or_replace() == null && serviceSchema.hasCortexSearchServiceExact(ownName)) {
            if (ifNotExists) {
                ConditionalDdlOutcome.createSkipped();
                return null;
            }
            throw new RuntimeException(SqlCompilationError.of("Object '"
                + SqlIdentifiers.spellCanonical(ownName) + "' already exists."));
        }

        final String definition = ddl.getOriginalText(ctx.selectStatement());
        final List<String> columns = definitionColumns(ctx.selectStatement());
        requireProjected(columns, searchColumn);
        for (final String attribute : attributeColumns) {
            requireProjected(columns, attribute);
        }

        final CortexSearchService service = new CortexSearchService(
            ownName, searchColumn, attributeColumns, columns,
            warehouse, targetLag, embeddingModel, definition, comment);
        service.setOwner(catalog.currentRoleForOwner());
        service.setPrimaryKeyColumns(primaryKey);
        service.setInheritDataGovernancePolicies(inheritPolicies);
        service.setRefreshMode(refreshMode);
        if (serviceSchema.hasCortexSearchServiceExact(ownName)) {
            serviceSchema.dropCortexSearchServiceExact(ownName);
        } else {
            // A service under a name no service holds starts with none of the privileges a dropped one left.
            GrantNames.created(catalog, "CORTEX_SEARCH_SERVICE", serviceSchema.qualifiedName(ownName));
        }
        serviceSchema.addCortexSearchService(service);
        logger.trace("Created Cortex search service: {}", serviceName);
        return null;
    }

    /** The column names the defining query projects, taken from running it once. */
    private List<String> definitionColumns(final FrostlakeParser.SelectStatementContext select) {
        final List<String> columns = new ArrayList<>();
        for (final ResultSetColumn column
                : queryExecutor.executeSelectFromContext(select).getColumns()) {
            columns.add(column.getName());
        }
        return columns;
    }

    private void requireProjected(final List<String> columns, final String column) {
        for (final String projected : columns) {
            if (projected.equalsIgnoreCase(column)) {
                return;
            }
        }
        throw new RuntimeException(SqlCompilationError.invalidIdentifier(column));
    }

    /**
     * CREATE TASK | STAGE | FILE FORMAT ... CLONE: a copy of one object under a new name, made as a schema clone makes
     * it (documented: CREATE ... CLONE): a task suspended, with its whole definition; a stage with its
     * definition, an internal one holding no files; a file format with its options. Cloning needs OWNERSHIP of a
     * source task and USAGE on a source stage or file format (documented), and the CREATE privilege on the target
     * schema; the copy is owned by the role that creates it, with its schema's future grants.
     *
     * @param ctx         the statement
     * @param ifNotExists whether IF NOT EXISTS was written
     * @return null: the statement answers the status its kind does
     */
    public Object handleCloneSchemaObject(final FrostlakeParser.CreateStatementContext ctx, final boolean ifNotExists) {
        final String kind = ctx.TASK() != null ? "TASK" : ctx.STAGE() != null ? "STAGE" : "FILE_FORMAT";
        // A temporary clone is its session's own, as a temporary stage or file format is (live-verified).
        final boolean temporary = TemporaryObjectStatements.isTemporary(ctx);
        final String[] parts = queryExecutor.createdNameParts(ctx);
        final String written = QualifiedName.join(parts);
        final String name = parts[parts.length - 1];
        final String[] sourceParts = queryExecutor.copySourceParts(ctx);
        final Schema sourceSchema = ddl.resolveSchemaFromQualifiedName(QualifiedName.join(sourceParts));
        final String sourceName = sourceParts[sourceParts.length - 1];
        final Schema schema = ddl.resolveSchemaFromQualifiedName(written);
        final Privilege create = "TASK".equals(kind) ? Privilege.CREATE_TASK
            : "STAGE".equals(kind) ? Privilege.CREATE_STAGE : Privilege.CREATE_FILE_FORMAT;
        final boolean taken = "TASK".equals(kind) ? hasTaskNamed(schema, name)
            : "STAGE".equals(kind) ? schema.holdsStageFor(name, temporary) : schema.holdsFileFormatFor(name, temporary);
        try {
            // The source is found, and the session's right to clone it asked, before the name is judged.
            final Task sourceTask = "TASK".equals(kind) ? sourceSchema.getTaskExact(sourceName) : null;
            final Stage sourceStage = "STAGE".equals(kind) ? sourceSchema.getStageExact(sourceName) : null;
            final FileFormat sourceFormat = "FILE_FORMAT".equals(kind) ? sourceSchema.getFileFormatExact(sourceName)
                : null;
            if ("FILE_FORMAT".equals(kind) && sourceFormat == null) {
                // A source written bare is named bare, one written by a path in full (live-verified).
                throw new RuntimeException(SqlCompilationError.doesNotExist("File format", sourceParts.length == 1
                    ? QualifiedName.join(sourceParts) : sourceSchema.qualifiedName(sourceName)));
            }
            final String[] sourceFull = QualifiedName.parse(sourceSchema.qualifiedName(sourceName)).parts();
            if (sourceTask != null) {
                queryExecutor.requireOwnership("TASK", sourceFull, null);
            } else {
                queryExecutor.requirePrivilege(Privilege.USAGE, kind, sourceFull, null);
            }
            if (temporary && sourceStage != null && sourceStage.getType() == StageType.INTERNAL) {
                // An internal stage is no temporary clone's source (live-verified).
                throw new RuntimeException("Unsupported feature 'Cloning internal and temporary stages'.");
            }
            DDLCommandHandler.refuseTakenName(ctx.or_replace() == null && !ifNotExists, taken, parts);
            if (!temporary && sourceStage != null) {
                // A permanent stage is cloned from no internal stage, a temporary one among them, and from no
                // temporary stage: refused once a plain create's name is judged, and before IF NOT EXISTS or OR
                // REPLACE could pass over the name (live-verified).
                if (sourceStage.getType() == StageType.INTERNAL) {
                    throw new RuntimeException("Unsupported feature 'Cloning internal and temporary stages'.");
                }
                if (sourceStage.isTemporary()) {
                    throw new RuntimeException(SqlCompilationError.inline(
                        "Temp stage cannot be cloned to a permanent stage."));
                }
            }
            if (ctx.or_replace() != null && taken && !temporary) {
                queryExecutor.requireOwnershipToReplace(kind, parts);
            }
            if (temporary) {
                schema.requireCreatable(create);
            } else {
                ddl.checkCreatePrivilege(create, schema);
            }
            // IF NOT EXISTS over a name taken answers that it already exists (see handleIfNotExists).
            DDLCommandHandler.refuseTakenName(ifNotExists, taken, parts);
            // A temporary clone takes no future grant, as a temporary object made outright takes none.
            final CreationGrants grantsOfNew = temporary ? null : FutureGrants.ofNew(catalog, kind, schema, name);
            final String owner = grantsOfNew == null ? catalog.currentRoleForOwner() : grantsOfNew.owner();
            if (sourceTask != null) {
                final Task copy = sourceTask.cloneDefinitionAs(name);
                copy.setOwner(owner);
                if (taken) {
                    schema.dropTask(name);
                }
                schema.addTask(copy);
            } else if (sourceStage != null) {
                final Stage copy = sourceStage.copyAs(name);
                copy.setOwner(owner);
                copy.setTemporary(temporary);
                if (taken) {
                    schema.dropStageFor(name, temporary);
                }
                schema.addStage(copy);
                if (copy.getType() == StageType.INTERNAL) {
                    // A cloned internal stage holds none of its source's files.
                    queryExecutor.resetInternalStageDir(schema.qualifiedName(name));
                }
            } else {
                final FileFormat copy = new FileFormat(name, sourceFormat.getType());
                copy.setWrittenType(sourceFormat.getWrittenType());
                copy.getOptions().putAll(sourceFormat.getOptions());
                copy.setComment(sourceFormat.getComment());
                copy.setOwner(owner);
                if (temporary) {
                    copy.markTemporary(StatementSession.current());
                }
                if (taken) {
                    schema.dropFileFormatFor(name, temporary);
                }
                schema.addFileFormat(copy);
            }
            if (grantsOfNew != null) {
                grantsOfNew.apply();
            }
            logger.trace("Cloned {} {} from {}", kind, written, sourceName);
        } catch (final RuntimeException e) {
            ddl.handleIfNotExists(ifNotExists, e, "object", parts);
        }
        return null;
    }

    public Object handleCreateFileFormat(final FrostlakeParser.CreateStatementContext ctx, final boolean ifNotExists) {
        requireFormatOption(ctx);
        // The simple name is the parse tree's last identifier part — never a re-split of the
        // flattened text, which breaks a quoted name containing a dot.
        final String[] nameParts = queryExecutor.createdNameParts(ctx);
        final String name = QualifiedName.join(nameParts);
        final String simpleName = nameParts[nameParts.length - 1];
        if (ctx.or_replace() != null) {
            queryExecutor.requireOwnershipToReplace("FILE_FORMAT", nameParts);
            // Asked before the file format a replacement drops is gone.
            requireCreateUnlessTemporary(ctx, Privilege.CREATE_FILE_FORMAT, name);
        }
        final boolean temporary = TemporaryObjectStatements.isTemporary(ctx);
        try {
            // A file format whose name differs only in case is another one; a temporary format takes only its own
            // session's temporary one of the name, a permanent format only the shared one (live-verified).
            final Schema home = catalog.requireOwningSchema(QualifiedName.of(nameParts));
            DDLCommandHandler.refuseTakenName(ctx.or_replace() == null && !ifNotExists,
                home.holdsFileFormatFor(simpleName, temporary), nameParts);
            requireCreateUnlessTemporary(ctx, Privilege.CREATE_FILE_FORMAT, name);
            final FileFormat fileFormat = new FileFormat(simpleName, "CSV");
            if (temporary) {
                // Its session's alone, and gone when that session ends (live-verified).
                fileFormat.markTemporary(StatementSession.current());
            }
            // The future grants of the schema or its database cover the new format (live-verified).
            final CreationGrants grantsOfNew = TemporaryObjectStatements.isTemporary(ctx) ? null
                : FutureGrants.ofNew(catalog, "FILE_FORMAT", catalog.requireOwningSchema(QualifiedName.of(nameParts)),
                    simpleName);
            fileFormat.setOwner(grantsOfNew == null ? catalog.currentRoleForOwner() : grantsOfNew.owner());
            final FileFormatClause written = FileFormatClause.read(ctx.copyFormatOption(), fileFormat, true, false);
            fileFormat.setWrittenType(written.writtenType());
            if (written.comment() != null) {
                fileFormat.setComment(written.comment());
            }
            final String comment = ddl.extractCommentFromList(ctx.commentClause());
            if (comment != null) {
                fileFormat.setComment(comment);
            }
            if (ctx.or_replace() != null && home.holdsFileFormatFor(simpleName, temporary)) {
                // The options are judged before the format a replacement drops is gone: a refused CREATE OR REPLACE
                // leaves the old one as it was (live-verified).
                home.dropFileFormatFor(simpleName, temporary);
            }
            // The options are judged BEFORE existence: an invalid option refuses even over an existing
            // format, IF NOT EXISTS or not (live-verified).
            if (home.holdsFileFormatFor(simpleName, temporary)) {
                throw new NameTakenException(SqlCompilationError.of("Object '"
                    + SqlIdentifiers.spellCanonical(simpleName) + "' already exists."));
            }
            catalog.addFileFormat(name, fileFormat);
            if (grantsOfNew != null) {
                grantsOfNew.apply();
            }
            logger.trace("Created file format: {}", simpleName);
        } catch (final RuntimeException e) {
            ddl.handleIfNotExists(ifNotExists, e, "object", nameParts);
        }
        return null;
    }

    /**
     * A file format given a COMMENT and no option is refused for its TYPE, IF NOT EXISTS or not, where one given no
     * option at all, or any option beside the COMMENT, is a CSV format (live-verified).
     */
    private static void requireFormatOption(final FrostlakeParser.CreateStatementContext ctx) {
        boolean comment = !ctx.commentClause().isEmpty();
        for (final FrostlakeParser.CopyFormatOptionContext option : ctx.copyFormatOption()) {
            if (option.identifier() == null || !"COMMENT".equalsIgnoreCase(option.identifier().getText())) {
                return;
            }
            comment = true;
        }
        if (comment) {
            throw new RuntimeException(SqlCompilationError.of("Missing option(s): type"));
        }
    }

    public Object handleAlterFileFormat(final FrostlakeParser.AlterStatementContext ctx) {
        final String name = getText(ctx.qualifiedName());
        // Named exactly: a quoted name in another case is another file format, which is not there, refused by its
        // full path (live-verified).
        final FileFormat fileFormat = catalog.getFileFormatExact(name);
        if (fileFormat == null) {
            // The options' names and values are judged before the format is looked for, IF EXISTS or not
            // (live-verified).
            if (ctx.fileFormatAction().SET() != null) {
                FileFormatClause.judgeWithoutFormat(ctx.fileFormatAction().copyFormatOption());
            }
            if (ctx.if_exists() != null) {
                return null;
            }
            throw new RuntimeException(SqlCompilationError.doesNotExist("File format",
                catalog.qualifiedExactName(name)));
        }
        final FrostlakeParser.FileFormatActionContext action = ctx.fileFormatAction();
        if (action.RENAME() == null) {
            queryExecutor.requireToAlter("FILE_FORMAT", QualifiedName.parse(name).parts());
        }
        if (action.RENAME() != null) {
            final String newName = getText(action.qualifiedName());
            final String[] newParts = qualifiedNameParts(action.qualifiedName());
            final String newSimple = newParts[newParts.length - 1];
            catalog.resolveOwningSchema(newName).requireCreatable(Privilege.CREATE_FILE_FORMAT);
            // The new name is taken: refused before the old one is given up. A temporary format's new name is taken
            // by its session's own temporary format or a shared one, a permanent format's by a shared one alone
            // (live-verified).
            final Schema target = catalog.resolveOwningSchema(newName);
            queryExecutor.refuseHiddenName("FILE_FORMAT", target, newParts, false, null);
            final boolean ownTemporary = fileFormat.isTemporary() && fileFormat.getCreatedInSession() != null;
            if (target.holdsFileFormatFor(newSimple, false)
                    || ownTemporary && target.holdsFileFormatFor(newSimple, true)) {
                throw DDLCommandHandler.namedAsWritten(new NameTakenException(SqlCompilationError.of("Object '"
                    + SqlIdentifiers.spellCanonical(newSimple) + "' already exists.")), newParts);
            }
            // A renamed file format is created under its new name: its schema is asked for the privilege to
            // create one, once the name is found free (live-verified).
            queryExecutor.requireCreatePrivilege(Privilege.CREATE_FILE_FORMAT, catalog.resolveOwningSchema(newName));
            final String grantedBefore = catalog.resolveOwningSchema(name).qualifiedName(fileFormat.getName());
            catalog.resolveOwningSchema(name).removeFileFormat(fileFormat);
            fileFormat.setName(newSimple);
            catalog.addFileFormat(newName, fileFormat);
            GrantNames.renamed(catalog, "FILE_FORMAT", grantedBefore,
                catalog.resolveOwningSchema(newName).qualifiedName(newSimple));
        } else {
            // An ALTER may not change the type; its COMMENT is the format's. The clause is tried on a copy first, so a
            // refused one leaves the format as it was: its values are set as the list is read, and a codec the type
            // does not take is refused only once the whole list is read.
            FileFormatClause.read(action.copyFormatOption(), scratchOf(fileFormat), false, false);
            final FileFormatClause written = FileFormatClause.read(action.copyFormatOption(), fileFormat, false, false);
            if (written.comment() != null) {
                fileFormat.setComment(written.comment());
            }
        }
        // Every ALTER is DDL on the file format, a rename included: its LAST_ALTERED moves.
        fileFormat.markDdl();
        return null;
    }

    /** A copy of a file format's type and options, which an ALTER's clause is tried on before the format itself. */
    private static FileFormat scratchOf(final FileFormat format) {
        final FileFormat scratch = new FileFormat(format.getName(), format.getType());
        scratch.setWrittenType(format.getWrittenType());
        for (final Map.Entry<String, String> option : format.getOptions().entrySet()) {
            scratch.setOption(option.getKey(), option.getValue());
        }
        return scratch;
    }
}
