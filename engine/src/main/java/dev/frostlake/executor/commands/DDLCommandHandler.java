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

import dev.frostlake.executor.ChangeTrackedQuery;
import dev.frostlake.executor.ClonePoint;
import dev.frostlake.executor.ClusteringKeySpelling;
import dev.frostlake.executor.ConditionalDdlOutcome;
import dev.frostlake.executor.DynamicTableRefreshOutcome;
import dev.frostlake.executor.EngineDemand;
import dev.frostlake.executor.ExpressionColumns;
import dev.frostlake.executor.LeadingCommentOffset;
import dev.frostlake.executor.ParseTreeText;
import dev.frostlake.executor.QueryExecutor;
import dev.frostlake.executor.ShowResultHelpers;
import dev.frostlake.executor.SqlAccessControlError;
import dev.frostlake.executor.SqlCompilationError;
import dev.frostlake.executor.SqlIdentifiers;
import dev.frostlake.executor.SqlStringLiterals;
import dev.frostlake.executor.StatementClock;
import dev.frostlake.executor.WrittenInteger;
import dev.frostlake.executor.udf.TemporaryObjectStatements;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.CreationGrants;
import dev.frostlake.metastore.DroppedObject;
import dev.frostlake.metastore.DroppedSessionTable;
import dev.frostlake.metastore.FutureGrants;
import dev.frostlake.metastore.GrantNames;
import dev.frostlake.metastore.MaterializedViewValidity;
import dev.frostlake.metastore.NameTakenException;
import dev.frostlake.metastore.NoCurrentDatabaseRefusal;
import dev.frostlake.metastore.QualifiedName;
import dev.frostlake.metastore.SqlObject;
import dev.frostlake.metastore.StatementSession;
import dev.frostlake.metastore.StreamSources;
import dev.frostlake.metastore.TagAssignments;
import dev.frostlake.metastore.model.ContainerType;
import dev.frostlake.metastore.model.Database;
import dev.frostlake.metastore.model.DynamicTable;
import dev.frostlake.metastore.model.Function;
import dev.frostlake.metastore.model.IcebergTableMetadata;
import dev.frostlake.metastore.model.MaterializedView;
import dev.frostlake.metastore.model.ObjectParameters;
import dev.frostlake.metastore.model.Parameter;
import dev.frostlake.metastore.model.Privilege;
import dev.frostlake.metastore.model.Procedure;
import dev.frostlake.metastore.model.RelationKind;
import dev.frostlake.metastore.model.RoutineEnvironment;
import dev.frostlake.metastore.model.RoutineSignatures;
import dev.frostlake.metastore.model.ScalingPolicy;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Sequence;
import dev.frostlake.metastore.model.SignatureLifetimeConflict;
import dev.frostlake.metastore.model.Stage;
import dev.frostlake.metastore.model.State;
import dev.frostlake.metastore.model.Stream;
import dev.frostlake.metastore.model.StreamSourceType;
import dev.frostlake.metastore.model.StreamType;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.metastore.model.Tag;
import dev.frostlake.metastore.model.View;
import dev.frostlake.metastore.model.Warehouse;
import dev.frostlake.metastore.model.WarehouseSize;
import dev.frostlake.metastore.model.WarehouseState;
import dev.frostlake.parser.ClauseWords;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.security.SecurityManager;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.ResultSetColumn;
import dev.frostlake.storage.Row;
import dev.frostlake.storage.StorageEngine;
import dev.frostlake.storage.TableStorage;
import dev.frostlake.storage.TableVersion;
import dev.frostlake.stream.StreamManager;
import dev.frostlake.task.TaskScheduler;
import dev.frostlake.transaction.StaleComputation;
import dev.frostlake.types.DataType;
import dev.frostlake.types.NumericType;
import dev.frostlake.types.StringType;
import dev.frostlake.types.WrittenSignatureType;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.misc.Interval;
import org.antlr.v4.runtime.tree.TerminalNode;

/**
 * Handler for DDL (Data Definition Language) commands:
 * CREATE, DROP, ALTER, USE, TRUNCATE, COMMENT
 */
public class DDLCommandHandler implements CommandHandler {

    private static final Logger logger = LoggerFactory.getLogger(DDLCommandHandler.class);

    private final Catalog catalog;
    private final QueryExecutor queryExecutor;
    private final ColumnDefinitionParser columnParser;
    private final DropCommandHandler dropHandler;
    private final CreateRoutineHandler routineHandler;
    private final CreateInfrastructureHandler infraHandler;
    private final CreateSecurityHandler securityHandler;
    private final CreateTableHandler createTableHandler;
    private final EventTableCommandHandler eventTableHandler;
    private final CreateRelationalHandler relationalHandler;
    private final CreateNamespaceHandler namespaceHandler;
    private StreamManager streamManager;
    private TaskScheduler taskScheduler;

    public DDLCommandHandler(final Catalog catalog, final QueryExecutor queryExecutor) {
        this.catalog = catalog;
        this.queryExecutor = queryExecutor;
        this.columnParser = new ColumnDefinitionParser(catalog, queryExecutor);
        this.dropHandler = new DropCommandHandler(this, catalog, queryExecutor, columnParser);
        this.routineHandler = new CreateRoutineHandler(this, catalog, queryExecutor, columnParser);
        this.infraHandler = new CreateInfrastructureHandler(this, catalog, queryExecutor);
        this.securityHandler = new CreateSecurityHandler(this, catalog, queryExecutor, columnParser);
        this.createTableHandler = new CreateTableHandler(this, catalog, queryExecutor, columnParser);
        this.eventTableHandler = new EventTableCommandHandler(this, catalog, queryExecutor, createTableHandler);
        this.relationalHandler = new CreateRelationalHandler(this, catalog, queryExecutor);
        this.namespaceHandler = new CreateNamespaceHandler(this, catalog, queryExecutor);
    }

    public void setStreamManager(final StreamManager streamManager) {
        this.streamManager = streamManager;
        dropHandler.setStreamManager(streamManager);
    }

    /**
     * The shared column/constraint parser, reused by ALTER TABLE ADD COLUMN so it honours
     * DEFAULT / NOT NULL.
     *
     * @return the column-definition parser this handler and its create handlers share
     */
    public ColumnDefinitionParser getColumnParser() {
        return columnParser;
    }

    public void setTaskScheduler(final TaskScheduler taskScheduler) {
        this.taskScheduler = taskScheduler;
    }

    /**
     * Live accessor for the stream manager, which is wired in after construction via
     * {@link #setStreamManager}. Sibling create handlers must read it through this getter (never
     * snapshot it by value at construction time, when it is still null).
     */
    /**
     * Keep a schema a CREATE OR REPLACE replaces as a dropped version of its name (see
     * DropCommandHandler#keepReplacedSchema).
     *
     * @param databaseName the schema's database
     * @param schema       the schema replaced
     * @return the version recorded
     */
    DroppedObject keepReplacedSchema(final String databaseName, final Schema schema) {
        return dropHandler.keepReplacedSchema(databaseName, schema);
    }

    /**
     * Keep a database a CREATE OR REPLACE replaces as a dropped version of its name (see
     * DropCommandHandler#keepReplacedDatabase).
     *
     * @param database the database replaced
     * @return the version recorded
     */
    DroppedObject keepReplacedDatabase(final Database database) {
        return dropHandler.keepReplacedDatabase(database);
    }

    StreamManager getStreamManager() {
        return streamManager;
    }

    @Override
    public Catalog getCatalog() {
        return catalog;
    }

    @Override
    public QueryExecutor getQueryExecutor() {
        return queryExecutor;
    }

    @Override
    public String extractComment(final FrostlakeParser.CommentClauseContext ctx) {
        if (ctx == null) {
            return null;
        }
        if (ctx.DOLLAR_QUOTED_STRING() != null) {
            final String raw = ctx.DOLLAR_QUOTED_STRING().getText();
            return raw.substring(2, raw.length() - 2);
        }
        if (ctx.STRING_LITERAL() == null) {
            return null;
        }
        return extractStringLiteral(ctx.STRING_LITERAL());
    }

    /**
     * DROP statements are handled by {@link DropCommandHandler}.
     *
     * @param ctx the DROP statement's parse tree, forwarded unchanged
     * @return the drop handler's result (null — the executor renders the standard status message)
     */
    public Object handleDropStatement(final FrostlakeParser.DropStatementContext ctx) {
        return dropHandler.handleDropStatement(ctx);
    }

    public Object handleDropClassStatement(final FrostlakeParser.DropClassStatementContext ctx) {
        return dropHandler.handleDropClassStatement(ctx);
    }

    /**
     * The procedure a CALL defines for itself (see CreateRoutineHandler#anonymousProcedure).
     *
     * @param ctx the definition, read as the CREATE PROCEDURE it is
     * @return the procedure, for its CALL alone
     */
    public Procedure anonymousProcedure(final FrostlakeParser.CreateStatementContext ctx) {
        return routineHandler.anonymousProcedure(ctx);
    }

    public Object handleCreateStatement(final FrostlakeParser.CreateStatementContext ctx) {
        final boolean ifNotExists = ctx.if_not_exists() != null;
        if (ifNotExists && ctx.or_replace() != null) {
            // Live-verified Snowflake rejection, for every object type.
            throw new RuntimeException(SqlCompilationError.of("options IF NOT EXISTS and OR REPLACE are incompatible."));
        }
        // A database's, a schema's or a sequence's property written twice is refused before anything is resolved.
        WrittenPropertyRepeats.require(ctx);
        // A template's query must read a table function, which is judged ahead of the properties (live-verified).
        if (ctx.TABLE() != null && ctx.TEMPLATE() != null) {
            CreateTableHandler.requireTemplateTableFunction(ctx);
        }
        // A table's properties are judged first of all: before its name, and before an Iceberg table's column types;
        // an event table's too.
        if (ctx.TABLE() != null && ctx.DYNAMIC() == null && ctx.STREAM() == null) {
            // What an interactive table must be written with is judged ahead of a table's properties.
            InteractiveTables.requireCreatable(ctx, catalog);
            CreatedObjectProperties.requireTableProperties(ctx);
        }
        CreateTableHandler.refuseIndexOutsideHybrid(ctx);
        // An Iceberg table's column types are judged before anything else the statement names (live-verified).
        if (ctx.ICEBERG() != null && ctx.TABLE() != null) {
            IcebergColumnTypes.validate(ctx.columnList(), columnParser);
        }
        requireExactContainer(ctx);

        try {
            refuseHiddenName(ctx);
            if (ctx.ALERT() != null) {
                return new AlertCommandHandler(queryExecutor).create(ctx, ifNotExists);
            }
            if (ctx.DBT() != null) {
                return new DbtProjects(catalog, queryExecutor).create(ctx);
            }
            if (ctx.SEMANTIC() != null) {
                return new SemanticViewCommandHandler(catalog, queryExecutor).create(ctx, ifNotExists, this);
            }
            if (ctx.DATABASE() != null) {
                return namespaceHandler.handleCreateDatabase(ctx, ifNotExists);
            } else if (ctx.SCHEMA() != null && ctx.STREAM() == null) {
                return namespaceHandler.handleCreateSchema(ctx, ifNotExists);
            } else if (ctx.STREAM() != null) {
                return handleCreateStream(ctx, ifNotExists);
            } else if (ctx.EVENT() != null) {
                return eventTableHandler.create(ctx, ifNotExists);
            } else if (ctx.DYNAMIC() != null && ctx.TABLE() != null
                    && (ctx.dynamicTableOptions() != null || ctx.CLONE() != null)) {
                return relationalHandler.handleCreateDynamicTable(ctx, ifNotExists);
            } else if (InteractiveDynamicTables.createsOne(ctx)) {
                return new InteractiveDynamicTables(this, relationalHandler, createTableHandler, queryExecutor)
                    .create(ctx, ifNotExists);
            } else if (ctx.TABLE() != null) {
                return createTableHandler.handleCreateTable(ctx, ifNotExists);
            } else if (ctx.VIEW() != null && ctx.MATERIALIZED() == null) {
                return relationalHandler.handleCreateView(ctx, ifNotExists);
            } else if (ctx.VIEW() != null && ctx.MATERIALIZED() != null) {
                return relationalHandler.handleCreateMaterializedView(ctx, ifNotExists);
            } else if (ctx.CLONE() != null && (ctx.TASK() != null || ctx.STAGE() != null
                    || ctx.FILE() != null && ctx.FORMAT() != null)) {
                return infraHandler.handleCloneSchemaObject(ctx, ifNotExists);
            } else if (ctx.TASK() != null) {
                return infraHandler.handleCreateTask(ctx, ifNotExists);
            } else if (ctx.PIPE() != null) {
                return infraHandler.handleCreatePipe(ctx, ifNotExists);
            } else if (ctx.SEQUENCE() != null) {
                return infraHandler.handleCreateSequence(ctx, ifNotExists);
            } else if (ctx.COMPUTE() != null && ctx.POOL() != null) {
                return infraHandler.handleCreateComputePool(ctx, ifNotExists);
            } else if (ctx.CORTEX() != null) {
                return infraHandler.handleCreateCortexSearchService(ctx, ifNotExists);
            } else if (ctx.WAREHOUSE() != null) {
                return infraHandler.handleCreateWarehouse(ctx, ifNotExists);
            } else if (ctx.STAGE() != null) {
                return infraHandler.handleCreateStage(ctx, ifNotExists);
            } else if (ctx.FILE() != null && ctx.FORMAT() != null) {
                return infraHandler.handleCreateFileFormat(ctx, ifNotExists);
            } else if (ctx.TAG() != null) {
                return securityHandler.handleCreateTag(ctx, ifNotExists);
            } else if (ctx.MASKING() != null && ctx.POLICY() != null && ctx.ROW() == null) {
                return securityHandler.handleCreateMaskingPolicy(ctx, ifNotExists);
            } else if (ctx.ROW() != null && ctx.ACCESS() != null && ctx.POLICY() != null) {
                return securityHandler.handleCreateRowAccessPolicy(ctx, ifNotExists);
            } else if (ctx.CONTACT() != null) {
                return securityHandler.handleCreateContact(ctx, ifNotExists);
            } else if (ctx.PROJECTION() != null && ctx.POLICY() != null) {
                return securityHandler.handleCreateProjectionPolicy(ctx, ifNotExists);
            } else if (ctx.AGGREGATION() != null && ctx.POLICY() != null) {
                return securityHandler.handleCreateAggregationPolicy(ctx, ifNotExists);
            } else if (ctx.JOIN() != null && ctx.POLICY() != null) {
                return securityHandler.handleCreateJoinPolicy(ctx, ifNotExists);
            } else if (ctx.PRIVACY() != null && ctx.POLICY() != null) {
                return securityHandler.handleCreatePrivacyPolicy(ctx, ifNotExists);
            } else if (ctx.lifecycle != null && ctx.POLICY() != null) {
                return securityHandler.handleCreateStorageLifecyclePolicy(ctx, ifNotExists);
            } else if (ctx.FUNCTION() != null && ctx.EXTERNAL() != null) {
                return routineHandler.handleCreateExternalFunction(ctx);
            } else if (ctx.FUNCTION() != null) {
                return routineHandler.handleCreateFunction(ctx, ifNotExists);
            } else if (ctx.GIT() != null && ctx.REPOSITORY() != null) {
                return infraHandler.handleCreateGitRepository(ctx);
            } else if (ctx.PROCEDURE() != null) {
                return routineHandler.handleCreateProcedure(ctx, ifNotExists);
            } else if (ctx.USER() != null) {
                return securityHandler.handleCreateUser(ctx, ifNotExists);
            } else if (ctx.ROLE() != null) {
                return securityHandler.handleCreateRole(ctx, ifNotExists);
            }
        } catch (final StaleComputation stale) {
            // No failure: the statement runs again (see ScriptedRequest#publish).
            throw stale;
        } catch (final RuntimeException e) {
            logger.error("Error in CREATE statement", e);
            throw e;
        }

        return null;
    }

    /**
     * A name an object the session does not know holds is refused before anything else of the CREATE is asked (see
     * {@link QueryExecutor#refuseHiddenName}); a function's and a procedure's by their own handler, by signature.
     */
    private void refuseHiddenName(final FrostlakeParser.CreateStatementContext ctx) {
        final String kind = createdKind(ctx);
        if (kind == null) {
            return;
        }
        final FrostlakeParser.ObjectNameContext created = QueryExecutor.createdName(ctx);
        final String[] written = created != null ? queryExecutor.resolveObjectNameParts(created)
            : ctx.qualifiedName() != null ? ParseTreeText.qualifiedNameParts(ctx.qualifiedName()) : null;
        // OR REPLACE and IF NOT EXISTS ask the privilege to create a policy, a stream or a task before they look at the
        // name; a plain CREATE of any kind is refused for the name first.
        final boolean plain = ctx.or_replace() == null && ctx.or_alter() == null && ctx.if_not_exists() == null;
        final boolean privilegeFirst = !plain
            && (kind.endsWith("_POLICY") || "STREAM".equals(kind) || "TASK".equals(kind));
        queryExecutor.refuseHiddenName(kind, written, TemporaryObjectStatements.isTemporary(ctx),
            privilegeFirst ? Privilege.valueOf("CREATE_" + kind) : null);
    }

    /**
     * The kind a CREATE makes, as privileges record it, or null for a routine, an object of no schema and a tag, whose
     * name answers for itself (live-verified). Asked in the order {@link #handleCreateStatement} tells them apart.
     */
    private static String createdKind(final FrostlakeParser.CreateStatementContext ctx) {
        if (ctx.ALERT() != null) {
            return "ALERT";
        }
        if (ctx.DBT() != null || ctx.DATABASE() != null || ctx.FUNCTION() != null || ctx.PROCEDURE() != null
                || ctx.GIT() != null || ctx.SCHEMA() != null && ctx.STREAM() == null) {
            return null;
        }
        if (ctx.SEMANTIC() != null) {
            return "SEMANTIC_VIEW";
        }
        if (ctx.STREAM() != null) {
            return "STREAM";
        }
        if (ctx.EVENT() != null) {
            return "EVENT_TABLE";
        }
        if (ctx.DYNAMIC() != null && ctx.TABLE() != null) {
            return "DYNAMIC_TABLE";
        }
        if (ctx.TABLE() != null) {
            return "TABLE";
        }
        if (ctx.VIEW() != null) {
            return ctx.MATERIALIZED() == null ? "VIEW" : "MATERIALIZED_VIEW";
        }
        if (ctx.TASK() != null) {
            return "TASK";
        }
        if (ctx.PIPE() != null) {
            return "PIPE";
        }
        if (ctx.SEQUENCE() != null) {
            return "SEQUENCE";
        }
        if (ctx.CORTEX() != null) {
            return "CORTEX_SEARCH_SERVICE";
        }
        if (ctx.STAGE() != null) {
            return "STAGE";
        }
        if (ctx.FILE() != null && ctx.FORMAT() != null) {
            return "FILE_FORMAT";
        }
        return ctx.POLICY() != null ? createdPolicyKind(ctx) : ctx.CONTACT() != null ? "CONTACT" : null;
    }

    /** The kind of policy a CREATE … POLICY makes, as privileges record it. */
    private static String createdPolicyKind(final FrostlakeParser.CreateStatementContext ctx) {
        if (ctx.ROW() != null) {
            return "ROW_ACCESS_POLICY";
        }
        if (ctx.MASKING() != null) {
            return "MASKING_POLICY";
        }
        if (ctx.PROJECTION() != null) {
            return "PROJECTION_POLICY";
        }
        if (ctx.AGGREGATION() != null) {
            return "AGGREGATION_POLICY";
        }
        if (ctx.JOIN() != null) {
            return "JOIN_POLICY";
        }
        return ctx.PRIVACY() != null ? "PRIVACY_POLICY" : ctx.lifecycle != null ? "STORAGE_LIFECYCLE_POLICY" : null;
    }

    /**
     * A schema-level object is created in the schema its name spells, each qualifier matched exactly: with a
     * schema SS and no "ss", CREATE TABLE "ss".t names a schema that does not exist, and is refused for it before
     * anything else of the statement is judged — whatever the kind, under OR REPLACE and IF NOT EXISTS alike, and
     * a database qualifier likewise, and a name given through IDENTIFIER() as one written (live-verified kind by
     * kind). A function and a procedure are left to their own handler, which judges what the statement says of
     * itself before it looks for the schema.
     */
    private void requireExactContainer(final FrostlakeParser.CreateStatementContext ctx) {
        // A table, a view, a stream, a task, a pipe, a sequence, a stage, a file format, a tag, a masking or a row
        // access policy, a dynamic table.
        final boolean schemaLevel = ctx.objectName() != null || ctx.STREAM() != null || ctx.TASK() != null
            || ctx.PIPE() != null || ctx.SEQUENCE() != null || ctx.STAGE() != null
            || ctx.FILE() != null && ctx.FORMAT() != null || ctx.TAG() != null
            || ctx.MASKING() != null && ctx.POLICY() != null && ctx.ROW() == null
            || ctx.ROW() != null && ctx.ACCESS() != null && ctx.POLICY() != null
            || ctx.DYNAMIC() != null && ctx.TABLE() != null;
        if (!schemaLevel || ctx.DATABASE() != null) {
            return;
        }
        final FrostlakeParser.ObjectNameContext created = QueryExecutor.createdName(ctx);
        final String[] written = created != null ? queryExecutor.resolveObjectNameParts(created)
            : ctx.qualifiedName() != null ? ParseTreeText.qualifiedNameParts(ctx.qualifiedName()) : null;
        if (written == null) {
            return;
        }
        final String[] parts = catalog.withoutAccount(written, 3);
        if (parts.length == 2 || parts.length == 3) {
            catalog.requireOwningSchema(QualifiedName.of(parts));
        }
    }

    /**
     * A plain CREATE over a name its schema already holds for that kind is refused for the name before the
     * privilege to create is asked, the name worded as the statement wrote it: {@code Object 'DB.S.ST' already
     * exists.} With OR REPLACE or IF NOT EXISTS the privilege is asked first (live-verified kind by kind).
     *
     * @param plain whether the statement says neither OR REPLACE nor IF NOT EXISTS
     * @param taken whether the kind already holds the name
     * @param parts the name's canonical parts as written
     */
    static void refuseTakenName(final boolean plain, final boolean taken, final String[] parts) {
        if (plain && taken) {
            throw namedAsWritten(new NameTakenException(SqlCompilationError.of("Object '"
                + SqlIdentifiers.spellCanonical(parts[parts.length - 1]) + "' already exists.")), parts);
        }
    }

    /**
     * Creating a schema requires the CREATE SCHEMA privilege on, or ownership of, its database, held by the
     * session's primary role (see {@link QueryExecutor#requireCreatePrivilege(Privilege, String, String[])}).
     *
     * @param createPrivilege the CREATE privilege the object needs
     * @param containerType   the container's kind
     * @param containerName   the container's own name: a database's
     */
    void checkCreatePrivilege(final Privilege createPrivilege, final ContainerType containerType, final String containerName) {
        queryExecutor.requireCreatePrivilege(createPrivilege, containerType.getCatalogName(), new String[] {containerName});
    }

    /**
     * Creating an object in {@code schema} requires the matching CREATE privilege on, or ownership of, the schema,
     * held by the session's primary role. Shared by the create handlers so the guard lives in one place.
     *
     * @param createPrivilege the CREATE privilege the object needs
     * @param schema          the schema the object is created in
     */
    void checkCreatePrivilege(final Privilege createPrivilege, final Schema schema) {
        queryExecutor.requireCreatePrivilege(createPrivilege, schema);
    }

    /**
     * CREATE STREAM … CLONE: a new stream with the source stream's definition — its source object, its mode
     * and its comment — that inherits the source's current offset, so it holds the same pending changes.
     */
    /**
     * The source of a stream clone: one the session does not see is refused as a stream that is not there, and the
     * clone needs OWNERSHIP of it (documented: "Alerts, Pipes, Streams, Tasks: OWNERSHIP").
     *
     * @param source  the stream cloned
     * @param written its name as the statement wrote it
     */
    private void requireOwnedStreamSource(final Stream source, final String written) {
        final SecurityManager security = queryExecutor.getSecurityManager();
        final Schema home = StreamSources.homeOf(catalog, source);
        if (security == null || home == null) {
            return;
        }
        final String recorded = home.qualifiedName(source.getName());
        if (!security.sees("STREAM", recorded, source.getOwner())) {
            throw new RuntimeException(SqlCompilationError.doesNotExist("Stream", written));
        }
        queryExecutor.requireOwnership("STREAM", QualifiedName.parse(recorded).parts(), null);
    }

    private Object handleCloneStream(final FrostlakeParser.CreateStatementContext ctx, final boolean ifNotExists) {
        final String[] streamParts = queryExecutor.createdNameParts(ctx);
        final String streamQualifiedName = QualifiedName.join(streamParts);
        // The name as the parse tree canonicalises it: unquoted folds to upper case, a quoted name keeps its own.
        final String streamName = extractObjectName(streamQualifiedName);
        final String[] sourceParts = queryExecutor.copySourceParts(ctx);
        final String sourceQualifiedName = QualifiedName.join(sourceParts);
        final Schema sourceSchema = catalog.requireOwningSchema(QualifiedName.of(sourceParts));
        final String sourceObject = sourceParts[sourceParts.length - 1];
        if (!sourceSchema.hasStream(sourceObject)) {
            // A source written bare is named bare, one written by a path in full (live-verified).
            throw new RuntimeException(SqlCompilationError.doesNotExist("Stream",
                sourceParts.length == 1 ? sourceQualifiedName : sourceSchema.qualifiedName(sourceObject)));
        }
        final Stream source = sourceSchema.getStream(sourceObject);
        requireOwnedStreamSource(source, sourceQualifiedName);
        try {
            final Schema schema = resolveSchemaFromQualifiedName(streamQualifiedName);
            schema.rejectNameHeldByOtherKind(streamName, RelationKind.STREAM, false);
            refuseTakenName(ctx.or_replace() == null && !ifNotExists, schema.hasStreamExact(streamName),
                streamParts);
            checkCreatePrivilege(Privilege.CREATE_STREAM, schema);
            // The clone reads the same table as its source, recorded as read from where the clone lives; a table
            // stream whose table is gone, or that a clone made lost, has none to give it (live-verified).
            final Schema sourceHome = StreamSources.homeOf(catalog, source);
            final Table sourceTable = StreamSources.sourceOf(catalog, sourceHome, source);
            if (source.getSourceType() == StreamSourceType.TABLE && sourceTable == null) {
                throw new RuntimeException("SQL compilation error: \n Table must be present to create/clone stream");
            }
            final Stream clone = new Stream(streamName, source.getSourceTableName(), source.getSourceType(),
                source.getStreamType(), source.isShowInitialRows());
            if (sourceTable != null) {
                clone.setSourceTableName(StreamSources.spelled(schema, StreamSources.holderOf(catalog, sourceTable),
                    sourceTable.getName()));
                clone.bindSourceTable(sourceTable);
            }
            clone.setBaseTableNames(source.getBaseTableNames());
            clone.setComment(source.getComment());
            clone.inheritOffset(source);
            // OR REPLACE replaces the stream of EXACTLY this name: "s" and S are two streams.
            if (ctx.or_replace() != null && schema.hasStreamExact(streamName)) {
                schema.dropStream(streamName);
            }
            clone.setOwner(catalog.currentRoleForOwner());
            schema.addStream(clone);
            logger.trace("Cloned stream {} from {}", streamName, sourceQualifiedName);
        } catch (final RuntimeException e) {
            handleIfNotExists(ifNotExists, e, "object", streamParts);
            logger.debug("Stream already exists (IF NOT EXISTS): {}", streamName);
        }
        return null;
    }

    private Object handleCreateStream(final FrostlakeParser.CreateStatementContext ctx, final boolean ifNotExists) {
        if (ctx.CLONE() != null) {
            return handleCloneStream(ctx, ifNotExists);
        }
        final String[] streamParts = queryExecutor.createdNameParts(ctx);
        final String streamQualifiedName = QualifiedName.join(streamParts);
        // The name as the parse tree canonicalises it: unquoted folds to upper case, a quoted name keeps its own.
        final String streamName = extractObjectName(streamQualifiedName);
        final boolean orReplace = ctx.or_replace() != null;
        // COPY GRANTS copies from the object being replaced or cloned, so a plain create has no source
        // to copy from. A stream's refusal carries a second sentence the table's and the view's do not.
        if (!ctx.copyGrants().isEmpty() && !orReplace) {
            throw new RuntimeException(SqlCompilationError.of(
                "Invalid operation COPY GRANTS without specifying source object."
                    + " Please use either OR REPLACE or CLONE."));
        }
        final String[] writtenSourceParts = queryExecutor.resolveObjectNameParts(ctx.streamSource().objectName());
        final String sourceName = QualifiedName.join(writtenSourceParts);

        // The kind of source: a table (an event table and an external table are ones), a view, a stage's
        // directory table, or a dynamic table.
        final FrostlakeParser.StreamSourceKindContext kind = ctx.streamSourceKind();
        final StreamSourceType sourceType = kind.VIEW() != null ? StreamSourceType.VIEW
            : kind.STAGE() != null ? StreamSourceType.STAGE
            : kind.DYNAMIC() != null ? StreamSourceType.DYNAMIC_TABLE : StreamSourceType.TABLE;

        // Parse qualified source name; a table or a view the current schema does not hold is looked for along
        // the session's SEARCH_PATH.
        final String[] sourceParts = kind.STAGE() != null ? writtenSourceParts
            : QualifiedName.parse(queryExecutor.searchPathQualified(sourceName)).parts();
        final Schema sourceSchema;
        final String sourceObjectName;

        if (sourceParts.length == 1) {
            sourceSchema = resolveCurrentSchema();
            sourceObjectName = sourceParts[0];
        } else if (sourceParts.length == 2) {
            final String schemaName = sourceParts[0];
            sourceObjectName = sourceParts[1];
            final String dbName = catalog.getCurrentDatabase();
            sourceSchema = catalog.getDatabase(dbName).getSchema(schemaName);
        } else if (sourceParts.length == 3) {
            sourceObjectName = sourceParts[2];
            sourceSchema = catalog.getDatabase(sourceParts[0]).getSchema(sourceParts[1]);
        } else {
            throw new RuntimeException("Invalid qualified name: " + sourceName);
        }
        final String sourceQualified = sourceSchema.getDatabaseName() + "." + sourceSchema.getName() + "."
            + sourceObjectName;

        boolean appendOnly = false;
        boolean showInitialRows = false;
        boolean insertOnly = false;
        if (ctx.streamOptions() != null) {
            for (final FrostlakeParser.StreamOptionContext optionCtx : ctx.streamOptions().streamOption()) {
                if (optionCtx.APPEND_ONLY() != null) {
                    appendOnly = optionCtx.booleanValue().TRUE() != null;
                } else if (optionCtx.SHOW_INITIAL_ROWS() != null) {
                    showInitialRows = optionCtx.booleanValue().TRUE() != null;
                } else {
                    insertOnly = optionCtx.booleanValue().TRUE() != null;
                }
            }
        }

        // Validate that the source object exists and is of the kind named
        View sourceView = null;
        Table sourceTable = null;
        DynamicTable sourceDynamicTable = null;
        if (kind.EXTERNAL() != null) {
            // An external table takes an INSERT_ONLY stream alone; an ordinary table is no external table
            // (live-verified).
            if (!sourceSchema.hasTable(sourceObjectName)) {
                throw new RuntimeException(SqlCompilationError.doesNotExist("External table", sourceQualified));
            }
            final Table external = sourceSchema.getTable(sourceObjectName);
            if (external.getExternalMetadata() == null) {
                throw new RuntimeException(SqlCompilationError.objectOfOtherType("TABLE", "EXTERNAL_TABLE"));
            }
            if (!insertOnly) {
                throw new RuntimeException("Streams on External Tables or Iceberg tables with an external catalog"
                    + " must have INSERT_ONLY set to true.");
            }
            sourceTable = external;
        } else if (sourceType == StreamSourceType.STAGE) {
            final Stage stage = sourceSchema.getStage(sourceObjectName);
            if (!stage.isDirectoryEnabled()) {
                throw new RuntimeException("DIRECTORY not enabled for the stage " + stage.getName());
            }
            if (ctx.streamPoint() != null) {
                throw new RuntimeException(SqlCompilationError.inline(
                    "Time travel not supported for stream creation on stages."));
            }
            if (insertOnly) {
                throw new RuntimeException("Streams on directories cannot have INSERT_ONLY set to true.");
            }
            if (appendOnly) {
                throw new RuntimeException("Streams on directories cannot have APPEND_ONLY set to true.");
            }
            if (showInitialRows) {
                throw new RuntimeException("Streams on directories cannot have SHOW_INITIAL_ROWS set to true.");
            }
        } else if (sourceType == StreamSourceType.DYNAMIC_TABLE) {
            if (!sourceSchema.hasDynamicTable(sourceObjectName)) {
                if (sourceSchema.hasTable(sourceObjectName)) {
                    throw new RuntimeException(SqlCompilationError.objectOfOtherType("TABLE", "DYNAMIC_TABLE"));
                }
                throw new RuntimeException(SqlCompilationError.doesNotExist("Dynamic table", sourceQualified));
            }
            sourceDynamicTable = sourceSchema.getDynamicTable(sourceObjectName);
            if (sourceDynamicTable.isInteractive()) {
                throw new RuntimeException(InteractiveTables.refusal("CREATE STREAM", sourceObjectName));
            }
            // A table its every refresh rewrites whole has no changes to track, append-only or not (live-verified).
            if (sourceDynamicTable.refreshesFull()) {
                throw new RuntimeException("Change tracking is not supported on dynamic tables with 'FULL' REFRESH_MODE"
                    + " unless the Dynamic Table has FROZEN WHERE constraint specified.");
            }
            if (appendOnly) {
                throw new RuntimeException("Change tracking of type APPEND_ONLY is not supported on dynamic tables.");
            }
        } else if (sourceType == StreamSourceType.TABLE) {
            if (kind.EVENT() != null && !sourceSchema.hasTable(sourceObjectName)) {
                throw new RuntimeException(SqlCompilationError.doesNotExist("Event table", sourceQualified));
            }
            if (!sourceSchema.hasTable(sourceObjectName)
                    && InteractiveDynamicTables.holds(sourceSchema, sourceObjectName)) {
                throw new RuntimeException(InteractiveTables.refusal("CREATE STREAM", sourceObjectName));
            }
            if (!sourceSchema.hasTable(sourceObjectName) && sourceSchema.hasDynamicTable(sourceObjectName)) {
                throw new RuntimeException(SqlCompilationError.objectOfOtherType("DYNAMIC_TABLE", "TABLE"));
            }
            if (!sourceSchema.hasTable(sourceObjectName) && writtenSourceParts.length == 1) {
                // A source written bare is named bare, where one written by a path is named in full.
                throw new RuntimeException(SqlCompilationError.doesNotExist("Table", sourceObjectName));
            }
            // Check if table exists
            final Table table = sourceSchema.getTable(sourceObjectName);
            if (table == null) {
                throw new RuntimeException(SqlCompilationError.doesNotExist("Table", sourceName));
            }
            if (table.getExternalMetadata() != null) {
                // An external table is named as one where a table is asked for (live-verified).
                throw new RuntimeException(SqlCompilationError.objectOfOtherType("EXTERNAL_TABLE",
                    kind.EVENT() != null ? "EVENT_TABLE" : "TABLE"));
            }
            if (kind.EVENT() != null && !table.isEventTable()) {
                throw new RuntimeException(SqlCompilationError.objectOfOtherType("TABLE", "EVENT_TABLE"));
            }
            if (table.isInteractive()) {
                // An interactive table takes no stream (documented).
                throw new RuntimeException(InteractiveTables.refusal("CREATE STREAM", table));
            }
            // An Iceberg table an external catalog manages has no rows here for a stream to follow.
            IcebergTableMetadata.requireReadable(table);
            // A stream reads its table: SELECT on it is asked of the role that creates the stream.
            queryExecutor.requirePrivilege(Privilege.SELECT, "TABLE", writtenSourceParts.length == 1
                ? QualifiedName.join(table.getName())
                : QualifiedName.join(sourceSchema.getDatabaseName(), sourceSchema.getName(), table.getName()), "Table");
            if (!table.isChangeTracking()) {
                queryExecutor.requireChangeTrackingAllowed(
                    new String[] {sourceSchema.getDatabaseName(), sourceSchema.getName(), table.getName()});
            }
            sourceTable = table;
        } else {
            // Check if view exists. Snowflake words this one specifically — live-verified on a real
            // account: CREATE STREAM s ON VIEW non_existent_view fails "SQL compilation
            // error: View 'NON_EXISTENT_VIEW' does not exist or not authorized." — so the lookup is
            // guarded rather than letting the catalog's generic "View does not exist: x" surface.
            if (!sourceSchema.hasView(sourceObjectName) && sourceSchema.hasTable(sourceObjectName)
                    && sourceSchema.getTable(sourceObjectName).getExternalMetadata() != null) {
                throw new RuntimeException(SqlCompilationError.objectOfOtherType("EXTERNAL_TABLE", "VIEW"));
            }
            if (!sourceSchema.hasView(sourceObjectName)) {
                throw new RuntimeException(SqlCompilationError.doesNotExistAsSpelled("View",
                    sourceObjectName.toUpperCase(Locale.ROOT)));
            }
            sourceView = sourceSchema.getView(sourceObjectName);
        }
        // A view whose query change tracking cannot follow is refused in the account's words first, ahead of any
        // shape this engine's view streams do not take (see ChangeTrackedQuery).
        if (sourceType == StreamSourceType.VIEW) {
            final String untracked = ChangeTrackedQuery.streamRefusal(catalog, queryExecutor.getFunctionRegistry(),
                sourceSchema.getDatabaseName(), sourceSchema.getName(), sourceView);
            if (untracked != null) {
                throw new RuntimeException(untracked);
            }
        }
        // Resolve a view stream's base table(s) up front (outside the creation try) so ineligible
        // views are always rejected instead of being swallowed by IF NOT EXISTS handling. Change
        // capture on the stream matches DML against these base tables (one per UNION ALL branch).
        final List<String> viewBaseTables = sourceType == StreamSourceType.VIEW
            ? queryExecutor.resolveViewStreamBaseTables(sourceView, sourceSchema) : null;
        if (insertOnly && viewBaseTables != null && !viewBaseTables.isEmpty()) {
            // A view names the first table it reads and itself, fully qualified (live-verified layout).
            throw new RuntimeException("SQL compilation error: line 0 at position -1:\nChange tracking of type "
                + "INSERT_ONLY is not supported on queries with 'TABLE' inside views, saw '"
                + catalog.resolveTable(viewBaseTables.get(0)).getName() + "'. (inside view '" + sourceQualified + "').");
        }
        if (insertOnly && kind.EXTERNAL() == null) {
            throw new RuntimeException("Streams of type INSERT_ONLY can only be created on external tables or "
                + "Iceberg tables with an external catalog integration.");
        }
        if (sourceView != null) {
            requireViewStreamSource(sourceView, sourceSchema, writtenSourceParts.length == 1, viewBaseTables);
        }

        try {
            final StreamType type = kind.EXTERNAL() != null ? StreamType.INSERT_ONLY
                : appendOnly ? StreamType.APPEND_ONLY : StreamType.STANDARD;
            // A stream on a stage or a dynamic table names its source fully, the way SHOW STREAMS reports it.
            final String recordedSource = sourceType == StreamSourceType.STAGE
                || sourceType == StreamSourceType.DYNAMIC_TABLE ? sourceQualified : sourceName;
            final Stream stream = new Stream(streamName, recordedSource, sourceType, type, showInitialRows);
            if (viewBaseTables != null) {
                stream.setBaseTableNames(viewBaseTables);
            }

            final String comment = extractCommentFromList(ctx.commentClause());
            if (comment != null) {
                stream.setComment(comment);
            }
            if (ctx.tagList() != null) {
                InlineTags.apply(stream, ctx.tagList(), queryExecutor);
            }

            final Schema schema = resolveSchemaFromQualifiedName(streamQualifiedName);
            // A name another kind of relation holds, and for a plain create a stream of the name, are refused
            // before the privilege to create one is asked (live-verified).
            schema.rejectNameHeldByOtherKind(streamName, RelationKind.STREAM, false);
            refuseTakenName(!orReplace && !ifNotExists, schema.hasStreamExact(streamName), streamParts);
            checkCreatePrivilege(Privilege.CREATE_STREAM, schema);
            // A table or view source is recorded as read from where the STREAM lives, so it names the same object
            // whatever the reading session's context; a table stream is bound to its table itself (StreamSources).
            if (sourceTable != null) {
                stream.setSourceTableName(StreamSources.spelled(schema, sourceSchema, sourceTable.getName()));
                stream.bindSourceTable(sourceTable);
            } else if (sourceView != null) {
                stream.setSourceTableName(StreamSources.spelled(schema, sourceSchema, sourceView.getName()));
                // The tables the view reads, read where the view lives, are the stream's (StreamSources).
                stream.bindBaseTables(StreamSources.viewBases(catalog, sourceSchema, viewBaseTables));
            }
            // The starting point is resolved before anything changes: a point live refuses creates nothing.
            final StreamStart start = new StreamStart(queryExecutor, catalog);
            if (sourceTable != null) {
                // Creating a stream enables change tracking on its base table implicitly (SHOW TABLES
                // flips change_tracking OFF→ON), live-verified — and it stays on after the stream goes, and
                // even when the stream's starting point is then refused.
                sourceTable.setChangeTracking(true);
                start.forTable(stream, sourceTable, sourceQualified, ctx.streamPoint(), showInitialRows);
            } else if (sourceDynamicTable != null) {
                start.forDynamicTable(stream, sourceSchema, sourceDynamicTable, ctx.streamPoint(), showInitialRows);
            } else if (sourceView != null) {
                // A stream on a view turns change tracking on for the view, for the views below it and for the
                // tables it reads (live-verified), each read where the view lives. A table of another database is
                // read there meanwhile by its queries: a statement that holds its own database alone takes the
                // engine before it changes anything.
                if (readsAnotherDatabase(StreamSources.viewBases(catalog, sourceSchema, viewBaseTables),
                        queryExecutor.viewStreamInnerViews(sourceView, sourceSchema), sourceSchema.getDatabaseName())) {
                    EngineDemand.demand();
                }
                sourceView.setChangeTracking(true);
                for (final View inner : queryExecutor.viewStreamInnerViews(sourceView, sourceSchema)) {
                    inner.setChangeTracking(true);
                }
                final List<Table> viewTables = StreamSources.viewBases(catalog, sourceSchema, viewBaseTables);
                if (viewTables != null) {
                    for (final Table baseTable : viewTables) {
                        baseTable.setChangeTracking(true);
                    }
                } else {
                    for (final String baseTable : viewBaseTables) {
                        catalog.resolveTable(baseTable).setChangeTracking(true);
                    }
                }
                start.forView(stream, viewBaseTables, ctx.streamPoint(), showInitialRows);
            }
            if (orReplace) {
                queryExecutor.requireOwnershipToReplace("STREAM", streamParts);
                // OR REPLACE replaces the stream of EXACTLY this name: "s" and S are two streams.
                if (schema.hasStreamExact(streamName)) {
                    schema.dropStream(streamName);
                }
            }
            final CreationGrants grantsOfNew = FutureGrants.ofNew(catalog, "STREAM", schema, stream.getName());
            stream.setOwner(grantsOfNew.owner());
            schema.addStream(stream);
            grantsOfNew.apply();

            logger.trace("Created stream: {} on {} {}", streamName, sourceType, sourceName);
        } catch (final RuntimeException e) {
            handleIfNotExists(ifNotExists, e, "object", streamParts);
            logger.debug("Stream already exists (IF NOT EXISTS): {}", streamName);
        }
        return null;
    }

    /**
     * Refuse a stream on a view the creating role may not read or may not start tracking: SELECT on the view is asked,
     * as SELECT on a table is for a stream on the table, and where change tracking is still off on the view, on a
     * view below it or on a table it reads, the role must be allowed to turn it on there (documented: only a role
     * owning the view and its underlying tables creates the first stream on it). Nothing is asked before every check
     * passes, so a refused stream leaves change tracking as it found it.
     *
     * @param view       the view
     * @param home       the schema the view lives in
     * @param bare       whether the statement writes the view's name alone, as a refusal of a hidden one spells it
     * @param baseTables the names of the tables the view reads, as its query writes them
     */
    private void requireViewStreamSource(final View view, final Schema home, final boolean bare,
                                         final List<String> baseTables) {
        final String[] viewParts = {home.getDatabaseName(), home.getName(), view.getName()};
        queryExecutor.requirePrivilege(Privilege.SELECT, "VIEW", bare ? QualifiedName.join(view.getName())
            : QualifiedName.join(viewParts), "View");
        if (!view.isChangeTracking()) {
            queryExecutor.requireChangeTrackingAllowed(viewParts);
        }
        for (final View inner : queryExecutor.viewStreamInnerViews(view, home)) {
            final Schema innerHome = viewHolder(inner);
            if (!inner.isChangeTracking() && innerHome != null) {
                queryExecutor.requireChangeTrackingAllowed(
                    new String[] {innerHome.getDatabaseName(), innerHome.getName(), inner.getName()});
            }
        }
        final List<Table> tables = baseTables == null ? null : StreamSources.viewBases(catalog, home, baseTables);
        if (tables == null) {
            return;
        }
        for (final Table table : tables) {
            final Schema tableHome = StreamSources.holderOf(catalog, table);
            if (!table.isChangeTracking() && tableHome != null) {
                queryExecutor.requireChangeTrackingAllowed(
                    new String[] {tableHome.getDatabaseName(), tableHome.getName(), table.getName()});
            }
        }
    }

    /** The schema holding a view, matched by identity, or null when none holds it. */
    private Schema viewHolder(final View view) {
        for (final Database database : catalog.getAllDatabases()) {
            for (final Schema schema : database.getAllSchemas()) {
                if (schema.hasView(view.getName()) && schema.getView(view.getName()) == view) {
                    return schema;
                }
            }
        }
        return null;
    }

        public Object handleAlterStatement(final FrostlakeParser.AlterStatementContext ctx) {
        if (ctx.VIEW() != null && ctx.MATERIALIZED() != null) {
            return handleAlterMaterializedView(ctx);
        } else if (ctx.DYNAMIC() != null && ctx.TABLE() != null) {
            return handleAlterDynamicTable(ctx);
        } else if (ctx.SEQUENCE() != null) {
            return handleAlterSequence(ctx);
        } else if (ctx.FILE() != null && ctx.FORMAT() != null) {
            return infraHandler.handleAlterFileFormat(ctx);
        } else if (ctx.FUNCTION() != null) {
            return handleAlterRoutine(ctx, true);
        } else if (ctx.PROCEDURE() != null) {
            return handleAlterRoutine(ctx, false);
        }
        // handleAlterStatement only handles the targets the visitor routes here (MATERIALIZED VIEW /
        // DYNAMIC TABLE / SEQUENCE / FILE FORMAT / FUNCTION / PROCEDURE); any other is a programming error.
        throw new RuntimeException("Unsupported ALTER target in handleAlterStatement");
    }

    /** Whether an ALTER sets a routine's packages, of its own or of its artifact repository. */
    private static boolean altersPackages(final FrostlakeParser.RoutineAlterActionContext action) {
        if (action.packagesClause() != null) {
            return true;
        }
        for (final FrostlakeParser.RoutineSetPropertyContext property : action.routineSetProperty()) {
            if (!property.identifier().isEmpty()
                    && ClauseWords.isWord(property.identifier(0).getStart(), "ARTIFACT_REPOSITORY_PACKAGES")) {
                return true;
            }
        }
        return false;
    }

    private Object handleAlterRoutine(final FrostlakeParser.AlterStatementContext ctx, final boolean isFunction) {
        requireSignatureForm(ctx);
        if (altersPackages(ctx.routineAlterAction())) {
            throw new RuntimeException("Unsupported feature 'ALTER " + (isFunction ? "FUNCTION" : "PROCEDURE")
                + " SET PACKAGES'.");
        }
        // A secrets list naming a variable twice is refused before the routine is looked up.
        for (final FrostlakeParser.RoutineSetPropertyContext property
                : ctx.routineAlterAction().routineSetProperty()) {
            if (property.routineSecretList() != null) {
                RoutineEnvironments.refuseRepeatedSecret(property.routineSecretList());
            }
        }
        final String qualifiedName = getText(ctx.qualifiedName());
        // The simple name comes from the parse tree's last identifier part — never by re-splitting
        // the flattened text, which breaks a quoted name containing a dot.
        final String[] nameParts = qualifiedNameParts(ctx.qualifiedName());
        final String name = nameParts[nameParts.length - 1];
        final Schema schema;
        final SqlObject routine;
        try {
            schema = resolveSchemaFromQualifiedName(qualifiedName);
            routine = alteredRoutine(ctx, schema, name, isFunction);
        } catch (final RuntimeException e) {
            if (ctx.if_exists() != null) {
                return null;
            }
            throw e;
        }
        final FrostlakeParser.RoutineAlterActionContext action = ctx.routineAlterAction();
        if (action.RENAME() == null) {
            queryExecutor.requireRoutinePrivilege(Privilege.MODIFY, schema, routine);
        }
        if (action.RENAME() != null) {
            final String[] newParts = qualifiedNameParts(action.qualifiedName(0));
            final String newSimple = newParts[newParts.length - 1];
            final Schema destination = renameDestination(schema, newParts, isFunction);
            destination.requireCreatable(isFunction ? Privilege.CREATE_FUNCTION : Privilege.CREATE_PROCEDURE);
            if (isFunction) {
                queryExecutor.refuseHiddenFunction(destination, newSimple, ((Function) routine).getParameters());
            } else {
                queryExecutor.refuseHiddenProcedure(destination, newSimple, ((Procedure) routine).getParameters());
            }
            // A routine of that name already carrying this signature holds it, the routine itself
            // included: live refuses ALTER FUNCTION f() RENAME TO f (live-verified).
            if (isFunction
                ? destination.hasFunctionSignature(newSimple, ((Function) routine).getParameters())
                : destination.hasProcedureSignature(newSimple, ((Procedure) routine).getParameters())) {
                // The name that is taken is worded as the statement wrote it.
                throw namedAsWritten(new NameTakenException(RoutineSignatures.alreadyExists(newSimple)), newParts);
            }
            // Nor may a routine of the other kind hold the new name with this signature (live-verified).
            destination.requireNotHeldByOtherKind(isFunction, newSimple, isFunction
                ? ((Function) routine).getParameters() : ((Procedure) routine).getParameters());
            // A renamed routine is created under its new name: the schema it lands in is asked for the privilege
            // to create one, once the name is found free (live-verified).
            checkCreatePrivilege(isFunction ? Privilege.CREATE_FUNCTION : Privilege.CREATE_PROCEDURE, destination);
            // Nor may the new name hold an overload this one would compete with for some call (live-verified).
            if (isFunction) {
                destination.requireUnambiguousFunction(newSimple, ((Function) routine).getParameters());
            } else {
                destination.requireUnambiguousProcedure(newSimple, ((Procedure) routine).getParameters());
            }
            final List<Parameter> parameters = isFunction
                ? ((Function) routine).getParameters() : ((Procedure) routine).getParameters();
            final String grantedBefore = GrantNames.routine(schema, routine.getName(), parameters);
            if (isFunction) {
                schema.removeFunction((Function) routine);
                routine.setName(newSimple);
                destination.addFunction((Function) routine);
                if (((Function) routine).isAggregate()) {
                    catalog.noteAggregateFunction(newSimple);
                }
            } else {
                schema.removeProcedure((Procedure) routine);
                routine.setName(newSimple);
                destination.addProcedure((Procedure) routine);
            }
            // The overload's privileges go with it, its signature unchanged (GrantNames).
            GrantNames.renamed(catalog, isFunction ? "FUNCTION" : "PROCEDURE", grantedBefore,
                GrantNames.routine(destination, newSimple, parameters));
        } else if (action.executeAsClause() != null) {
            // A procedure's rights mode is changed in place; a function has none.
            if (isFunction) {
                throw new RuntimeException("Unsupported invocation type for function.");
            }
            ((Procedure) routine).setExecuteAs(CreateRoutineHandler.executeAsText(action.executeAsClause()));
        } else if (action.SECURE() != null) {
            requireFunctionSecure(ctx, action, isFunction);
            ((Function) routine).setSecure(action.SET() != null);
        } else if (action.TAG() != null) {
            // A tag is set and unset on a routine as it is anywhere else, and changes nothing else
            // about it (live-verified).
            for (int i = 0; i < action.qualifiedName().size(); i++) {
                final Tag tag = TagActions.tag(action.qualifiedName(i), catalog);
                if (action.SET() != null) {
                    final String value = SqlStringLiterals.decode(action.STRING_LITERAL(i).getText());
                    TagValues.requireAllowed(tag, value);
                    TagAssignments.set(routine, tag, value);
                } else {
                    TagAssignments.unset(routine, tag);
                }
            }
            logger.trace("Tag changed on routine: {}", qualifiedName);
        } else if (!action.routineSetProperty().isEmpty()) {
            // A repeated property is taken, the last one winning, as the account takes it.
            for (final FrostlakeParser.RoutineSetPropertyContext property : action.routineSetProperty()) {
                applyRoutineProperty(routine, property, isFunction);
            }
        } else if (!action.routineUnsetProperty().isEmpty()) {
            for (final FrostlakeParser.RoutineUnsetPropertyContext property : action.routineUnsetProperty()) {
                unsetRoutineProperty(routine, property, isFunction);
            }
        }
        // Every ALTER is DDL on the routine, a rename and a tag included: its LAST_ALTERED moves.
        routine.markDdl(catalog.currentUserForDdl());
        return null;
    }

    /** The routine an ALTER names, by its exact canonical name: the overload its written signature picks. */
    private SqlObject alteredRoutine(final FrostlakeParser.AlterStatementContext ctx, final Schema schema,
                                     final String name, final boolean isFunction) {
        final List<DataType> argumentTypes = new ArrayList<>();
        if (ctx.routineSignature() != null) {
            for (final FrostlakeParser.RoutineSignatureItemContext item : ctx.routineSignature().routineSignatureItem()) {
                argumentTypes.add(WrittenSignatureType.of(columnParser.parseDataType(item.dataTypeName(), item.typeParameters()),
                    item.typeParameters() != null));
            }
        }
        return isFunction
            ? schema.getFunctionByWrittenSignature(name, argumentTypes)
            : schema.getProcedureByWrittenSignature(name, argumentTypes);
    }

    /**
     * The argument list an ALTER FUNCTION or PROCEDURE writes. RENAME TO takes arguments as a CREATE writes
     * them, a name and a default included, so {@code ALTER FUNCTION f1(x INT) RENAME TO f2} renames f1(INT), and
     * a required argument after an optional one is refused before the routine is looked up:
     * {@code required argument Y cannot follow optional argument X}, at the required one. Every other action
     * takes the types alone, so a named argument there is a syntax error at its type, as a default written
     * {@code :=} is under RENAME. The list itself is
     * required: ALTER FUNCTION f RENAME TO g is a syntax error at RENAME, reported alone (live-verified).
     */
    private void requireSignatureForm(final FrostlakeParser.AlterStatementContext ctx) {
        if (ctx.LPAREN() == null) {
            final Token action = ctx.routineAlterAction().getStart();
            throw new RuntimeException(SqlCompilationError.of("syntax error line " + action.getLine()
                + " at position " + action.getCharPositionInLine() + " unexpected '" + action.getText() + "'."));
        }
        if (ctx.routineSignature() == null) {
            return;
        }
        final boolean rename = ctx.routineAlterAction().RENAME() != null;
        String optional = null;
        for (final FrostlakeParser.RoutineSignatureItemContext item : ctx.routineSignature().routineSignatureItem()) {
            if (item.identifier() == null) {
                continue;
            }
            if (item.dataTypeName() == null) {
                throw new RuntimeException(SqlCompilationError.of(
                    "Unsupported data type '" + getText(item.identifier()) + "'."));
            }
            if (!rename || item.COLON_EQ() != null) {
                final Token type = item.dataTypeName().getStart();
                throw new RuntimeException(SqlCompilationError.of("syntax error line " + type.getLine()
                    + " at position " + type.getCharPositionInLine() + " unexpected '" + type.getText() + "'."));
            }
            final String argument = getText(item.identifier());
            if (item.DEFAULT() != null) {
                optional = argument;
            } else if (optional != null) {
                final Token at = item.identifier().getStart();
                throw new RuntimeException(SqlCompilationError.at(at.getLine(), at.getCharPositionInLine(),
                    "required argument " + argument + " cannot follow optional argument " + optional));
            }
        }
    }

    /**
     * SECURE is a FUNCTION's property. A procedure's ALTER has no such action on the account: SET SECURE
     * ends where the word does - the refusal is the syntax error the parser gives at the end of the
     * statement - and UNSET SECURE names a property a procedure does not have (live-verified).
     */
    private void requireFunctionSecure(final FrostlakeParser.AlterStatementContext ctx,
                                       final FrostlakeParser.RoutineAlterActionContext action,
                                       final boolean isFunction) {
        if (isFunction) {
            return;
        }
        if (action.UNSET() != null) {
            // Unsetting it reads as a property a procedure does not have (live-verified).
            throw ParameterRegistry.invalidProperty("SECURE", "PROCEDURE");
        }
        final Token last = ctx.getStop();
        throw new RuntimeException(SqlCompilationError.of("syntax error line " + last.getLine()
            + " at position " + (last.getCharPositionInLine() + last.getText().length())
            + " unexpected '<EOF>'."));
    }

    /** COMMENT is kept, and so is a parameter the routine lists; any other name is not a property. */
    private void applyRoutineProperty(final SqlObject routine,
                                      final FrostlakeParser.RoutineSetPropertyContext property,
                                      final boolean isFunction) {
        if (property.COMMENT() != null) {
            routine.setComment(extractStringLiteral(property.STRING_LITERAL()));
            return;
        }
        if (property.routineSecretList() != null) {
            requireHandlerRoutine(routine, "SECRETS", isFunction);
            environmentOf(routine, isFunction).setSecrets(
                new RoutineEnvironments(catalog, queryExecutor).secrets(property.routineSecretList()));
            return;
        }
        if (property.routineIntegrationList() != null) {
            requireHandlerRoutine(routine, "EXTERNAL_ACCESS_INTEGRATIONS", isFunction);
            environmentOf(routine, isFunction).setExternalAccessIntegrations(
                new RoutineEnvironments(catalog, queryExecutor).integrations(property.routineIntegrationList()));
            return;
        }
        final String name = getText(property.identifier(0)).toUpperCase(Locale.ROOT);
        if ("COMMENT".equals(name) && property.literal() != null
                && property.literal().DOLLAR_QUOTED_STRING() != null) {
            // A comment written between dollar signs is the comment all the same.
            final String written = property.literal().DOLLAR_QUOTED_STRING().getText();
            routine.setComment(written.substring(2, written.length() - 2));
            return;
        }
        RoutineParameters.requireLevel(name, isFunction);
        requireRoutineProperty(name, isFunction);
        if (property.literal() == null) {
            // A word: a level's name, or the reserved word ALL.
            RoutineParameters.setWord(ownParametersOf(routine, isFunction), name,
                property.valueWord != null ? property.valueWord.getText() : property.valueName.getText());
            return;
        }
        RoutineParameters.set(ownParametersOf(routine, isFunction), name, property.literal());
    }

    /** The parameters set on a routine itself, which an ALTER changes in place. */
    private static ObjectParameters ownParametersOf(final SqlObject routine, final boolean isFunction) {
        return isFunction ? ((Function) routine).getOwnParameters() : ((Procedure) routine).getOwnParameters();
    }

    /** A SQL routine's secrets and integrations are no property an ALTER takes (live-verified). */
    private static void requireHandlerRoutine(final SqlObject routine, final String property,
                                              final boolean isFunction) {
        final String language = isFunction ? ((Function) routine).getLanguage() : ((Procedure) routine).getLanguage();
        if (language == null || "SQL".equalsIgnoreCase(language)) {
            throw new RuntimeException(SqlCompilationError.invalidPropertyFor(property,
                isFunction ? "FUNCTION" : "PROCEDURE"));
        }
    }

    /** What a routine is given to run with, which an ALTER changes in place. */
    private static RoutineEnvironment environmentOf(final SqlObject routine, final boolean isFunction) {
        return isFunction ? ((Function) routine).getEnvironment() : ((Procedure) routine).getEnvironment();
    }

    /** The UNSET side of the same rule. */
    private void unsetRoutineProperty(final SqlObject routine,
                                      final FrostlakeParser.RoutineUnsetPropertyContext property,
                                      final boolean isFunction) {
        if (property.COMMENT() != null) {
            routine.setComment(null);
            return;
        }
        if (property.EXTERNAL_ACCESS_INTEGRATIONS() != null) {
            requireHandlerRoutine(routine, "EXTERNAL_ACCESS_INTEGRATIONS", isFunction);
            environmentOf(routine, isFunction).setExternalAccessIntegrations(null);
            return;
        }
        if ("SECRETS".equals(getText(property.identifier()).toUpperCase(Locale.ROOT))) {
            // Taken, and the secrets stay as they were (live-verified).
            requireHandlerRoutine(routine, "SECRETS", isFunction);
            return;
        }
        final String name = getText(property.identifier()).toUpperCase(Locale.ROOT);
        requireRoutineProperty(name, isFunction);
        ownParametersOf(routine, isFunction).unset(name);
    }

    /** Refuse a name that is not a property of a routine at all, in the account's own words. */
    private void requireRoutineProperty(final String name, final boolean isFunction) {
        if (RoutineParameters.takes(name, isFunction)) {
            return;
        }
        throw new RuntimeException(SqlCompilationError.of("invalid property '" + name
            + "' for '" + (isFunction ? "FUNCTION" : "PROCEDURE") + "'"));
    }

    /**
     * Whether a name reaches a materialized view. A schema or a database that is not there reaches none.
     *
     * @param parts the name's parts
     * @return whether the view is there
     */
    public boolean materializedViewExists(final String[] parts) {
        final Schema schema;
        try {
            schema = dynamicTableSchema(parts);
        } catch (final RuntimeException missing) {
            return false;
        }
        return schema != null && parts.length <= 3 && schema.hasMaterializedView(parts[parts.length - 1]);
    }

    /**
     * The schema holding the materialized view a name finds (see {@link #materializedViewExists}).
     *
     * @param parts the name's parts
     * @return the schema
     */
    public Schema materializedViewHome(final String[] parts) {
        return dynamicTableSchema(parts);
    }

    private Object handleAlterMaterializedView(final FrostlakeParser.AlterStatementContext ctx) {
        final String qualifiedName = queryExecutor.alterTargetName(ctx);
        final String[] parts = queryExecutor.alterTargetNameParts(ctx);

        final Schema schema;
        final String mvName;

        schema = catalog.requireOwningSchema(QualifiedName.of(parts));
        mvName = parts[parts.length - 1];

        final MaterializedView mv = schema.getMaterializedView(mvName);
        final FrostlakeParser.MaterializedViewActionContext action = ctx.materializedViewAction();

        if (action.RECLUSTER() != null) {
            recluster(mv, action.SUSPEND() != null);
        } else if (action.clusterByClause() != null) {
            mv.setClusterKeys(MaterializedViewKeys.read(action.clusterByClause().expressionList(),
                mv.getResolvedColumns(), this, queryExecutor), ClusteringKeySpelling.written(
                action.clusterByClause().clusterKeyOrder(), action.clusterByClause().expressionList()));
            mv.setReclusterSuspended(false);
        } else if (action.CLUSTERING() != null) {
            // Dropping the key of a view that has none is no fault (live-verified).
            mv.setClusterKeys(null);
        } else if (action.SUSPEND() != null) {
            mv.setSuspended(true);
            logger.trace("Suspended materialized view: {}", qualifiedName);
        } else if (action.RESUME() != null) {
            // A view resumes over the body it was created with: one that no longer compiles is refused as the
            // body is, and stays as it was. Resuming lifts the mark a SUSPEND left, and the one a column's type or
            // nullability left; a view whose base table lost or renamed a column stays invalid (live-verified).
            queryExecutor.compileMaterializedView(mv, qualifiedName);
            mv.setSuspended(false);
            MaterializedViewValidity.resumed(mv);
            logger.trace("Resumed materialized view: {}", qualifiedName);
        } else if (action.RENAME() != null) {
            // Renaming an object needs OWNERSHIP of it, as replacing or dropping it does.
            queryExecutor.requireOwnership("MATERIALIZED_VIEW", parts, null);
            renameMaterializedView(schema, mv, qualifiedNameParts(action.qualifiedName()));
            logger.trace("Renamed materialized view {}", qualifiedName);
        } else if (action.SECURE() != null) {
            mv.setSecure(action.SET() != null);
        } else if (!action.viewSetItem().isEmpty()) {
            // Judged before the view was looked for; of a COMMENT written twice the last one stands (live-verified).
            AlteredViewProperties.judgeSet(action.viewSetItem(), true, mv.getName(), getOriginalText(ctx));
            if (AlteredViewProperties.setsComment(action.viewSetItem())) {
                mv.setComment(AlteredViewProperties.commentOf(action.viewSetItem()));
                logger.trace("Set comment on materialized view: {}", qualifiedName);
            }
        } else if (!action.propertyName().isEmpty()) {
            if (AlteredViewProperties.judgeUnset(action.propertyName(),
                    action.COMMA().isEmpty() ? null : action.COMMA(0).getSymbol(), true, mv.getName(),
                    getOriginalText(ctx))) {
                mv.setComment(null);
                logger.trace("Unset comment on materialized view: {}", qualifiedName);
            }
        }

        return null;
    }

    /** The schema a dynamic table's name places it in: its own parts, else the session's database and schema. */
    private Schema dynamicTableSchema(final String[] parts) {
        return catalog.requireOwningSchema(QualifiedName.of(parts));
    }

    /**
     * The dynamic table a name reaches.
     *
     * @throws RuntimeException the does-not-exist refusal when there is none
     */
    public DynamicTable resolveDynamicTable(final String[] parts) {
        return dynamicTableSchema(parts).getDynamicTable(parts[parts.length - 1]);
    }

    /**
     * The dynamic table a name reaches, or null when its schema holds none of that name or is not there.
     *
     * @param parts the name's parts
     * @return the dynamic table, or null
     */
    public DynamicTable findDynamicTable(final String[] parts) {
        final Schema schema;
        try {
            schema = dynamicTableSchema(parts);
        } catch (final RuntimeException missing) {
            return null;
        }
        final String name = parts[parts.length - 1];
        return schema != null && schema.hasDynamicTable(name) ? schema.getDynamicTable(name) : null;
    }

    /**
     * ALTER DYNAMIC TABLE … RENAME TO: the table takes its new name where that name places it - the session's
     * schema, a schema of the session's database, or one named in full - with what was granted on it and the
     * streams that read it. Its query goes on reading the names it read where the table was defined. A name
     * a table or a view holds there, the dynamic table's own included, is refused (live-verified).
     *
     * @param parts  the dynamic table's name
     * @param target the new name's parts
     */
    public void renameDynamicTable(final String[] parts, final String[] target) {
        final Schema schema = dynamicTableSchema(parts);
        final DynamicTable dt = schema.getDynamicTable(parts[parts.length - 1]);
        if (target.length < 3 && catalog.getCurrentDatabase() == null) {
            throw NoCurrentDatabaseRefusal.naming("RENAME");
        }
        final String targetDatabase = target.length == 3 ? target[0] : catalog.getCurrentDatabase();
        final String targetSchema = target.length == 3 ? target[1]
            : target.length == 2 ? target[0] : catalog.getCurrentSchema();
        final String newName = target[target.length - 1];
        final Schema destination = catalog.getDatabase(targetDatabase).getSchema(targetSchema);
        queryExecutor.refuseHiddenName("DYNAMIC_TABLE", destination, target, false, null);
        queryExecutor.requireCreatePrivilege(dt.isInteractive() ? Privilege.CREATE_INTERACTIVE_TABLE
            : Privilege.CREATE_DYNAMIC_TABLE, "SCHEMA", new String[] {targetDatabase, targetSchema});
        if (destination.relationKindOf(newName) != null) {
            throw namedAsWritten(new NameTakenException(SqlCompilationError.of(
                "Object '" + SqlIdentifiers.spellCanonical(newName) + "' already exists.")), target);
        }
        final String was = schema.getDatabaseName() + "." + schema.getName() + "." + dt.getName();
        final List<Stream> streams = queryExecutor.getStreamManager() == null ? new ArrayList<Stream>()
            : queryExecutor.getStreamManager().streamsOver(StreamSourceType.DYNAMIC_TABLE, was);
        final String grantedBefore = schema.qualifiedName(dt.getName());
        if (destination != schema) {
            dt.keepDefinitionHome(schema.getDatabaseName(), schema.getName());
        }
        schema.dropDynamicTable(dt.getName());
        dt.setName(newName);
        destination.addDynamicTable(dt);
        for (final Stream stream : streams) {
            stream.setSourceTableName(destination.getDatabaseName() + "." + destination.getName() + "." + newName);
        }
        GrantNames.renamed(catalog, "DYNAMIC_TABLE", grantedBefore, destination.qualifiedName(newName));
        dt.markDdl(catalog.currentUserForDdl());
        logger.trace("Renamed dynamic table {} to {}", was, destination.qualifiedName(newName));
    }

    /**
     * ALTER TABLE over a dynamic table (live-verified): its comment, its clustering key and its reclustering are a
     * dynamic table's to change through ALTER TABLE as well; a column the key reads keeps its name, {@code Cannot
     * rename column 'A' which belongs to a clustering key}; a SWAP is refused naming the other table's kind; every
     * other action is refused as one a dynamic table does not take, {@code Object found is of type 'DYNAMIC_TABLE',
     * not specified type 'TABLE'.}
     *
     * @param dt     the dynamic table the name finds
     * @param action what the statement does
     */
    /** Pauses or resumes a materialized view's reclustering: only a clustered view has any, as a table's. */
    private static void recluster(final MaterializedView mv, final boolean suspend) {
        if (mv.getClusterKeys().isEmpty()) {
            // The refusal is the table's own (live-verified).
            throw new RuntimeException("Table '" + mv.getName().toUpperCase(Locale.ROOT) + "' is not clustered\n");
        }
        mv.setReclusterSuspended(suspend);
    }

    /**
     * Renames a materialized view, whichever statement names it: ALTER MATERIALIZED VIEW, ALTER TABLE or ALTER VIEW
     * (live-verified). A new name written with a path places the view in the schema it names, and a bare one in the
     * session's schema, as a created name is placed: a view of another schema renamed to a bare name MOVES. A name a
     * relation there holds — the view's own included — is refused as written, and the schema is then asked for the
     * privilege to create a materialized view.
     *
     * @param schema the view's schema
     * @param mv     the view
     * @param target the new name, part by part
     */
    public void renameMaterializedView(final Schema schema, final MaterializedView mv, final String[] target) {
        final String newName = target[target.length - 1];
        final Schema destination = target.length == 1
            ? (catalog.getCurrentDatabase() == null || catalog.getCurrentSchema() == null ? schema
                : catalog.databaseExact(catalog.getCurrentDatabase()).schemaExact(catalog.getCurrentSchema()))
            : catalog.databaseExact(target.length == 3 ? target[0] : catalog.getCurrentDatabase())
                .schemaExact(target[target.length - 2]);
        refuseTakenName(true, destination.relationKindOf(newName) != null, target);
        checkCreatePrivilege(Privilege.CREATE_MATERIALIZED_VIEW, destination);
        // Re-key the schema map (drop old, add under new name) — otherwise the MV stays
        // findable only by its old name. Mirrors Catalog.renameTable's drop/rename/add.
        final String grantedBefore = schema.qualifiedName(mv.getName());
        schema.dropMaterializedView(mv.getName());
        mv.rename(newName);
        destination.addMaterializedView(mv);
        GrantNames.renamed(catalog, "MATERIALIZED_VIEW", grantedBefore, destination.qualifiedName(mv.getName()));
    }

    /**
     * ALTER TABLE over a materialized view (live-verified): the view takes the clustering actions — CLUSTER BY, DROP
     * CLUSTERING KEY, SUSPEND and RESUME RECLUSTER — and RENAME TO, as ALTER MATERIALIZED VIEW gives them. A search
     * optimization is {@code Invalid object type: 'MV0'}, a parameter set on it {@code Insufficient privileges to
     * operate on materialized_view 'MV0'.}, and any other action is refused by the view's kind.
     *
     * @param parts  the view's name, part by part
     * @param action what the statement does
     */
    public void alterMaterializedViewAsTable(final String[] parts, final FrostlakeParser.TableActionContext action) {
        final Schema schema = materializedViewHome(parts);
        final MaterializedView mv = schema.getMaterializedView(parts[parts.length - 1]);
        if (action.RECLUSTER() != null) {
            recluster(mv, action.SUSPEND() != null);
        } else if (action.CLUSTER() != null && action.expressionList() != null) {
            mv.setClusterKeys(MaterializedViewKeys.read(action.expressionList(), mv.getResolvedColumns(), this,
                queryExecutor), ClusteringKeySpelling.written(action.clusterKeyOrder(), action.expressionList()));
            mv.setReclusterSuspended(false);
        } else if (action.DROP() != null && action.CLUSTERING() != null) {
            mv.setClusterKeys(null);
        } else if (action.RENAME() != null && action.wholeObjectName() != null) {
            renameMaterializedView(schema, mv, queryExecutor.resolveWholeObjectNameParts(action.wholeObjectName()));
        } else if (action.ADD() != null && action.SEARCH() != null) {
            throw new RuntimeException(SqlCompilationError.of("Invalid object type: '" + mv.getName() + "'"));
        } else if (setsTableParameter(action)) {
            throw new RuntimeException(SqlAccessControlError.insufficientPrivileges("materialized_view",
                mv.getName()));
        } else {
            throw new RuntimeException(SqlCompilationError.objectOfOtherType("MATERIALIZED_VIEW", "TABLE"));
        }
        mv.markDdl(catalog.currentUserForDdl());
    }

    /** Whether an ALTER TABLE … SET names a parameter among its properties. */
    private static boolean setsTableParameter(final FrostlakeParser.TableActionContext action) {
        for (final FrostlakeParser.TableSetPropertyContext property : action.tableSetProperty()) {
            if (ParameterRegistry.isTableParameter(ParameterRegistry.canonical(property.propertyName().getText()))) {
                return true;
            }
        }
        return false;
    }

    public void alterDynamicTableAsTable(final DynamicTable dt, final FrostlakeParser.TableActionContext action) {
        if (dt.isInteractive()) {
            InteractiveTables.refuseColumnChange(dt.getName(), action);
        }
        if (action.SWAP() != null) {
            throw new RuntimeException(SqlCompilationError.objectOfOtherType("TABLE", "DYNAMIC_TABLE"));
        }
        if (action.RECLUSTER() != null) {
            if (dt.getClusterKeys().isEmpty()) {
                // The sentence ends with a newline, as the plain table's does.
                throw new RuntimeException("Table '" + dt.getName() + "' is not clustered\n");
            }
            dt.setReclusterSuspended(action.SUSPEND() != null);
        } else if (action.CLUSTER() != null && action.expressionList() != null) {
            dt.setClusterKeys(ClusteringKeySpelling.keys(action.expressionList()),
                ClusteringKeySpelling.written(action.clusterKeyOrder(), action.expressionList()));
        } else if (action.CLUSTERING() != null) {
            dt.setClusterKeys(new ArrayList<String>());
        } else if (action.SET() != null && action.COMMENT() != null && action.STRING_LITERAL() != null) {
            dt.setComment(extractStringLiteral(action.STRING_LITERAL()));
        } else if (action.tableUnsetProperties() != null && unsetsCommentAlone(action.tableUnsetProperties())) {
            dt.setComment(null);
        } else if (action.RENAME() != null && action.COLUMN() != null
                && keyReads(dt, SqlIdentifiers.canonical(action.identifier(0)))) {
            throw new RuntimeException("Cannot rename column '" + SqlIdentifiers.canonical(action.identifier(0))
                + "' which belongs to a clustering key\n");
        } else {
            throw new RuntimeException(SqlCompilationError.objectOfOtherType(
                dt.isInteractive() ? "INTERACTIVE_TABLE" : "DYNAMIC_TABLE", "TABLE"));
        }
        dt.markDdl(catalog.currentUserForDdl());
    }

    /** Whether an UNSET names the COMMENT alone. */
    private static boolean unsetsCommentAlone(final FrostlakeParser.TableUnsetPropertiesContext unset) {
        for (final FrostlakeParser.PropertyNameContext key : unset.propertyName()) {
            if (!"COMMENT".equalsIgnoreCase(key.getText())) {
                return false;
            }
        }
        return true;
    }

    /** Whether a dynamic table's clustering key reads a column. */
    private static boolean keyReads(final DynamicTable dt, final String column) {
        for (final String key : dt.getClusterKeys()) {
            if (ExpressionColumns.reads(key, column)) {
                return true;
            }
        }
        return false;
    }

    private Object handleAlterDynamicTable(final FrostlakeParser.AlterStatementContext ctx) {
        final String qn = queryExecutor.alterTargetName(ctx);
        DynamicTableProperties.rejectUntakeable(ctx.dynamicTableAction());
        final String[] parts = queryExecutor.alterTargetNameParts(ctx);
        final Schema schema = dynamicTableSchema(parts);
        final String dtName = parts[parts.length - 1];
        final FrostlakeParser.DynamicTableActionContext action = ctx.dynamicTableAction();
        if (action.RECLUSTER() != null && !schema.hasDynamicTable(dtName)) {
            // A table that is not there is refused as a table here, as the ALTER TABLE form's is (live-verified).
            throw new RuntimeException(SqlCompilationError.doesNotExist("Table", schema.qualifiedName(dtName)));
        }
        if (!schema.hasDynamicTable(dtName) && schema.relationKindOf(dtName) == RelationKind.TABLE) {
            // A plain table under the name is told apart from no table at all (live-verified).
            throw new RuntimeException(SqlCompilationError.objectOfOtherType("TABLE", "DYNAMIC_TABLE"));
        }
        final DynamicTable dt = schema.getDynamicTable(dtName);
        if (dt.isInteractive()) {
            // An interactive table that refreshes itself is altered under its own kind.
            throw new RuntimeException(SqlCompilationError.objectOfOtherType("INTERACTIVE_TABLE", "DYNAMIC_TABLE"));
        }

        if (action.RECLUSTER() != null) {
            // Only a table with a clustering key reclusters, as for a plain table.
            if (dt.getClusterKeys().isEmpty()) {
                // The sentence ends with a newline, as the ALTER TABLE form's does.
                throw new RuntimeException("Table '" + dt.getName() + "' is not clustered\n");
            }
            dt.setReclusterSuspended(action.SUSPEND() != null);
            logger.trace("{} reclustering of dynamic table: {}", action.SUSPEND() != null ? "Suspended" : "Resumed", qn);
        } else if (action.clusterByClause() != null) {
            dt.setClusterKeys(ClusteringKeySpelling.keys(action.clusterByClause().expressionList()),
                ClusteringKeySpelling.written(action.clusterByClause().clusterKeyOrder(),
                    action.clusterByClause().expressionList()));
        } else if (action.CLUSTERING() != null) {
            dt.setClusterKeys(new ArrayList<String>());
        } else if (action.SWAP() != null) {
            swapDynamicTables(schema, dt, action.qualifiedName());
            logger.trace("Swapped dynamic table {} with {}", qn, getText(action.qualifiedName()));
        } else if (action.SUSPEND() != null) {
            schedule(dt, false);
            logger.trace("Suspended dynamic table: {}", qn);
        } else if (action.RESUME() != null) {
            schedule(dt, true);
            logger.trace("Resumed dynamic table: {}", qn);
        } else if (action.REFRESH() != null) {
            return refresh(schema, dt);
        } else if (action.SET() != null) {
            for (final FrostlakeParser.DynamicTableSettingContext setting : action.dynamicTableSetting()) {
                applyDynamicTableSetting(dt, setting);
            }
        } else if (action.UNSET() != null) {
            for (final FrostlakeParser.DynamicTablePropertyContext property : action.dynamicTableProperty()) {
                unsetDynamicTableProperty(dt, dtName, property);
            }
        }
        return null;
    }

    /** Resumes or suspends a dynamic table's refreshes on the schedule. */
    void schedule(final DynamicTable dt, final boolean resumed) {
        dt.setState(resumed ? State.RUNNING : State.SUSPENDED);
        dt.setSchedulingState(resumed ? "ACTIVE" : "SUSPENDED");
        dt.setLastSuspendedOn(resumed ? null : StatementClock.instant());
    }

    /**
     * Refreshes a dynamic table by hand, the tables it reads first, and answers what the statement does.
     *
     * @param schema the table's schema
     * @param dt     the table
     * @return the statement's row (see {@link #refreshResult})
     */
    ResultSet refresh(final Schema schema, final DynamicTable dt) {
        // What the refresh holds is what a listing counts from now on, and what the next refresh compares.
        final DynamicTableRefreshOutcome outcome = queryExecutor.refreshDynamicTableManually(schema, dt);
        logger.trace("Refreshed dynamic table: {}", dt.getName());
        // The table refreshed is the one the statement names, which a swap may have made another meanwhile.
        return refreshResult(schema.qualifiedName(outcome.getRefreshed().getName()), outcome.getChanged(),
            outcome.getRefreshedCount(), outcome.getRefreshed().getLastRefreshedTime());
    }

    /**
     * What ALTER DYNAMIC TABLE … REFRESH answers: the table, what the refresh changed — {@code No new data}, or
     * the rows it inserted, copied and deleted — how many dynamic tables it refreshed, and the moment its data is as
     * of: the statement's instant, or for a table refreshed after the statement let the engine go for a refresh
     * before it, the moment that refresh looked at its input.
     */
    private static ResultSet refreshResult(final String name, final long[] changed, final int refreshedCount,
                                           final Instant dataTime) {
        final List<ResultSetColumn> columns = Arrays.asList(
            new ResultSetColumn("dt_name", StringType.VARCHAR),
            new ResultSetColumn("statistics", StringType.VARCHAR),
            new ResultSetColumn("refreshed_dt_count", new NumericType("NUMBER", 9, 0)),
            new ResultSetColumn("data_timestamp", ShowResultHelpers.CREATED_ON));
        final String statistics = changed == null ? "No new data" : "{\"insertedRows\":" + changed[0]
            + ",\"copiedRows\":" + changed[1] + ",\"deletedRows\":" + changed[2] + "}";
        final List<Row> rows = new ArrayList<>();
        rows.add(new Row(Arrays.<Object>asList(name, statistics, Long.valueOf(refreshedCount),
            ShowResultHelpers.createdOn(dataTime != null ? dataTime : StatementClock.instant()))));
        return new ResultSet(columns, rows);
    }

    /**
     * ALTER DYNAMIC TABLE ... SWAP WITH: the two dynamic tables exchange their names, and with them their places,
     * each keeping its own definition, settings and history.
     */
    private void swapDynamicTables(final Schema schema, final DynamicTable dt,
                                   final FrostlakeParser.QualifiedNameContext otherName) {
        final String[] otherParts = qualifiedNameParts(otherName);
        final Schema otherSchema = dynamicTableSchema(otherParts);
        final DynamicTable other = otherSchema.getDynamicTable(otherParts[otherParts.length - 1]);
        // The swap needs OWNERSHIP of both dynamic tables (documented); the altered one's is asked by the caller.
        queryExecutor.requireOwnership("DYNAMIC_TABLE", otherParts, null);
        if (other == dt) {
            return;
        }
        final String name = dt.getName();
        schema.dropDynamicTable(name);
        otherSchema.dropDynamicTable(other.getName());
        dt.setName(other.getName());
        other.setName(name);
        otherSchema.addDynamicTable(dt);
        schema.addDynamicTable(other);
    }

    private void applyDynamicTableSetting(final DynamicTable dt,
                                          final FrostlakeParser.DynamicTableSettingContext setting) {
        final String name = setting.dynamicTableProperty().getText().toUpperCase(Locale.ROOT);
        if ("TARGET_LAG".equals(name) && setting.DOWNSTREAM() != null) {
            dt.setTargetLag("DOWNSTREAM");
        } else if ("TARGET_LAG".equals(name) && setting.STRING_LITERAL() != null
                && TargetLag.parses(extractStringLiteral(setting.STRING_LITERAL()))) {
            dt.setTargetLag(TargetLag.canonicalize(extractStringLiteral(setting.STRING_LITERAL())));
        } else if ("WAREHOUSE".equals(name) && setting.identifier() != null) {
            final String warehouse = getText(setting.identifier());
            if (!catalog.hasWarehouseExact(warehouse)) {
                // Live's sentence for a warehouse, which has no "not authorized" half (live-verified).
                throw new RuntimeException("Warehouse '" + warehouse + "' does not exist.");
            }
            dt.setWarehouse(warehouse);
        } else if ("COMMENT".equals(name) && setting.STRING_LITERAL() != null) {
            dt.setComment(extractStringLiteral(setting.STRING_LITERAL()));
        } else if ("COMMENT".equals(name) && setting.parenOptionList() != null) {
            // A list of properties is taken, the comment holding the parser's word for it.
            dt.setComment(ListValues.PROPERTY_LIST);
        } else if ("DATA_RETENTION_TIME_IN_DAYS".equals(name) && setting.INTEGER_LITERAL() != null
                && setting.MINUS() == null) {
            dt.setDataRetentionDays(WrittenInteger.ofParameter(setting.INTEGER_LITERAL().getText(), name));
        } else if (DynamicTableParameters.takes(name)) {
            DynamicTableParameters.set(dt, name, setting);
        } else {
            final String written = setting.getText().substring(setting.dynamicTableProperty().getText().length() + 1);
            throw new RuntimeException(SqlCompilationError.of(
                "invalid value '" + SqlStringLiterals.decode(written) + "' for property '" + name + "'"));
        }
    }

    /**
     * UNSET on a dynamic table: the comment, the retention and the parameters it set go back to what it inherits, a
     * target lag cannot be left without a value, and the warehouse cannot be unset at all (live-verified).
     */
    private void unsetDynamicTableProperty(final DynamicTable dt, final String dtName,
                                           final FrostlakeParser.DynamicTablePropertyContext property) {
        final String name = property.getText().toUpperCase(Locale.ROOT);
        if ("TARGET_LAG".equals(name)) {
            throw new RuntimeException(SqlCompilationError.of("invalid value 'null' for property 'TARGET_LAG'"));
        }
        if ("WAREHOUSE".equals(name)) {
            throw new RuntimeException(SqlCompilationError.inline(
                "cannot unset property 'WAREHOUSE' for '" + dtName + "'"));
        }
        if ("COMMENT".equals(name)) {
            dt.setComment(null);
        } else if ("DATA_RETENTION_TIME_IN_DAYS".equals(name)) {
            dt.unsetDataRetentionDays();
        } else if (DynamicTableParameters.takes(name)) {
            DynamicTableParameters.unset(dt, name);
        }
    }

    private Object handleAlterSequence(final FrostlakeParser.AlterStatementContext ctx) {
        final String qualifiedName = getText(ctx.qualifiedName());
        final String[] parts = qualifiedNameParts(ctx.qualifiedName());
        // The names it sets or unsets are judged before the sequence is looked up (live-verified).
        CreatedObjectProperties.judgeSequenceAlterNames(ctx.sequenceAction());

        final Schema schema;
        final Sequence sequence;
        try {
            schema = catalog.requireOwningSchema(QualifiedName.of(parts));
            sequence = schema.getSequenceExact(parts[parts.length - 1]);
        } catch (final RuntimeException absent) {
            // IF EXISTS forgives the sequence's absence, and nothing the action itself refuses.
            if (ctx.if_exists() != null) {
                return null;
            }
            throw absent;
        }
        final FrostlakeParser.SequenceActionContext action = ctx.sequenceAction();
        if (action.RENAME() == null) {
            queryExecutor.requireToAlter("SEQUENCE",
                new String[] {schema.getDatabaseName(), schema.getName(), sequence.getName()});
        }
        if (CreatedObjectProperties.namesSequenceParameter(action)) {
            throw new RuntimeException(SqlAccessControlError.insufficientPrivileges("sequence", sequence.getName()));
        }

        if (action.RENAME() != null) {
            renameSequence(schema, sequence, qualifiedNameParts(action.qualifiedName()));
        } else if (action.UNSET() != null) {
            if (action.propertyName().size() > 1) {
                throw new RuntimeException(SqlCompilationError.of("duplicate property 'COMMENT';"));
            }
            sequence.setComment(null);
        } else {
            alterSequenceProperties(sequence, action.sequenceAlterOption());
            logger.trace("Altered sequence {}", qualifiedName);
        }
        // Every ALTER is DDL on the sequence, a rename included: its LAST_ALTERED moves.
        sequence.markDdl();

        return null;
    }

    /**
     * ALTER SEQUENCE's properties, judged whole before any is applied (live-verified). A step or a comment written
     * twice is {@code duplicate property 'SEQUENCE_INCREMENT';} or {@code 'COMMENT';}. START is no property of an
     * existing sequence, {@code invalid property 'SEQUENCE_START' for 'SEQUENCE'}; a step of zero is
     * {@code invalid value '0' for property 'SEQUENCE_INCREMENT'}; and a sequence that serves its values out of
     * order cannot be put back in order, {@code Invalid operation ALTER NOORDER SEQUENCE TO ORDER}. A comment set
     * to NULL is no comment.
     */
    private void alterSequenceProperties(final Sequence sequence,
                                         final List<FrostlakeParser.SequenceAlterOptionContext> options) {
        boolean steps = false;
        boolean comments = false;
        for (final FrostlakeParser.SequenceAlterOptionContext option : options) {
            if (option.INCREMENT() != null && steps) {
                throw new RuntimeException(SqlCompilationError.of("duplicate property 'SEQUENCE_INCREMENT';"));
            }
            // A comment given as a word reads as a property named COMMENT, still the comment.
            final boolean comment = option.COMMENT() != null || option.propertyName() != null;
            if (comment && comments) {
                throw new RuntimeException(SqlCompilationError.of("duplicate property 'COMMENT';"));
            }
            steps = steps || option.INCREMENT() != null;
            comments = comments || comment;
        }
        for (final FrostlakeParser.SequenceAlterOptionContext option : options) {
            if (option.START() != null) {
                throw new RuntimeException(SqlCompilationError.of("invalid property 'SEQUENCE_START' for 'SEQUENCE'"));
            }
            if (option.INCREMENT() != null && sequenceStep(option) == 0) {
                throw new RuntimeException(
                    SqlCompilationError.of("invalid value '0' for property 'SEQUENCE_INCREMENT'"));
            }
            if (option.ORDER() != null && !sequence.isOrder()) {
                throw new RuntimeException(SqlCompilationError.of("Invalid operation ALTER NOORDER SEQUENCE TO ORDER"));
            }
        }
        for (final FrostlakeParser.SequenceAlterOptionContext option : options) {
            if (option.INCREMENT() != null) {
                sequence.setIncrement(sequenceStep(option));
            } else if (option.NOORDER() != null) {
                sequence.setOrder(false);
            } else if (option.propertyName() != null && option.parenOptionList() != null) {
                // A list of properties is taken, the comment holding the parser's word for it (live-verified).
                sequence.setComment(ListValues.PROPERTY_LIST);
            } else if (option.propertyName() != null) {
                sequence.setComment(option.copyOptionValue() != null ? option.copyOptionValue().getText() : null);
            } else if (option.COMMENT() != null) {
                if (option.NULL() != null) {
                    sequence.setComment(null);
                } else if (option.DOLLAR_QUOTED_STRING() != null) {
                    final String raw = option.DOLLAR_QUOTED_STRING().getText();
                    sequence.setComment(raw.substring(2, raw.length() - 2));
                } else {
                    sequence.setComment(extractStringLiteral(option.STRING_LITERAL()));
                }
            }
        }
    }

    /** The step an ALTER SEQUENCE sets. */
    private static long sequenceStep(final FrostlakeParser.SequenceAlterOptionContext option) {
        return WrittenInteger.longOfProperty((option.MINUS() != null ? "-" : "") + option.INTEGER_LITERAL().getText(),
            "SEQUENCE_INCREMENT");
    }

    /**
     * Where ALTER FUNCTION / PROCEDURE … RENAME TO moves the routine: a qualified new name names the schema it
     * moves to (a two-part one a schema of the session's database), and a bare one keeps it in its own schema.
     */
    private Schema renameDestination(final Schema source, final String[] target, final boolean isFunction) {
        if (target.length < 2) {
            return source;
        }
        if (target.length == 2 && catalog.getCurrentDatabase() == null) {
            throw NoCurrentDatabaseRefusal.naming(isFunction ? "CREATE FUNCTION" : "CREATE PROCEDURE");
        }
        final String database = target.length >= 3 ? target[target.length - 3] : catalog.getCurrentDatabase();
        return catalog.databaseExact(database).schemaExact(target[target.length - 2]);
    }

    /**
     * ALTER SEQUENCE … RENAME TO. The new name resolves as a created name does, so an unqualified one names
     * the session's schema and a two-part one a schema of the session's database, and the sequence MOVES there
     * with its value. With no current database either is refused as CREATE SEQUENCE is. A missing schema or
     * database is refused by name, and a name a sequence there already holds, this one included, is refused
     * as written: {@code Object 'OTHER.TAKEN' already exists.} A table of that name is no obstacle
     * (live-verified).
     */
    private void renameSequence(final Schema source, final Sequence sequence, final String[] target) {
        if (target.length < 3 && catalog.getCurrentDatabase() == null) {
            throw NoCurrentDatabaseRefusal.naming("CREATE SEQUENCE");
        }
        final String database = target.length == 3 ? target[0] : catalog.getCurrentDatabase();
        final String schemaName = target.length >= 2 ? target[target.length - 2] : catalog.getCurrentSchema();
        final Schema destination = catalog.databaseExact(database).schemaExact(schemaName);
        final String newName = target[target.length - 1];
        queryExecutor.refuseHiddenName("SEQUENCE", destination, target, false, null);
        if (destination.hasSequenceExact(newName)) {
            final StringBuilder written = new StringBuilder();
            for (final String part : target) {
                written.append(written.length() > 0 ? "." : "").append(SqlIdentifiers.spellCanonical(part));
            }
            throw new RuntimeException(SqlCompilationError.of("Object '" + written + "' already exists."));
        }
        // A renamed sequence is created under its new name: once the name is found free, its schema is asked for
        // CREATE SEQUENCE (live-verified).
        checkCreatePrivilege(Privilege.CREATE_SEQUENCE, destination);
        final String oldName = sequence.getName();
        source.dropSequence(oldName);
        sequence.setName(newName);
        destination.addSequence(sequence);
        GrantNames.renamed(catalog, "SEQUENCE", source.qualifiedName(oldName), destination.qualifiedName(newName));
        logger.trace("Renamed sequence {} to {}", oldName, String.join(".", target));
    }

    public Object handleUseStatement(final FrostlakeParser.UseStatementContext ctx) {
        if (ctx.DATABASE() != null) {
            // A quoted name holding a dot is one part, and names the database it spells.
            final String[] parts = queryExecutor.resolveObjectNameParts(ctx.objectName());
            final String dbName = parts.length == 1 ? parts[0] : QualifiedName.join(parts);
            catalog.useDatabaseReference(dbName);
            logger.trace("Using database: {}", dbName);
        } else if (ctx.SCHEMA() != null) {
            // Parts come from the parse tree (or the IDENTIFIER() value per dotted level): a quoted
            // schema name containing a dot is ONE part, not a database.schema pair.
            final String[] parts = catalog.withoutAccount(queryExecutor.resolveObjectNameParts(ctx.objectName()), 2);
            if (parts.length >= 2 || catalog.getCurrentDatabase() != null) {
                // A schema is entered with USAGE on it, whoever asks.
                queryExecutor.requirePrivilege(Privilege.USAGE, "SCHEMA", parts.length >= 2 ? parts
                    : new String[] {catalog.getCurrentDatabase(), parts[0]}, null);
            }
            catalog.useSchemaReference(parts.length >= 2 ? parts[0] : null, parts[parts.length >= 2 ? 1 : 0]);
            logger.trace("Using schema: {}", String.join(".", parts));
        } else if (ctx.WAREHOUSE() != null) {
            final String warehouseName = queryExecutor.resolveObjectName(ctx.objectName());
            // A warehouse that is not there is refused without its name (live-verified).
            if (!catalog.hasWarehouseExact(warehouseName)) {
                throw new RuntimeException(SqlCompilationError.of(
                    "Object does not exist, or operation cannot be performed."));
            }
            catalog.useWarehouse(warehouseName);
            logger.trace("Using warehouse: {}", warehouseName);
        } else if (ctx.SECONDARY() != null) {
            if (ctx.ALL() != null) {
                catalog.useSecondaryRoles(null);
                logger.trace("Using secondary roles: ALL");
            } else if (ctx.identifier().isEmpty()) {
                // The statement ends where its roles belong (live-verified).
                final Token roles = ctx.ROLES().getSymbol();
                final Token end = ctx.SEMI() == null ? null : ctx.SEMI().getSymbol();
                final int[] shown = LeadingCommentOffset.rebase(roles.getLine(), end != null
                    ? end.getCharPositionInLine() : roles.getCharPositionInLine() + roles.getText().length());
                throw new RuntimeException(SqlCompilationError.of("syntax error line " + shown[0] + " at position "
                    + shown[1] + " unexpected '" + (end != null ? end.getText() : "<EOF>") + "'."));
            } else {
                // USE SECONDARY ROLES r1, r2, … — the roles named replace the ones in use.
                final List<String> named = new ArrayList<String>();
                for (final FrostlakeParser.IdentifierContext role : ctx.identifier()) {
                    named.add(SqlIdentifiers.canonical(role));
                }
                catalog.useSecondaryRoles(named);
                logger.trace("Using secondary roles: {}", named);
            }
        } else if (ctx.ROLE() != null) {
            final String roleName = queryExecutor.resolveObjectName(ctx.objectName());
            catalog.useRole(roleName);
            logger.trace("Using role: {}", roleName);
        } else if (ctx.objectName() != null) {
            // USE <name> with no object kind: one part names a database, two a schema of a database
            // (live-verified); a third part is refused in the account's own sentence.
            final String[] parts = queryExecutor.resolveObjectNameParts(ctx.objectName());
            if (parts.length == 1) {
                catalog.useDatabaseReference(parts[0]);
            } else if (parts.length == 2) {
                catalog.useSchemaReference(parts[0], parts[1]);
            } else {
                throw new RuntimeException(SqlCompilationError.useNameForm());
            }
            logger.trace("Using: {}", String.join(".", parts));
        }
        return null;
    }

    public Object handleUndropStatement(final FrostlakeParser.UndropStatementContext ctx) {
        final Object restored = undrop(ctx);
        // A two-word kind is named with an underscore: Dynamic_table D successfully restored. (live-verified).
        if ((ctx.ICEBERG() != null || ctx.DYNAMIC() != null) && restored == null) {
            final String[] parts = undroppedParts(ctx);
            return StatusResults.of((ctx.ICEBERG() != null ? "Iceberg_table " : "Dynamic_table ")
                + parts[parts.length - 1] + " successfully restored.");
        }
        return restored;
    }

    /**
     * The canonical parts of the name an UNDROP restores: an IDENTIFIER() reference resolved to the name it holds, as
     * any object name is.
     */
    private String[] undroppedParts(final FrostlakeParser.UndropStatementContext ctx) {
        return ctx.undroppedName() != null ? queryExecutor.resolveObjectNameParts(ctx.undroppedName().objectName())
            : qualifiedNameParts(ctx.qualifiedName());
    }

    private Object undrop(final FrostlakeParser.UndropStatementContext ctx) {
        // Every name is matched EXACTLY, as SQL matches a live object: a schema created as "s1" and one created as S1
        // are two (live-verified), and an object dropped from one comes back into that one or nowhere. The container is
        // resolved before the dropped version is taken, and a version the UNDROP cannot put back stays for a later one.
        if (ctx.SESSION() != null || ctx.AUTHENTICATION() != null || ctx.PACKAGES() != null) {
            // No dropped session, authentication or packages policy is kept: a name a policy holds is taken, and any
            // other is refused as the kind no UNDROP restores (live-verified).
            final String[] parts = undroppedParts(ctx);
            final Schema owner = catalog.requireOwningSchema(QualifiedName.of(parts));
            if (owner.policyKindHolding(parts[parts.length - 1]) != null) {
                throw new RuntimeException(SqlCompilationError.of("Object '"
                    + SqlIdentifiers.spellAlreadyCanonicalPath(String.join(".", parts)) + "' already exists."));
            }
            throw new RuntimeException("Unsupported feature 'UNDROP not supported for objects of type "
                + (ctx.SESSION() != null ? "SESSION" : ctx.AUTHENTICATION() != null ? "AUTHENTICATION" : "PACKAGES")
                + "_POLICY'.");
        }
        if (ctx.ALERT() != null) {
            // No dropped alert is kept either: a name an alert holds is taken, and any other is refused as the kind
            // no UNDROP restores (live-verified).
            final String[] parts = undroppedParts(ctx);
            final Schema owner = catalog.requireOwningSchema(QualifiedName.of(parts));
            final String alertName = parts[parts.length - 1];
            if (owner.hasAlertExact(alertName)) {
                throw new RuntimeException(SqlCompilationError.of(
                    "Object '" + SqlIdentifiers.spellCanonical(alertName) + "' already exists."));
            }
            throw new RuntimeException("Unsupported feature 'UNDROP not supported for objects of type ALERT'.");
        }
        if (ctx.DYNAMIC() != null || ctx.TABLE() != null && ctx.ICEBERG() == null && restoresInteractive(ctx)) {
            undropDynamicTable(undroppedParts(ctx), ctx.DYNAMIC() == null);
        } else if (ctx.TABLE() != null) {
            final String[] parts = undroppedParts(ctx);
            final String name = QualifiedName.join(parts);
            final String databaseName = parts.length == 3 ? parts[0] : catalog.getCurrentDatabase();
            final Schema schema = undropSchema(parts);
            final String tableName = parts[parts.length - 1];
            final String fqName = QualifiedName.key(databaseName, schema.getName(), tableName);
            if (schema.tableExact(tableName) != null && catalog.droppedVersions().get("TABLE:" + fqName) == null) {
                // A table holds the name and no dropped one waits under it: the name is taken (live-verified).
                throw new RuntimeException(SqlCompilationError.of(
                    "Object '" + SqlIdentifiers.spellCanonical(tableName) + "' already exists."));
            }
            final DroppedObject dropped = catalog.takeDropped("TABLE:" + fqName);
            if (dropped == null || dropped.getObject() == null) {
                throw new RuntimeException("Table " + tableName + " did not exist or was purged.");
            }
            final Table table = (Table) dropped.getObject();
            requireRestorable("TABLE", table, schema.qualifiedName(tableName), "TABLE:" + fqName, dropped, schema,
                table.isSessionTemporary() ? null : Privilege.CREATE_TABLE);
            if (table.isSessionTemporary() && schema.tableExact(tableName) != null) {
                // A session's temporary table comes back only to a name no table holds, a permanent one it hid
                // included, as any table does (live-verified): the dropped version stays for a later UNDROP.
                catalog.recordDropped("TABLE:" + fqName, dropped);
                throw new RuntimeException(SqlCompilationError.of(
                    "Object '" + SqlIdentifiers.spellCanonical(tableName) + "' already exists."));
            }
            try {
                schema.addTable(table);
            } catch (final RuntimeException taken) {
                // A table of the name exists: the dropped version stays for a later UNDROP.
                catalog.recordDropped("TABLE:" + fqName, dropped);
                throw taken;
            }
            // A version another session's transaction wrote after the drop comes back with what it committed there.
            final String setAside = dropped.getStorageSetAside();
            final String kept = dropped.keptStorageOf(fqName);
            if (setAside != null && queryExecutor.getStorageEngine().restoreRetired(setAside, fqName)) {
                queryExecutor.getTransactionManager().tablesMoved(Collections.singletonMap(setAside, fqName));
            } else if (kept == null || !queryExecutor.getStorageEngine().restoreRetired(kept, fqName)) {
                // The storage that waited with the version comes back, its time-travel history with it; a version
                // that kept only its rows is filled with them.
                queryExecutor.getStorageEngine().createTable(fqName, table);
                refill(queryExecutor.getStorageEngine().getTableStorage(fqName), table, dropped.getRows());
            }
            // So do its stage's files, which waited where a table that took the name meanwhile did not reach them.
            queryExecutor.bringBackStages("TABLE:" + fqName, dropped);
            // UNDROP is a DDL: LAST_DDL and LAST_DDL_BY move to it, and LAST_ALTERED with them.
            table.markDdl(catalog.currentUserForDdl());
            MaterializedViewValidity.baseTableRestored(catalog, databaseName, schema.getName(), table.getName());
            logger.trace("Undropped table: {}", name);
        } else if (ctx.SCHEMA() != null) {
            final String[] parts = undroppedParts(ctx);
            final String name = QualifiedName.join(parts);
            final String databaseName = parts.length == 1 ? catalog.getCurrentDatabase() : parts[0];
            final String schemaName = parts.length == 1 ? parts[0] : parts[1];
            if (databaseName == null) {
                throw NoCurrentDatabaseRefusal.forStatement();
            }
            final Database database = catalog.databaseExact(databaseName);
            if (database != null && database.hasSchemaExact(schemaName)) {
                // A schema of the name exists, and the restored one would replace it: refused before any dropped
                // version is looked for, as for a database (live-verified).
                throw new RuntimeException(SqlCompilationError.of(
                    "Object '" + SqlIdentifiers.spellCanonical(schemaName) + "' already exists."));
            }
            final String key = "SCHEMA:" + QualifiedName.key(databaseName, schemaName);
            final DroppedObject dropped = catalog.takeDropped(key);
            if (dropped == null || dropped.getObject() == null) {
                throw new RuntimeException("Schema " + schemaName + " did not exist or was purged.");
            }
            final Schema restoredSchema = (Schema) dropped.getObject();
            try {
                checkCreatePrivilege(Privilege.CREATE_SCHEMA, ContainerType.DATABASE, databaseName);
                requireRestoredOwnership("SCHEMA", restoredSchema, QualifiedName.join(databaseName, schemaName));
                database.addSchema(restoredSchema);
            } catch (final RuntimeException taken) {
                // A schema of the name exists, or the session may not restore this one: the dropped version stays for
                // a later UNDROP.
                catalog.recordDropped(key, dropped);
                throw taken;
            }
            restoreTableStorage(databaseName, Collections.singletonList(restoredSchema), dropped);
            // So do its tables' and stages' files, which waited where objects that took their names did not reach them.
            queryExecutor.bringBackStages(key, dropped);
            restoredSchema.markDdl(catalog.currentUserForDdl());
            logger.trace("Undropped schema: {}", name);
        } else if (ctx.TAG() != null) {
            final String[] parts = undroppedParts(ctx);
            final String name = QualifiedName.join(parts);
            final String dbName = parts.length == 3 ? parts[0] : catalog.getCurrentDatabase();
            final Schema schema = undropSchema(parts);
            final String tagName = parts[parts.length - 1];
            final String key = "TAG:" + QualifiedName.key(dbName, schema.getName(), tagName);
            final DroppedObject dropped = catalog.takeDropped(key);
            if (dropped == null || dropped.getObject() == null) {
                throw new RuntimeException("Tag " + tagName + " did not exist or was purged.");
            }
            requireRestorable("TAG", (Tag) dropped.getObject(), schema.qualifiedName(tagName), key, dropped, schema,
                Privilege.CREATE_TAG);
            if (hasTagExact(schema, tagName)) {
                // A tag of the name exists, and the restored one would replace it: refused, and the dropped version
                // stays for a later UNDROP.
                catalog.recordDropped(key, dropped);
                throw new RuntimeException(SqlCompilationError.of(
                    "Object '" + SqlIdentifiers.spellCanonical(tagName) + "' already exists."));
            }
            schema.addTag((Tag) dropped.getObject());
            ((Tag) dropped.getObject()).markDdl(catalog.currentUserForDdl());
            logger.trace("Undropped tag: {}", name);
        } else if (ctx.DATABASE() != null) {
            final String name = DatabaseNames.of(
                queryExecutor.resolveObjectNameParts(ctx.undroppedName().objectName()), catalog);
            if (catalog.hasDatabaseExact(name)) {
                // A database of the name exists, and the restored one would replace it, its tables and all: refused
                // before any dropped version is looked for, and a dropped one stays for a later UNDROP
                // (live-verified).
                throw new RuntimeException(SqlCompilationError.of(
                    "Object '" + SqlIdentifiers.spellCanonical(name) + "' already exists."));
            }
            final DroppedObject dropped = catalog.takeDropped("DATABASE:" + name);
            if (dropped == null || dropped.getObject() == null) {
                throw new RuntimeException("Database " + name + " did not exist or was purged.");
            }
            final Database restoredDb = (Database) dropped.getObject();
            try {
                AccountPrivileges.requireOnAccount(queryExecutor, catalog, Privilege.CREATE_DATABASE);
                requireRestoredOwnership("DATABASE", restoredDb, restoredDb.getName());
            } catch (final RuntimeException refused) {
                catalog.recordDropped("DATABASE:" + name, dropped);
                throw refused;
            }
            catalog.restoreDatabase(restoredDb);
            restoreTableStorage(name, restoredDb.getAllSchemas(), dropped);
            queryExecutor.bringBackStages("DATABASE:" + name, dropped);
            restoredDb.markDdl(catalog.currentUserForDdl());
            logger.trace("Undropped database: {}", name);
        }
        return null;
    }

    /**
     * UNDROP DYNAMIC TABLE, and UNDROP TABLE of an interactive table that refreshes itself.
     *
     * @param parts       the name's parts
     * @param interactive whether the statement restores an interactive table
     */
    private void undropDynamicTable(final String[] parts, final boolean interactive) {
        final String name = QualifiedName.join(parts);
        final String databaseName = parts.length == 3 ? parts[0] : catalog.getCurrentDatabase();
        final Schema schema = undropSchema(parts);
        final String tableName = parts[parts.length - 1];
        if (schema.hasDynamicTable(tableName)) {
            throw new RuntimeException(SqlCompilationError.of(
                "Object '" + SqlIdentifiers.spellCanonical(tableName) + "' already exists."));
        }
        final String key = "DYNAMIC TABLE:" + QualifiedName.key(databaseName, schema.getName(), tableName);
        if (!interactive && newestInteractive(key) != null) {
            // An interactive table is restored as a table is, by UNDROP TABLE.
            throw new RuntimeException("Dynamic_table " + tableName + " did not exist or was purged.");
        }
        final DroppedObject dropped = catalog.takeDropped(key);
        if (dropped == null || dropped.getObject() == null) {
            throw new RuntimeException("Dynamic_table " + tableName + " did not exist or was purged.");
        }
        requireRestorable("DYNAMIC_TABLE", (DynamicTable) dropped.getObject(), schema.qualifiedName(tableName),
            key, dropped, schema, interactive ? Privilege.CREATE_INTERACTIVE_TABLE
                : Privilege.CREATE_DYNAMIC_TABLE);
        try {
            schema.addDynamicTable((DynamicTable) dropped.getObject());
        } catch (final RuntimeException taken) {
            // Another kind holds the name: the dropped version stays for a later UNDROP.
            catalog.recordDropped(key, dropped);
            throw taken;
        }
        // UNDROP is a DDL: LAST_DDL and LAST_DDL_BY move to it.
        ((DynamicTable) dropped.getObject()).markDdl(catalog.currentUserForDdl());
        logger.trace("Undropped dynamic table: {}", name);
    }

    /** The version of a dropped dynamic table an UNDROP would bring back, where it is an interactive table; or null. */
    private DroppedObject newestInteractive(final String key) {
        final List<DroppedObject> versions = catalog.droppedVersions().get(key);
        final DroppedObject newest = versions == null || versions.isEmpty() ? null : versions.get(versions.size() - 1);
        return newest != null && newest.getObject() instanceof DynamicTable
            && ((DynamicTable) newest.getObject()).isInteractive() ? newest : null;
    }

    /**
     * Whether an UNDROP TABLE brings back an interactive table that refreshes itself: the version of the name dropped
     * last, among the tables' and these.
     */
    private boolean restoresInteractive(final FrostlakeParser.UndropStatementContext ctx) {
        final String[] parts = undroppedParts(ctx);
        final String databaseName = parts.length == 3 ? parts[0] : catalog.getCurrentDatabase();
        final Schema schema = undropSchema(parts);
        final String key = QualifiedName.key(databaseName, schema.getName(), parts[parts.length - 1]);
        final DroppedObject interactive = newestInteractive("DYNAMIC TABLE:" + key);
        if (interactive == null) {
            return false;
        }
        final List<DroppedObject> tables = catalog.droppedVersions().get("TABLE:" + key);
        return tables == null || tables.isEmpty()
            || interactive.getDroppedOn().isAfter(tables.get(tables.size() - 1).getDroppedOn());
    }

    /**
     * Refuses an UNDROP of a schema's object the session may not make, the dropped version kept for a later one:
     * restoring an object needs the privilege to create its kind in the schema, asked first (live-verified), and
     * OWNERSHIP of it, as dropping it does.
     *
     * @param kind     the object's kind as ownership refusals name it
     * @param object   the dropped object
     * @param fullName its name in full
     * @param key      the key the dropped version is kept under
     * @param dropped  the dropped version, taken already
     * @param schema   the schema it returns to
     * @param create   the privilege creating the kind asks, or null for an object that asks none
     */
    private void requireRestorable(final String kind, final SqlObject object, final String fullName, final String key,
                                   final DroppedObject dropped, final Schema schema, final Privilege create) {
        try {
            if (create != null) {
                checkCreatePrivilege(create, schema);
            }
            requireRestoredOwnership(kind, object, fullName);
        } catch (final RuntimeException refused) {
            catalog.recordDropped(key, dropped);
            throw refused;
        }
    }

    private void requireRestoredOwnership(final String kind, final SqlObject object, final String fullName) {
        final SecurityManager security = queryExecutor.getSecurityManager();
        if (security == null || security.actsAsOwner(object.getOwner())) {
            return;
        }
        throw new RuntimeException(SqlAccessControlError.ownershipRequired(kind, object.getName(),
            security.getSessionContext().getCurrentRole(), fullName));
    }

    /**
     * The schema an UNDROP names its object in, matched EXACTLY: the current one for a bare name, else the one the
     * name spells, in its own database or the current one.
     */
    private Schema undropSchema(final String[] parts) {
        if (parts.length == 1) {
            return resolveCurrentSchema();
        }
        final String databaseName = parts.length == 3 ? parts[0] : catalog.getCurrentDatabase();
        if (databaseName == null) {
            throw NoCurrentDatabaseRefusal.forStatement();
        }
        return catalog.databaseExact(databaseName).schemaExact(parts[parts.length - 2]);
    }

    /** Whether the schema holds a tag of EXACTLY this name. */
    private static boolean hasTagExact(final Schema schema, final String name) {
        for (final Tag tag : schema.getTags()) {
            if (tag.getName().equals(name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Bring back the storage of every table in an UNDROPped schema/database that waited with the version, its
     * time-travel history with it, or re-create it and refill it from the rows snapshotted at drop time (the drop
     * releases storage from the names so they can be reused). A table whose storage already exists is left alone —
     * the name was re-created after the drop and owns it now.
     */
    private void restoreTableStorage(final String databaseName, final List<Schema> schemas,
                                     final DroppedObject dropped) {
        final Map<String, List<Row>> tableRows = dropped.getTableRows();
        if (tableRows == null) {
            return;
        }
        final StorageEngine storage = queryExecutor.getStorageEngine();
        for (final Schema schema : schemas) {
            for (final Table table : schema.getTables()) {
                final String fqn = QualifiedName.key(databaseName, schema.getName(), table.getName());
                if (storage.hasTable(fqn)) {
                    continue;
                }
                // Each table's storage that waited with the version comes back, its time-travel history with it, and so
                // do the changes of a transaction still open that wrote it.
                final String kept = dropped.keptStorageOf(fqn);
                if (kept != null && storage.restoreRetired(kept, fqn)) {
                    queryExecutor.getTransactionManager().tablesMoved(Collections.singletonMap(kept, fqn));
                    continue;
                }
                storage.createTable(fqn, table);
                refill(storage.getTableStorage(fqn), table, tableRows.get(fqn));
            }
            // A permanent table a temporary one hid comes back hidden beneath it.
            for (final Table hidden : schema.getShadowedTables()) {
                final String fqn = QualifiedName.key(databaseName, schema.getName(), hidden.getName());
                if (storage.hasShadowedTable(fqn)) {
                    continue;
                }
                storage.createShadowedTable(fqn, hidden);
                refill(storage.getShadowedTableStorage(fqn), hidden,
                    dropped.getHiddenTableRows() == null ? null : dropped.getHiddenTableRows().get(fqn));
            }
            restoreOwnSessionTables(databaseName, schema, dropped);
        }
    }

    /**
     * Bring the session's own temporary tables that waited with an UNDROPped schema or database back into it, rows and
     * all, where the session that dropped them restores it: no other session reaches them (live-verified: a session's
     * temporary table is back after DROP SCHEMA and UNDROP SCHEMA).
     */
    private void restoreOwnSessionTables(final String databaseName, final Schema schema,
                                         final DroppedObject dropped) {
        final Long session = StatementSession.current();
        if (session == null) {
            return;
        }
        for (final DroppedSessionTable aside : dropped.getSessionTables()) {
            if (!aside.getSchemaName().equals(schema.getName())
                    || !session.equals(aside.getTable().getCreatedInSession())) {
                continue;
            }
            schema.addTable(aside.getTable());
            queryExecutor.getStorageEngine().restoreOwnSessionTable(
                QualifiedName.key(databaseName, schema.getName(), aside.getTable().getName()), aside.getStorage());
        }
    }

    /**
     * Put a restored table's rows back into its new storage. That writes them, yet no statement wrote the table: its
     * last write (LAST_ALTERED, SYSTEM$LAST_CHANGE_COMMIT_TIME) stays the one it had when it was dropped.
     */
    private static void refill(final TableStorage storage, final Table table, final List<Row> rows) {
        if (rows == null) {
            return;
        }
        final Instant lastWrite = table.getLastDataChange();
        final long writes = table.getDataChangeCount();
        for (final Row row : rows) {
            storage.insert(row);
        }
        table.restoreDataChange(lastWrite, writes);
    }

    /**
     * Helper to resolve current schema
     */
    /** Resolve schema from a qualified name (db.schema.object, schema.object, or object). */
    /**
     * When IF NOT EXISTS is specified, suppress ONLY the refusal that the object already exists, and
     * re-throw everything else: a statement live refuses must not become a silent no-op reported as
     * already existing. A TABLE's column list, a SEQUENCE's, FILE FORMAT's or STAGE's options and a
     * FUNCTION's body are all judged before existence on the account, so they refuse even over an existing
     * object; a VIEW and a SCHEMA answer existence first, which their handlers check up front
     * (live-verified). A column, primary-key or constraint sentence that happens to say "already
     * exists" is about the definition, not the object, and is re-thrown too.
     */
    /**
     * A create over a name that is taken names the object as the statement wrote it: by its path when it was
     * written with one, {@code Object 'DB.S.T' already exists.}, each part quoted where it has to be,
     * {@code Object 'DB.S."t"' already exists.} (live-verified for a table and a dynamic table).
     *
     * @param refusal the refusal the create raised
     * @param parts the name's canonical parts as written
     * @return the refusal to raise
     */
    static RuntimeException namedAsWritten(final RuntimeException refusal, final String[] parts) {
        if (refusal instanceof NameTakenException && parts.length > 1) {
            final StringBuilder written = new StringBuilder();
            for (final String part : parts) {
                written.append(written.length() > 0 ? "." : "").append(SqlIdentifiers.spellCanonical(part));
            }
            return new RuntimeException(SqlCompilationError.of("Object '" + written + "' already exists."));
        }
        return refusal;
    }

    /**
     * {@link #handleIfNotExists(boolean, RuntimeException, String)} for a create that words a taken name as the
     * statement wrote it (see {@link #namedAsWritten}).
     *
     * @param ifNotExists whether the statement forgives an object that is there
     * @param e the refusal the create raised
     * @param objectName the object, for the log
     * @param written the name the statement creates
     */
    void handleIfNotExists(final boolean ifNotExists, final RuntimeException e, final String objectName,
                           final FrostlakeParser.QualifiedNameContext written) {
        handleIfNotExists(ifNotExists, e, objectName, ParseTreeText.qualifiedNameParts(written));
    }

    void handleIfNotExists(final boolean ifNotExists, final RuntimeException e, final String objectName,
                           final String[] writtenParts) {
        handleIfNotExists(ifNotExists, namedAsWritten(e, catalog.withoutAccount(writtenParts, 3)), objectName);
    }

    void handleIfNotExists(final boolean ifNotExists, final RuntimeException e, final String objectName) {
        // A routine of the other lifetime holding the signature is no name taken (see SignatureLifetimeConflict).
        if (!ifNotExists || e instanceof SignatureLifetimeConflict) throw e;
        final String msg = e.getMessage() != null ? e.getMessage().toLowerCase(Locale.ROOT) : "";
        // A name another KIND holds is refused whatever IF NOT EXISTS says (live-verified).
        if (!msg.contains("already exists") || msg.contains("already exists as") || msg.contains("column '")
                || msg.contains("primary key") || msg.contains("constraint with")) {
            throw e;
        }
        ConditionalDdlOutcome.createSkipped();
        logger.debug("{} already exists (IF NOT EXISTS)", objectName);
    }

    /** The schema an object's name belongs to, as every statement resolves one (see Catalog.requireOwningSchema). */
    Schema resolveSchemaFromQualifiedName(final String qualifiedName) {
        return catalog.requireOwningSchema(QualifiedName.parse(qualifiedName));
    }

    /** Extract just the object name (last part) from a qualified name, preserving case. */
    String extractObjectName(final String qualifiedName) {
        final String[] parts = QualifiedName.parse(qualifiedName).parts();
        return parts[parts.length - 1];
    }

    Schema resolveCurrentSchema() {
        final String dbName = catalog.getCurrentDatabase();
        final String schemaName = catalog.getCurrentSchema();

        if (dbName == null) {
            throw NoCurrentDatabaseRefusal.forStatement();
        }
        if (schemaName == null) {
            throw NoCurrentDatabaseRefusal.schemaForStatement();
        }

        return catalog.databaseExact(dbName).schemaExact(schemaName);
    }

    /**
     * Helper to resolve fully qualified name
     */
    String resolveFullyQualifiedName(final String qualifiedName) {
        final String[] parts = catalog.withoutAccount(QualifiedName.parse(qualifiedName).parts(), 3);

        if (parts.length == 1) {
            final String dbName = catalog.getCurrentDatabase();
            final String schemaName = catalog.getCurrentSchema();
            if (dbName == null) {
                throw NoCurrentDatabaseRefusal.forStatement();
            }
            if (schemaName == null) {
                throw NoCurrentDatabaseRefusal.withoutSchema("Table", parts[0]);
            }
            return QualifiedName.key(dbName, schemaName, parts[0]);
        } else if (parts.length == 2) {
            final String dbName = catalog.getCurrentDatabase();
            if (dbName == null) {
                throw NoCurrentDatabaseRefusal.forStatement();
            }
            return QualifiedName.key(dbName, parts[0], parts[1]);
        } else if (parts.length == 3) {
            return QualifiedName.key(parts[0], parts[1], parts[2]);
        }

        throw new RuntimeException("Invalid qualified name: " + qualifiedName);
    }

    /**
     * Helper methods for parsing SQL constructs
     */
    String extractWarehouseName(final FrostlakeParser.WarehouseClauseContext ctx) {
        if (ctx.STRING_LITERAL() != null) {
            return extractStringLiteral(ctx.STRING_LITERAL());
        }
        if (ctx.SESSION_VAR_REF() != null) {
            final String varName = ctx.SESSION_VAR_REF().getText().substring(1).toUpperCase(Locale.ROOT);
            final SecurityManager sm = queryExecutor != null ? queryExecutor.getSecurityManager() : null;
            final Object val = sm != null ? sm.getSessionContext().getSessionVariable(varName)
                                    : (queryExecutor != null ? queryExecutor.getSessionVariables().get(varName) : null);
            return val != null ? val.toString() : varName;
        }
        if (ctx.identifier() != null) {
            return getText(ctx.identifier());
        }
        return null;
    }

    String extractRuntimeVersion(final FrostlakeParser.RuntimeVersionClauseContext ctx) {
        if (ctx.STRING_LITERAL() != null) return extractStringLiteral(ctx.STRING_LITERAL());
        if (ctx.FLOAT_LITERAL() != null) return ctx.FLOAT_LITERAL().getText();
        if (ctx.INTEGER_LITERAL() != null) return ctx.INTEGER_LITERAL().getText();
        return null;
    }

    /** A string literal's text, or null where the place holds none, as a session variable holding NULL leaves it. */
    String extractStringLiteral(final TerminalNode node) {
        return node == null ? null : SqlStringLiterals.decode(node.getText());
    }

    /**
     * Copies a schema's rows into its clone: the rows now, or, with a point, the rows each table held then, in the
     * columns it had then (documented). A table that did not exist yet at the point is left out of the clone
     * (documented). The clone is not in the catalog yet, and its rows wait beside it until {@link #storeClonedData}.
     *
     * @param src    the schema cloned
     * @param tgt    its clone
     * @param point  the clone's AT | BEFORE point, or null for now
     * @param cloned the clone's rows, by the storage name each table is to have
     */
    void cloneSchemaData(final Schema src, final Schema tgt, final ClonePoint point,
                         final Map<String, TableStorage> cloned) {
        final String sourceDb = src.getDatabaseName();
        final String sourceSchema = src.getName();
        final StorageEngine storage = queryExecutor.getStorageEngine();

        for (final Table table : tgt.getTables()) {
            final String srcKey = QualifiedName.key(sourceDb, sourceSchema, table.getName());
            final String tgtKey = QualifiedName.key(tgt.getDatabaseName(), tgt.getName(), table.getName());
            // The clone copies the permanent table a temporary one hides, not the temporary table: neither one the
            // engine set beneath its own temporary table nor one the cloning session's temporary table hides, whose
            // rows the session's own lookups would reach first.
            final Table hidden = src.shadowedTable(table.getName());
            final boolean readsHidden = hidden != null && storage.hasShadowedTable(srcKey);
            final TableStorage source = readsHidden ? storage.getShadowedTableStorage(srcKey)
                : storage.getSharedTableStorage(srcKey);
            if (point != null && source != null && QueryExecutor.createdAfter(source, point)) {
                tgt.dropTable(table.getName());
                continue;
            }
            final Table sourceTable = point == null || source == null ? null
                : readsHidden ? hidden : src.heldTable(table.getName());
            final TableVersion version = sourceTable == null ? null
                : queryExecutor.versionAtClonePoint(sourceTable, source, point);
            if (version != null && version.reshapes(sourceTable)) {
                table.restructureAsOf(version.getStructure());
                // A storage made before the clone took its shape starts its history with that shape too.
                table.recordStructure();
            }
            final TableStorage copy = storage.detachedTable(table);
            cloned.put(tgtKey, copy);
            if (source == null) {
                continue;
            }
            final List<Long> ids = new ArrayList<>();
            final List<Row> rows = version == null ? source.scanWithIds(ids) : version.getRows();
            // Each row keeps its source identity (see TableStorage#insertCloned).
            copy.insertCloned(rows, version == null ? ids : version.getRowIds(), source);
        }
        if (point != null) {
            cloneDroppedTables(sourceDb, sourceSchema, tgt, point, cloned);
        }
    }

    /**
     * Gives a cloned schema's rows their tables' names, once the schema is in the catalog.
     *
     * @param tgt    the clone
     * @param cloned its rows, as {@link #cloneSchemaData} left them
     */
    void storeClonedData(final Schema tgt, final Map<String, TableStorage> cloned) {
        for (final Table table : tgt.getTables()) {
            final String key = QualifiedName.key(tgt.getDatabaseName(), tgt.getName(), table.getName());
            final TableStorage rows = cloned.get(key);
            if (rows != null) {
                queryExecutor.getStorageEngine().createTable(key, table, rows);
            }
        }
    }

    /**
     * The tables that stood in a schema at a clone's point but were dropped or replaced since, cloned as they stood
     * then: each from the newest of its dropped versions that stood at the point, its rows read at the point from the
     * history that version keeps, else the rows it held when dropped. A table of the name the clone already holds - one
     * that stood at the point and stands still - is not displaced.
     */
    private void cloneDroppedTables(final String sourceDb, final String sourceSchema, final Schema tgt,
                                    final ClonePoint point, final Map<String, TableStorage> cloned) {
        final StorageEngine storage = queryExecutor.getStorageEngine();
        for (final Map.Entry<String, List<DroppedObject>> entry : catalog.droppedVersions().entrySet()) {
            if (!entry.getKey().startsWith("TABLE:")) {
                continue;
            }
            final String fqn = entry.getKey().substring("TABLE:".length());
            final String[] parts = QualifiedName.parse(fqn).parts();
            if (parts.length != 3 || !parts[0].equals(sourceDb) || !parts[1].equals(sourceSchema)) {
                continue;
            }
            for (int i = entry.getValue().size() - 1; i >= 0; i--) {
                final DroppedObject version = entry.getValue().get(i);
                if (!(version.getObject() instanceof Table)) {
                    continue;
                }
                final Table dropped = (Table) version.getObject();
                if (dropped.isTemporary() || createdAfter(dropped, point) || !droppedAfter(version, point)
                        || tgt.hasTable(dropped.getName())) {
                    continue;
                }
                final Table copy = dropped.copyAs(dropped.getName(), false, dropped.isTransient());
                copy.setOwner(dropped.getOwner());
                tgt.addTable(copy);
                final TableStorage copied = storage.detachedTable(copy);
                cloned.put(QualifiedName.key(tgt.getDatabaseName(), tgt.getName(), copy.getName()), copied);
                final String kept = version.getStorageSetAside() != null ? version.getStorageSetAside()
                    : version.keptStorageOf(fqn);
                final TableStorage history = kept == null ? null : storage.retiredStorage(kept);
                final TableVersion atPoint = history != null
                    ? queryExecutor.versionAtClonePoint(dropped, history, point) : null;
                final List<Row> rows = atPoint != null ? atPoint.getRows() : version.getRows();
                if (rows != null) {
                    copied.insertCloned(rows, atPoint != null ? atPoint.getRowIds() : null, history);
                }
                break;
            }
        }
    }

    /** Whether a dropped version still stood at a clone's point: it was dropped only after the point. */
    private static boolean droppedAfter(final DroppedObject version, final ClonePoint point) {
        final long dropped = version.getDroppedOn().toEpochMilli();
        return point.isBefore() ? dropped >= point.millis() : dropped > point.millis();
    }

    /**
     * Copies a database's rows into its clone, schema by schema; with a point, a schema created after it is left
     * out of the clone, as a table is.
     *
     * @param source the database cloned
     * @param tgt    its clone, not in the catalog yet
     * @param point  the clone's AT | BEFORE point, or null for now
     * @param cloned the clone's rows, by the storage name each table is to have
     */
    void cloneDatabaseData(final Database source, final Database tgt, final ClonePoint point,
                           final Map<String, TableStorage> cloned) {
        for (final Schema schema : tgt.getAllSchemas()) {
            if ("INFORMATION_SCHEMA".equals(schema.getName())) continue;
            if (point != null && source.hasSchemaExact(schema.getName())
                    && createdAfter(source.schemaExact(schema.getName()), point)) {
                tgt.dropSchema(schema.getName(), true);
                continue;
            }
            cloneSchemaData(source.schemaExact(schema.getName()), schema, point, cloned);
        }
    }

    /** Whether an object came into being after a clone's point, so that it did not exist then. */
    static boolean createdAfter(final SqlObject object, final ClonePoint point) {
        final long created = object.getCreatedTime().toEpochMilli();
        return point.isBefore() ? created >= point.millis() : created > point.millis();
    }

    String extractBodyDefinition(final FrostlakeParser.BodyDefinitionContext ctx) {
        if (ctx.STRING_LITERAL() != null) {
            return extractStringLiteral(ctx.STRING_LITERAL());
        } else if (ctx.DOLLAR_QUOTED_STRING() != null) {
            final String text = ctx.DOLLAR_QUOTED_STRING().getText();
            if (text.startsWith("$$") && text.endsWith("$$")) {
                return text.substring(2, text.length() - 2);
            }
            return text;
        } else if (ctx.beginEndBlock() != null) {
            // Unquoted scripting body (AS BEGIN...END / AS DECLARE...END) — return its raw text so the
            // procedure body runs through the same scripting path as a $$-quoted body.
            return getOriginalText(ctx.beginEndBlock());
        } else {
            throw new RuntimeException("Invalid body definition");
        }
    }

    String getOriginalText(final ParserRuleContext ctx) {
        if (ctx.start == null || ctx.stop == null || ctx.start.getInputStream() == null) {
            return ctx.getText();
        }
        return ctx.start.getInputStream().getText(
            new Interval(ctx.start.getStartIndex(), ctx.stop.getStopIndex())
        );
    }


    WarehouseSize parseWarehouseSize(final FrostlakeParser.WarehousePropertiesContext ctx) {
        for (final FrostlakeParser.WarehousePropertyContext prop : ctx.warehouseProperty()) {
            if (prop.WAREHOUSE_SIZE() != null) {
                return parseWarehouseSizeString(warehouseSizeValue(prop));
            }
        }
        return WarehouseSize.X_SMALL;
    }

    /**
     * The WAREHOUSE_SIZE value as text — the grammar allows a quoted literal, an unquoted identifier
     * (e.g. {@code XSMALL}), or a session variable ({@code $var}) resolved to its value. Without covering
     * all three, WAREHOUSE_SIZE = XSMALL / $var throws an NPE (STRING_LITERAL is null).
     */
    String warehouseSizeText(final FrostlakeParser.WarehousePropertyContext prop) {
        return warehouseSizeValue(prop);
    }

    private String warehouseSizeValue(final FrostlakeParser.WarehousePropertyContext prop) {
        if (prop.SESSION_VAR_REF() != null) {
            final String varName = prop.SESSION_VAR_REF().getText().substring(1).toUpperCase(Locale.ROOT);
            final Object val = queryExecutor != null && queryExecutor.getSecurityManager() != null
                ? queryExecutor.getSecurityManager().getSessionContext().getSessionVariable(varName)
                : queryExecutor != null ? queryExecutor.getSessionVariables().get(varName) : null;
            return val != null ? val.toString() : "X-Small";
        }
        if (prop.identifier() != null) {
            return getText(prop.identifier());
        }
        return extractStringLiteral(prop.STRING_LITERAL());
    }

    /**
     * WAREHOUSE_TYPE's vocabulary, and the sentence for a value outside it —
     * {@code invalid property 'NOSUCH' for 'WAREHOUSE_TYPE'}, which is NOT the wording either of its
     * neighbours uses. The value is stored UPPER-CASED whatever case it was written in, because that is
     * what SHOW WAREHOUSES reports; a bare STANDARD and a quoted 'standard' reach the same stored value.
     */
    private String warehouseTypeValue(final String written) {
        final String canonical = written.toUpperCase(Locale.ROOT);
        if (canonical.equals("STANDARD") || canonical.equals("SNOWPARK-OPTIMIZED") || canonical.equals("ADAPTIVE")) {
            return canonical;
        }
        throw new RuntimeException(SqlCompilationError.invalidPropertyFor(written, "WAREHOUSE_TYPE"));
    }

    /** The RESOURCE_CONSTRAINT values, spelled as a listing tells them: upper case throughout. */
    private static final String[] RESOURCE_CONSTRAINTS = {
        "STANDARD_GEN_1", "STANDARD_GEN_2", "MEMORY_1X", "MEMORY_1X_X86", "MEMORY_16X", "MEMORY_16X_X86",
        "MEMORY_64X", "MEMORY_64X_X86",
    };

    /** A RESOURCE_CONSTRAINT value in its listed spelling, matched ignoring case; else refused in upper case. */
    private static String resourceConstraintValue(final String written) {
        for (final String constraint : RESOURCE_CONSTRAINTS) {
            if (constraint.equalsIgnoreCase(written)) {
                return constraint;
            }
        }
        throw new RuntimeException(SqlCompilationError.invalidValueForProperty(
            written.toUpperCase(Locale.ROOT), "RESOURCE_CONSTRAINT"));
    }

    /**
     * Refuses a statement whose memory resource constraint does not fit the warehouse's type — the type the same
     * statement sets, else the warehouse's own — before any property is applied: only a Snowpark-optimized
     * warehouse takes one.
     */
    void requireResourceConstraintFits(final Warehouse warehouse,
                                       final List<FrostlakeParser.WarehousePropertyContext> properties) {
        String type = warehouse.getWarehouseType();
        for (final FrostlakeParser.WarehousePropertyContext prop : properties) {
            if (prop.WAREHOUSE_TYPE() != null) {
                type = prop.STANDARD() != null ? "STANDARD" : prop.ADAPTIVE() != null ? "ADAPTIVE"
                    : extractStringLiteral(prop.STRING_LITERAL()).toUpperCase(Locale.ROOT);
            }
        }
        for (final FrostlakeParser.WarehousePropertyContext prop : properties) {
            if (prop.RESOURCE_CONSTRAINT() != null && !"SNOWPARK-OPTIMIZED".equals(type)) {
                final String written = prop.STRING_LITERAL() != null ? extractStringLiteral(prop.STRING_LITERAL())
                    : prop.identifier().getText();
                final String constraint = resourceConstraintValue(written);
                if (constraint.startsWith("MEMORY_")) {
                    throw new RuntimeException(SqlCompilationError.of("invalid property combination 'WAREHOUSE_TYPE'='"
                        + type + "' and 'RESOURCE_CONSTRAINT'='" + constraint + "'"));
                }
            }
        }
    }

    /**
     * SCALING_POLICY's vocabulary, spelled bare or quoted. The quoted form is the one a real script
     * writes and Frostlake could not parse at all, so a legal statement was refused; its value is
     * validated here with the property's OWN sentence,
     * {@code invalid value 'NOSUCH' for property 'SCALING_POLICY'}.
     */
    private ScalingPolicy scalingPolicyValue(final FrostlakeParser.WarehousePropertyContext prop) {
        if (prop.ECONOMY() != null) {
            return ScalingPolicy.ECONOMY;
        }
        if (prop.STANDARD() != null) {
            return ScalingPolicy.STANDARD;
        }
        final String written = extractStringLiteral(prop.STRING_LITERAL());
        if (written.equalsIgnoreCase("ECONOMY")) {
            return ScalingPolicy.ECONOMY;
        }
        if (written.equalsIgnoreCase("STANDARD")) {
            return ScalingPolicy.STANDARD;
        }
        throw new RuntimeException(SqlCompilationError.invalidValueForProperty(written, "SCALING_POLICY"));
    }

    WarehouseSize parseWarehouseSizeString(final String sizeStr) {
        switch (sizeStr.toUpperCase(Locale.ROOT).replace("-", "_")) {
            case "X_SMALL": case "XSMALL": return WarehouseSize.X_SMALL;
            case "SMALL": return WarehouseSize.SMALL;
            case "MEDIUM": return WarehouseSize.MEDIUM;
            case "LARGE": return WarehouseSize.LARGE;
            case "X_LARGE": case "XLARGE": return WarehouseSize.X_LARGE;
            case "2X_LARGE": case "X2LARGE": case "XXLARGE": return WarehouseSize.X2_LARGE;
            case "3X_LARGE": case "X3LARGE": case "XXXLARGE": return WarehouseSize.X3_LARGE;
            case "4X_LARGE": case "X4LARGE": return WarehouseSize.X4_LARGE;
            case "5X_LARGE": case "X5LARGE": return WarehouseSize.X5_LARGE;
            case "6X_LARGE": case "X6LARGE": return WarehouseSize.X6_LARGE;
            default:
                // Anything else is refused, as live refuses it: a warehouse cannot carry a size that
                // does not exist, and falling back to X-Small gave one silently. The value is echoed
                // exactly as written.
                throw new RuntimeException(SqlCompilationError.of(
                    "invalid type of property '" + sizeStr + "' for 'WAREHOUSE_SIZE'"));
        }
    }

    void applyWarehouseProperties(final Warehouse warehouse, final FrostlakeParser.WarehousePropertiesContext ctx) {
        // A warehouse property may be given ONCE (live-verified on WAREHOUSE_SIZE and AUTO_SUSPEND);
        // the property's name is its first token, read off the parse tree.
        final List<String> keys = new ArrayList<>();
        for (final FrostlakeParser.WarehousePropertyContext prop : ctx.warehouseProperty()) {
            keys.add(prop.getStart().getText());
        }
        PropertyDuplicates.reject(keys);
        applyCreatedWarehouseProperties(warehouse, ctx.warehouseProperty());
    }

    /**
     * Judges and applies the properties a CREATE writes for a warehouse, each given once.
     *
     * @param warehouse  the warehouse being created
     * @param properties the properties, in the order written
     */
    void applyCreatedWarehouseProperties(final Warehouse warehouse,
                                         final List<FrostlakeParser.WarehousePropertyContext> properties) {
        InteractiveWarehouses.requireProperties(warehouse, properties, false, this, catalog);
        requireResourceConstraintFits(warehouse, properties);
        requireWarehouseLimits(warehouse, properties);
        for (final FrostlakeParser.WarehousePropertyContext prop : properties) {
            // WAIT_FOR_COMPLETION belongs to ALTER WAREHOUSE … SET only: a CREATE resizes nothing.
            if (prop.WAIT_FOR_COMPLETION() != null) {
                throw new RuntimeException(SqlCompilationError.of(
                    "invalid property 'WAIT_FOR_COMPLETION' for 'WAREHOUSE'"));
            }
            applyWarehouseProperty(warehouse, prop);
        }
    }

    /**
     * Judges the cluster counts and the resource monitor a CREATE or an ALTER WAREHOUSE … SET writes, before any
     * property is applied: MIN_CLUSTER_COUNT is at least 1 and at most MAX_CLUSTER_COUNT, each read from the
     * statement or else from the warehouse as it stands, and the monitor is one the account has (documented).
     *
     * @param warehouse  the warehouse as it stands
     * @param properties the properties the statement writes
     */
    void requireWarehouseLimits(final Warehouse warehouse,
                                final List<FrostlakeParser.WarehousePropertyContext> properties) {
        Integer minWritten = null;
        Integer maxWritten = null;
        for (final FrostlakeParser.WarehousePropertyContext prop : properties) {
            if (prop.MIN_CLUSTER_COUNT() != null) {
                minWritten = Integer.valueOf(WrittenInteger.ofProperty(prop.INTEGER_LITERAL().getText(),
                    "MIN_CLUSTER_COUNT"));
            } else if (prop.MAX_CLUSTER_COUNT() != null) {
                maxWritten = Integer.valueOf(WrittenInteger.ofProperty(prop.INTEGER_LITERAL().getText(),
                    "MAX_CLUSTER_COUNT"));
            } else if (prop.RESOURCE_MONITOR() != null) {
                final String monitor = getText(prop.identifier());
                if (catalog.getResourceMonitors().find(monitor) == null) {
                    throw new RuntimeException(SqlCompilationError.doesNotExist("Resource monitor", monitor));
                }
            }
        }
        if (minWritten != null && minWritten.intValue() < 1) {
            throw new RuntimeException(SqlCompilationError.invalidValueForProperty(
                String.valueOf(minWritten), "MIN_CLUSTER_COUNT"));
        }
        if (maxWritten != null && maxWritten.intValue() < 1) {
            throw new RuntimeException(SqlCompilationError.invalidValueForProperty(
                String.valueOf(maxWritten), "MAX_CLUSTER_COUNT"));
        }
        final int min = minWritten != null ? minWritten.intValue() : warehouse.getMinClusterCount();
        final int max = maxWritten != null ? maxWritten.intValue() : warehouse.getMaxClusterCount();
        if (min > max && (minWritten != null || maxWritten != null)) {
            // The property the statement writes is the one refused, the lower bound first.
            throw new RuntimeException(minWritten != null
                ? SqlCompilationError.invalidValueForProperty(String.valueOf(minWritten), "MIN_CLUSTER_COUNT")
                : SqlCompilationError.invalidValueForProperty(String.valueOf(maxWritten), "MAX_CLUSTER_COUNT"));
        }
    }

    public void applyWarehousePropertyPublic(final Warehouse warehouse, final FrostlakeParser.WarehousePropertyContext prop) {
        applyWarehouseProperty(warehouse, prop);
    }

    private void applyWarehouseProperty(final Warehouse warehouse, final FrostlakeParser.WarehousePropertyContext prop) {
        if (InteractiveWarehouses.apply(warehouse, prop, this)) {
            return;
        }
        if (prop.WAREHOUSE_TYPE() != null) {
            final String type = prop.STANDARD() != null ? "STANDARD"
                : prop.ADAPTIVE() != null ? "ADAPTIVE" : extractStringLiteral(prop.STRING_LITERAL());
            warehouse.setWarehouseType(warehouseTypeValue(type));
        } else if (prop.RESOURCE_CONSTRAINT() != null) {
            final String written = prop.STRING_LITERAL() != null ? extractStringLiteral(prop.STRING_LITERAL())
                : prop.identifier().getText();
            final String constraint = resourceConstraintValue(written);
            // The two standard constraints are the generation spelled another way, and only GENERATION sets it.
            if (constraint.startsWith("STANDARD_GEN_")) {
                // The account's sentence ends with a newline, as its property refusals do.
                throw new RuntimeException("Cannot set resource constraint to '" + constraint
                    + "'. Use the GENERATION property to set warehouse hardware generation.\n");
            }
            warehouse.setResourceConstraint(constraint);
        } else if (prop.WAIT_FOR_COMPLETION() != null) {
            // A resize here completes at once, so there is nothing to wait for.
            logger.trace("WAIT_FOR_COMPLETION accepted on warehouse {}", warehouse.getName());
        } else if (prop.WAREHOUSE_SIZE() != null) {
            warehouse.setSize(parseWarehouseSizeString(warehouseSizeValue(prop)));
        } else if (prop.AUTO_SUSPEND() != null) {
            if (prop.NULL() != null) {
                // NULL turns automatic suspension off (documented).
                warehouse.setAutoSuspendSeconds(null);
                return;
            }
            // A negative suspend interval is ACCEPTED on a real account, so it parses and stores.
            final int suspendSeconds = WrittenInteger.ofProperty(prop.INTEGER_LITERAL().getText(),
                "AUTO_SUSPEND");
            warehouse.setAutoSuspendSeconds(prop.MINUS() != null ? -suspendSeconds : suspendSeconds);
        } else if (prop.AUTO_RESUME() != null) {
            warehouse.setAutoResume(prop.booleanValue().TRUE() != null);
        } else if (prop.MIN_CLUSTER_COUNT() != null) {
            final int minCount = WrittenInteger.ofProperty(prop.INTEGER_LITERAL().getText(),
                "MIN_CLUSTER_COUNT");
            // Zero clusters refuses with the single-quoted property shape, live-verified.
            if (minCount < 1) {
                throw new RuntimeException(SqlCompilationError.invalidValueForProperty(
                    String.valueOf(minCount), "MIN_CLUSTER_COUNT"));
            }
            warehouse.setMinClusterCount(minCount);
        } else if (prop.MAX_CLUSTER_COUNT() != null) {
            warehouse.setMaxClusterCount(WrittenInteger.ofProperty(prop.INTEGER_LITERAL().getText(),
                "MAX_CLUSTER_COUNT"));
        } else if (prop.SCALING_POLICY() != null) {
            warehouse.setScalingPolicy(scalingPolicyValue(prop));
        } else if (prop.INITIALLY_SUSPENDED() != null) {
            warehouse.setInitiallySuspended(prop.booleanValue().TRUE() != null);
            if (prop.booleanValue().TRUE() != null) {
                warehouse.setState(WarehouseState.SUSPENDED);
            }
        } else if (prop.RESOURCE_MONITOR() != null) {
            warehouse.setResourceMonitor(getText(prop.identifier()));
        } else if (prop.MAX_CONCURRENCY_LEVEL() != null) {
            warehouse.markParameterSet("MAX_CONCURRENCY_LEVEL");
            warehouse.setMaxConcurrencyLevel(WrittenInteger.ofParameter(prop.INTEGER_LITERAL().getText(),
                "MAX_CONCURRENCY_LEVEL"));
        } else if (prop.STATEMENT_QUEUED_TIMEOUT_IN_SECONDS() != null) {
            warehouse.markParameterSet("STATEMENT_QUEUED_TIMEOUT_IN_SECONDS");
            warehouse.setStatementQueuedTimeoutSeconds(WrittenInteger.ofParameter(prop.INTEGER_LITERAL().getText(),
                "STATEMENT_QUEUED_TIMEOUT_IN_SECONDS"));
        } else if (prop.STATEMENT_TIMEOUT_IN_SECONDS() != null) {
            warehouse.markParameterSet("STATEMENT_TIMEOUT_IN_SECONDS");
            warehouse.setStatementTimeoutSeconds(WrittenInteger.ofParameter(prop.INTEGER_LITERAL().getText(),
                "STATEMENT_TIMEOUT_IN_SECONDS"));
        } else if (prop.ENABLE_QUERY_ACCELERATION() != null) {
            warehouse.setEnableQueryAcceleration(prop.booleanValue().TRUE() != null);
        } else if (prop.QUERY_ACCELERATION_MAX_SCALE_FACTOR() != null) {
            warehouse.setQueryAccelerationMaxScaleFactor(WrittenInteger.ofProperty(prop.INTEGER_LITERAL().getText(),
                "QUERY_ACCELERATION_MAX_SCALE_FACTOR"));
        } else if (prop.GENERATION() != null) {
            warehouse.setGeneration(prop.STRING_LITERAL() != null
                ? extractStringLiteral(prop.STRING_LITERAL())
                : prop.INTEGER_LITERAL().getText());
            warehouse.setResourceConstraint(null);
        } else if (prop.COMMENT() != null) {
            warehouse.setComment(extractStringLiteral(prop.STRING_LITERAL()));
        }
    }

    String extractCommentFromList(final List<FrostlakeParser.CommentClauseContext> commentClauses) {
        if (commentClauses == null || commentClauses.isEmpty()) {
            return null;
        }
        return extractComment(commentClauses.get(0));
    }


    /**
     * Whether a stream on a view may reach into another database than its view's: a table the view reads, or a view
     * below it, is another database's, or a name the view reads finds no table where the view lives, which is then
     * looked for as the session reads it.
     */
    private boolean readsAnotherDatabase(final List<Table> bound, final List<View> inner, final String database) {
        if (bound == null) {
            return true;
        }
        for (final Table table : bound) {
            final Schema holder = StreamSources.holderOf(catalog, table);
            if (holder != null && !holder.getDatabaseName().equals(database)) {
                return true;
            }
        }
        if (inner.isEmpty()) {
            return false;
        }
        if (!catalog.hasDatabaseExact(database)) {
            return true;
        }
        final Database home = catalog.databaseExact(database);
        for (final View view : inner) {
            boolean held = false;
            for (final Schema schema : home.getAllSchemas()) {
                if (schema.getViews().contains(view)) {
                    held = true;
                    break;
                }
            }
            if (!held) {
                return true;
            }
        }
        return false;
    }
}
