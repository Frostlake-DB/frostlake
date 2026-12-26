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

import dev.frostlake.executor.ClonePoint;
import dev.frostlake.executor.ConditionalDdlOutcome;
import dev.frostlake.executor.ParseTreeText;
import dev.frostlake.executor.QueryExecutor;
import dev.frostlake.executor.SqlCompilationError;
import dev.frostlake.executor.SqlIdentifiers;
import dev.frostlake.executor.TransientRetentionLimit;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.DroppedObject;
import dev.frostlake.metastore.FutureGrants;
import dev.frostlake.metastore.GrantNames;
import dev.frostlake.metastore.NoCurrentDatabaseRefusal;
import dev.frostlake.metastore.QualifiedName;
import dev.frostlake.metastore.SqlObject;
import dev.frostlake.metastore.StreamSources;
import dev.frostlake.metastore.SystemDatabase;
import dev.frostlake.metastore.model.CloneContent;
import dev.frostlake.metastore.model.ContainerType;
import dev.frostlake.metastore.model.Database;
import dev.frostlake.metastore.model.DynamicTable;
import dev.frostlake.metastore.model.Pipe;
import dev.frostlake.metastore.model.Privilege;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.parser.SqlSyntaxException;
import dev.frostlake.security.SecurityManager;
import dev.frostlake.storage.TableStorage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.tree.TerminalNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Handles the namespace CREATE shapes — DATABASE and SCHEMA (including CLONE) — extracted from
 * {@link DDLCommandHandler}, which keeps the CREATE dispatch and delegates here. The clone-data helpers
 * ({@code cloneSchemaData}/{@code cloneDatabaseData}) and other shared helpers stay on the parent and are
 * reached via the {@code ddl} back-reference.
 */
public class CreateNamespaceHandler implements CommandHandler {

    private static final Logger logger = LoggerFactory.getLogger(CreateNamespaceHandler.class);

    private final DDLCommandHandler ddl;
    private final Catalog catalog;
    private final QueryExecutor queryExecutor;

    CreateNamespaceHandler(final DDLCommandHandler ddl, final Catalog catalog, final QueryExecutor queryExecutor) {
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

    public Object handleCreateDatabase(final FrostlakeParser.CreateStatementContext ctx, final boolean ifNotExists) {
        final String dbName = DatabaseNames.of(queryExecutor.createdNameParts(ctx), catalog);
        // A CLONE's source is named by the rule the new database's name follows.
        final String cloneSourceDb = ctx.CLONE() != null
            ? DatabaseNames.of(queryExecutor.copySourceParts(ctx), catalog) : null;
        // The SNOWFLAKE database is neither cloned nor replaced (SystemDatabase).
        if (ctx.CLONE() != null) {
            SystemDatabase.refuseChange(cloneSourceDb);
            final Database source = catalog.databaseExact(cloneSourceDb);
            requireCloneSourceUsage("DATABASE", source.getName(), source.getOwner(),
                SqlCompilationError.doesNotExist("Database", source.getName()));
        }
        if (ctx.or_replace() != null) {
            SystemDatabase.refuseChange(dbName);
        }
        final NamespaceProperties properties = NamespaceProperties.ofDatabase(ctx.databaseProperty());
        properties.requireCatalogParameter(catalog);
        // AT | BEFORE is resolved, and the source required to have existed then, before anything changes, so a
        // refused point leaves even a database it would replace in place.
        final ClonePoint point = ctx.CLONE() != null && ctx.timeTravelClause() != null
            ? clonePoint(ctx, catalog.databaseExact(cloneSourceDb)) : null;
        if (ctx.CLONE() != null) {
            requireCloneableTransience(catalog.databaseExact(cloneSourceDb).isTransientObject(),
                ctx.TRANSIENT() != null);
        }
        AccountPrivileges.requireOnAccount(queryExecutor, catalog, Privilege.CREATE_DATABASE);
        if (ctx.or_replace() != null) {
            // Replacing a database needs OWNERSHIP of it.
            queryExecutor.requireOwnership("DATABASE", new String[] {dbName}, null);
            if (catalog.hasDatabaseExact(dbName)) {
                new DatabaseReplicationHandler(catalog, queryExecutor).requireNoSecondaries(
                    catalog.databaseExact(dbName));
            }
        }
        try {
            if (ctx.or_replace() == null) {
                catalog.requireDatabaseNameFree(dbName);
            }
            if (ctx.replicaSource != null) {
                // A secondary database is read-only and takes no tag of its own (documented); its primary is
                // looked for where its account is known.
                if (!properties.tags().isEmpty()) {
                    throw new RuntimeException("Unsupported feature 'TAG'.");
                }
                new DatabaseReplicationHandler(catalog, queryExecutor).requirePrimary(
                    ParseTreeText.qualifiedNameParts(ctx.replicaSource));
            }
            if (ctx.shareSource != null) {
                if (!properties.tags().isEmpty()) {
                    throw new RuntimeException("Unsupported feature 'TAG'.");
                }
                new SharedDatabases(catalog, queryExecutor).requireShare(
                    ParseTreeText.qualifiedNameParts(ctx.shareSource));
            }
            // The database is made and judged whole, a clone's rows read, before it takes its name: a refused
            // statement leaves no database behind, and the one it would replace as it was.
            final Database db;
            final Map<String, TableStorage> cloned = new LinkedHashMap<>();
            if (ctx.CLONE() != null) {
                final Database source = catalog.databaseExact(cloneSourceDb);
                db = catalog.clonedDatabase(source, dbName, cloneContent(ctx));
                ddl.cloneDatabaseData(source, db, point, cloned);
            } else {
                db = catalog.newDatabase(dbName);
            }
            final String written = properties.retention();
            if (written != null) {
                if (written.startsWith("-")) {
                    throw new RuntimeException(SqlCompilationError.invalidValueForParameter(
                        written, "DATA_RETENTION_TIME_IN_DAYS"));
                }
                TransientRetentionLimit.requireWithinAccountLimit(written);
                TransientRetentionLimit.requireWithinTransientLimit(
                    ctx.TRANSIENT() != null, written);
                db.setDataRetentionTimeInDays(Integer.valueOf(written));
            }
            if (ctx.TRANSIENT() != null) {
                db.setTransientObject(true);
                // PUBLIC is created with the database, so it exists before the modifier is read and
                // has to be marked here. Live reports it TRANSIENT like every other schema inside.
                for (final Schema inherited : db.getAllSchemas()) {
                    inherited.setTransientObject(true);
                    // And every table a CLONE brought in with them.
                    markTablesTransient(inherited);
                }
            }
            final String comment = ddl.extractCommentFromList(properties.comments());
            if (comment != null) db.setComment(comment);
            if (ctx.replicaSource != null) {
                // A secondary database remembers its primary, which ALTER DATABASE … REFRESH copies into it.
                db.setReplicaOf(QualifiedName.join(ParseTreeText.qualifiedNameParts(ctx.replicaSource)));
            }
            if (ctx.shareSource != null) {
                // It holds what the share does, which no engine here reads: no schema, PUBLIC neither (documented).
                db.dropSchema("PUBLIC", true);
                db.setSharedFrom(QualifiedName.join(ParseTreeText.qualifiedNameParts(ctx.shareSource)));
            }
            properties.applyParameters(db.getParameters());
            final Database replaced = ctx.or_replace() != null && catalog.hasDatabaseExact(dbName)
                ? catalog.databaseExact(dbName) : null;
            for (final FrostlakeParser.TagListContext tags : properties.tags()) {
                InlineTags.apply(db, tags, queryExecutor);
            }
            if (replaced != null) {
                dropReplacedDatabase(replaced);
            }
            catalog.addDatabase(db);
            if (ctx.CLONE() != null) {
                for (final Schema schema : db.getAllSchemas()) {
                    ddl.storeClonedData(schema, cloned);
                }
                // The clone's members are granted what the source's are; the clone itself nothing (GrantNames).
                GrantNames.containerCloned(catalog, new String[] {cloneSourceDb}, new String[] {dbName});
            }
            logger.trace("Created database: {}", dbName);
            // Snowflake activates a newly created database: it becomes the session's current
            // database, with PUBLIC as the current schema (live-verified).
            catalog.useDatabase(dbName);
        } catch (final RuntimeException e) {
            ddl.handleIfNotExists(ifNotExists, e, "object");
            logger.debug("Database already exists (IF NOT EXISTS): {}", dbName);
        }
        return null;
    }

    /**
     * The database a CREATE OR REPLACE replaces is a dropped version of its name, as a dropped one is (live-verified:
     * SHOW DATABASES HISTORY lists it).
     */
    private void dropReplacedDatabase(final Database replaced) {
        final DroppedObject version = ddl.keepReplacedDatabase(replaced);
        catalog.dropDatabase(replaced.getName(), true);
        queryExecutor.setAsideStages("DATABASE:" + replaced.getName(), version);
        if (ddl.getStreamManager() != null) {
            ddl.getStreamManager().onDatabaseDropped(replaced.getName());
        }
    }

    /**
     * The schema a CREATE OR REPLACE replaces is a dropped version of its name, as a dropped one is (live-verified:
     * SHOW SCHEMAS HISTORY lists it).
     */
    private void dropReplacedSchema(final Database database, final Schema replaced) {
        final DroppedObject version = ddl.keepReplacedSchema(database.getName(), replaced);
        database.dropSchema(replaced.getName(), true);
        queryExecutor.setAsideStages("SCHEMA:" + QualifiedName.key(database.getName(), replaced.getName()), version);
        if (ddl.getStreamManager() != null) {
            ddl.getStreamManager().onSchemaDropped(database.getName(), replaced.getName());
        }
    }

    /** The parts of the schema a CREATE SCHEMA ... CLONE copies, a leading locator of this account dropped. */
    private String[] cloneSourceParts(final FrostlakeParser.CreateStatementContext ctx) {
        return catalog.withoutAccount(queryExecutor.copySourceParts(ctx), 2);
    }

    /** What a CLONE clause asks a database or schema clone to copy beyond its own objects (see CloneContent). */
    private static CloneContent cloneContent(final FrostlakeParser.CreateStatementContext ctx) {
        final List<FrostlakeParser.CloneContentOptionContext> options =
            new ArrayList<FrostlakeParser.CloneContentOptionContext>(ctx.cloneContentOption());
        for (final FrostlakeParser.CloneTimedOptionContext timed : ctx.cloneTimedOption()) {
            if (timed.cloneContentOption() != null) {
                options.add(timed.cloneContentOption());
            }
        }
        boolean internalStages = false;
        boolean hybridTablesIgnored = false;
        for (final FrostlakeParser.CloneContentOptionContext option : options) {
            if (option.INTERNAL() != null) {
                internalStages = true;
            }
            if (option.HYBRID() != null) {
                hybridTablesIgnored = true;
            }
        }
        return new CloneContent(internalStages, hybridTablesIgnored);
    }

    /**
     * A CLONE's AT | BEFORE point, refused when the database or schema being cloned did not exist yet then, the
     * object named by its own name: {@code Time travel data is not available for schema S. The requested time is
     * either beyond the allowed time travel period or before the object creation time.} (live-verified for a
     * schema; the documentation gives the sentence for every kind).
     *
     * @param ctx    the statement
     * @param source the database or schema being cloned
     * @return the point
     */
    private ClonePoint clonePoint(final FrostlakeParser.CreateStatementContext ctx, final SqlObject source) {
        final ClonePoint point = queryExecutor.clonePoint(ctx.timeTravelClause());
        if (DDLCommandHandler.createdAfter(source, point)) {
            throw new RuntimeException("Time travel data is not available for "
                + (source instanceof Schema ? "schema " : "database ") + source.getName()
                + ". The requested time is either beyond the allowed time travel period or before the object"
                + " creation time.");
        }
        return point;
    }

    /**
     * The source of a database or schema clone: one the session does not see is refused as a name no database or
     * schema carries is, and the clone needs USAGE on it (documented: "To create a clone, your current role must have
     * the following privilege(s) on the source object: Databases: USAGE"; a schema needs USAGE on it and on its
     * database, which seeing it already asks).
     *
     * @param kind     DATABASE or SCHEMA
     * @param recorded the source's full name
     * @param owner    the role that owns it
     * @param missing  the refusal of a source that is not there
     */
    private void requireCloneSourceUsage(final String kind, final String recorded, final String owner,
                                         final String missing) {
        final SecurityManager security = queryExecutor.getSecurityManager();
        if (security == null) {
            return;
        }
        if (!security.sees(kind, recorded, owner)) {
            throw new RuntimeException(missing);
        }
        queryExecutor.requirePrivilege(Privilege.USAGE, kind, recorded);
    }

    /**
     * The schema a CREATE SCHEMA ... CLONE copies: a bare name in the session's database. A source of more parts than a
     * schema's two names nothing, unless its first is this account's locator (live-verified).
     */
    private Schema cloneSourceSchema(final FrostlakeParser.CreateStatementContext ctx) {
        final String[] sourceParts = cloneSourceParts(ctx);
        final String database = sourceParts.length == 2 ? sourceParts[0] : catalog.getCurrentDatabase();
        if (database == null) {
            throw NoCurrentDatabaseRefusal.forStatement();
        }
        return catalog.databaseExact(database).schemaExact(sourceParts[sourceParts.length - 1]);
    }

    /**
     * A transient database or schema is cloned only to a transient one, as a transient table is (live-verified for
     * tables, where the sentence is the account's; the same rule is taken for its containers). A permanent source may
     * be cloned to either.
     *
     * @param sourceTransient whether the source is transient
     * @param cloneTransient  whether the clone will be
     */
    private static void requireCloneableTransience(final boolean sourceTransient, final boolean cloneTransient) {
        if (sourceTransient && !cloneTransient) {
            throw new RuntimeException(SqlCompilationError.of(
                "Transient object cannot be cloned to a permanent object."));
        }
    }

    /**
     * Every table in a transient schema is transient (documented), so the tables a CLONE brings into one become
     * transient with it, as a table created there is. A temporary table stays temporary, and a hybrid table, an
     * Iceberg table and an event table keep their kind.
     */
    private static void markTablesTransient(final Schema schema) {
        final List<Table> tables = new ArrayList<>(schema.getTables());
        tables.addAll(schema.getShadowedTables());
        for (final Table table : tables) {
            if (!table.isTemporary() && !table.isHybrid() && table.getIcebergMetadata() == null
                    && !table.isEventTable()) {
                table.markTransient();
            }
        }
        for (final DynamicTable dynamicTable : schema.getDynamicTables()) {
            dynamicTable.setTransient(true);
        }
    }

    /**
     * A comma may stand between two of a schema's properties, but not after WITH MANAGED ACCESS: that one is a syntax
     * error at the comma, the one line the account gives (live-verified).
     */
    private static void rejectCommaAfterManagedAccess(final FrostlakeParser.CreateStatementContext ctx) {
        for (int i = 0; i + 1 < ctx.getChildCount(); i++) {
            if (ctx.getChild(i) instanceof FrostlakeParser.SchemaPropertyContext
                    && ((FrostlakeParser.SchemaPropertyContext) ctx.getChild(i)).MANAGED() != null
                    && ctx.getChild(i + 1) instanceof TerminalNode
                    && ((TerminalNode) ctx.getChild(i + 1)).getSymbol().getType() == FrostlakeParser.COMMA) {
                final Token comma = ((TerminalNode) ctx.getChild(i + 1)).getSymbol();
                final String line = "syntax error line " + comma.getLine() + " at position "
                    + comma.getCharPositionInLine() + " unexpected ','.";
                throw new SqlSyntaxException(SqlCompilationError.of(line), Collections.singletonList(line),
                    ParseTreeText.getOriginalText(ctx));
            }
        }
    }

    public Object handleCreateSchema(final FrostlakeParser.CreateStatementContext ctx, final boolean ifNotExists) {
        rejectCommaAfterManagedAccess(ctx);
        rejectUnsupportedSchemaModifier(ctx);
        if (ctx.or_alter() != null && alterSchemaInPlace(ctx, ifNotExists)) {
            return null;
        }
        final NamespaceProperties properties = NamespaceProperties.ofSchema(ctx.schemaProperty());
        properties.requireCatalogParameter(catalog);
        final String[] writtenParts = queryExecutor.createdNameParts(ctx);
        final String schemaName = QualifiedName.join(writtenParts);
        // A schema name has at most two parts (db..s counts three): live refuses a longer one with its
        // generic sentence, IF NOT EXISTS or not, and reads a leading locator of this account.
        final String[] parts = catalog.withoutAccount(writtenParts, 2);
        if (ctx.CLONE() != null) {
            final Schema source = cloneSourceSchema(ctx);
            final String sourceName = QualifiedName.join(source.getDatabaseName(), source.getName());
            requireCloneSourceUsage("SCHEMA", sourceName, source.getOwner(),
                SqlCompilationError.doesNotExist("Schema", sourceName));
        }
        // AT | BEFORE is resolved before anything changes, as a database clone's is.
        final ClonePoint point = ctx.CLONE() != null && ctx.timeTravelClause() != null
            ? clonePoint(ctx, cloneSourceSchema(ctx)) : null;
        // A schema is contained by a database; creating one needs CREATE SCHEMA on that database.
        final String containerDb = parts.length == 2 ? parts[0] : catalog.getCurrentDatabase();
        if (SystemDatabase.is(containerDb) && !(ifNotExists && ctx.or_replace() == null
                && catalog.databaseExact(containerDb).hasSchemaExact(parts[parts.length - 1]))) {
            // No schema is created, replaced or cloned into the SNOWFLAKE database (SystemDatabase); IF NOT EXISTS
            // over one of its own stays the no-op it is.
            SystemDatabase.refuseChange(containerDb);
        }
        if (ctx.CLONE() != null) {
            // A schema in a transient database is transient too, so the clone may be transient by its container.
            requireCloneableTransience(cloneSourceSchema(ctx).isTransientObject(), ctx.TRANSIENT() != null
                || (containerDb != null && catalog.databaseExact(containerDb).isTransientObject()));
        }
        if (containerDb != null) {
            ddl.checkCreatePrivilege(Privilege.CREATE_SCHEMA, ContainerType.DATABASE, containerDb);
        }
        if (ctx.or_replace() != null) {
            // Replacing a schema needs OWNERSHIP of it.
            queryExecutor.requireOwnership("SCHEMA", parts, null);
            if (containerDb != null && catalog.hasDatabaseExact(containerDb)
                    && catalog.databaseExact(containerDb).hasSchemaExact(parts[parts.length - 1])) {
                NetworkRuleAssociations.requireFree(catalog,
                    catalog.databaseExact(containerDb).schemaExact(parts[parts.length - 1]));
            }
        }
        try {
            final String containerName = parts.length == 2 ? parts[0] : catalog.getCurrentDatabase();
            // A SCHEMA answers existence FIRST: over an existing schema, IF NOT EXISTS succeeds before any
            // option is judged (an invalid retention over an existing schema is "already exists" on the
            // account).
            if (ifNotExists && ctx.or_replace() == null && ctx.CLONE() == null && containerName != null
                    && catalog.databaseExact(containerName).hasSchemaExact(parts.length == 2 ? parts[1] : parts[0])) {
                ConditionalDdlOutcome.createSkipped();
                return null;
            }
            if (containerName == null) {
                throw NoCurrentDatabaseRefusal.forStatement();
            }
            if (parts.length > 2) {
                throw new RuntimeException("Invalid schema name: " + schemaName);
            }
            final Database container = catalog.databaseExact(containerName);
            final String ownName = parts[parts.length - 1];
            final boolean transientSchema = ctx.TRANSIENT() != null || container.isTransientObject();
            // The schema is judged and made whole, a clone's rows read, before it takes its name: a refused CREATE
            // leaves no schema behind, and the one it would replace as it was.
            final Integer retention = requestedRetention(properties.retention(), transientSchema);
            if (ctx.or_replace() == null) {
                if (parts.length == 2 && ctx.CLONE() == null && container.hasSchemaExact(ownName)) {
                    // A qualified name is echoed qualified: Object 'DB."ss"' already exists. (live-verified)
                    throw new RuntimeException(SqlCompilationError.of("Object '"
                        + SqlIdentifiers.spellCanonical(parts[0]) + "." + SqlIdentifiers.spellCanonical(ownName)
                        + "' already exists."));
                }
                container.requireSchemaNameFree(ownName);
            }
            final Schema schema;
            final Schema source = ctx.CLONE() != null ? cloneSourceSchema(ctx) : null;
            final Map<String, TableStorage> cloned = new LinkedHashMap<>();
            if (source != null) {
                schema = container.clonedSchema(source, ownName, cloneContent(ctx));
                ddl.cloneSchemaData(source, schema, point, cloned);
                StreamSources.carryClonedStates(catalog, source, schema);
            } else {
                schema = new Schema(ownName);
            }
            schema.setTransientObject(transientSchema);
            if (transientSchema) {
                markTablesTransient(schema);
            }
            if (retention != null) {
                schema.setDataRetentionTimeInDays(retention);
            }
            final String comment = ddl.extractCommentFromList(properties.comments());
            if (comment != null) {
                schema.setComment(comment);
            }
            for (final FrostlakeParser.TagListContext tags : properties.tags()) {
                InlineTags.apply(schema, tags, queryExecutor);
            }
            properties.applyParameters(schema.getParameters());
            // A clone of a managed schema stays managed; WITH MANAGED ACCESS makes any schema managed.
            schema.setManagedAccess(properties.managedAccess() || schema.isManagedAccess());

            if (ctx.or_replace() != null && container.hasSchemaExact(ownName)
                    && !"INFORMATION_SCHEMA".equals(ownName)) {
                final Schema replaced = container.schemaExact(ownName);
                dropReplacedSchema(container, replaced);
            }
            container.addSchema(schema);
            if (source != null) {
                ddl.storeClonedData(schema, cloned);
                // The clone's members are granted what the source's are; the clone itself nothing (GrantNames).
                GrantNames.created(catalog, "SCHEMA", QualifiedName.join(schema.getDatabaseName(), schema.getName()));
                GrantNames.containerCloned(catalog, new String[] {source.getDatabaseName(), source.getName()},
                    new String[] {schema.getDatabaseName(), schema.getName()});
                // The clone's children keep their owners, except that the role that clones a pipe owns the clone
                // (documented).
                for (final Pipe pipe : schema.getPipes()) {
                    pipe.setOwner(catalog.currentRoleForOwner());
                }
            }
            // The creating role owns the schema, a clone too, unless a future OWNERSHIP grant names another.
            schema.setOwner(FutureGrants.ownerOfNewInDatabase(catalog, "SCHEMA",
                schema.getDatabaseName(), schema.getName()));
            logger.trace("Created schema: {}", schemaName);
            // Snowflake activates a newly created schema: it becomes the session's current schema,
            // in its containing database (live-verified: CURRENT_SCHEMA() changes right after).
            final String activatedDb = parts.length == 2 ? parts[0] : catalog.getCurrentDatabase();
            catalog.restoreContext(activatedDb, parts.length == 2 ? parts[1] : parts[0]);
        } catch (final RuntimeException e) {
            ddl.handleIfNotExists(ifNotExists, e, "object");
            logger.debug("Schema already exists (IF NOT EXISTS): {}", schemaName);
        }
        return null;
    }

    /**
     * Refuse a CREATE OR ALTER SCHEMA that writes a tag clause, before any tag it names is looked for:
     * {@code options CREATE OR ALTER and TAG are incompatible.} (live-verified, over a tag that does not exist too).
     *
     * @param statement the statement
     */
    public static void refuseOrAlterSchemaTags(final FrostlakeParser.StatementContext statement) {
        final FrostlakeParser.CreateStatementContext create = statement.ddlStatement() == null ? null
            : statement.ddlStatement().createStatement();
        if (create == null || create.or_alter() == null || create.SCHEMA() == null || create.STREAM() != null) {
            return;
        }
        for (final FrostlakeParser.SchemaPropertyContext property : create.schemaProperty()) {
            if (property.databaseProperty() != null && property.databaseProperty().tagList() != null) {
                throw new RuntimeException(SqlCompilationError.of("options CREATE OR ALTER and TAG are incompatible."));
            }
        }
    }

    /**
     * A CREATE OR ALTER SCHEMA over a schema that exists makes it the schema the statement writes: the properties it
     * names are set and every other one unset - a COMMENT, a retention, a parameter, MANAGED ACCESS - and the
     * session stays in its own schema, where a schema the statement creates becomes the current one
     * (live-verified). It takes no IF NOT EXISTS, no CLONE and no tag, and does not change whether the schema is
     * transient.
     *
     * @param ctx         the statement
     * @param ifNotExists whether it says IF NOT EXISTS
     * @return whether the schema existed and was altered; false where the statement creates it as a CREATE does
     */
    private boolean alterSchemaInPlace(final FrostlakeParser.CreateStatementContext ctx, final boolean ifNotExists) {
        if (ifNotExists) {
            throw new RuntimeException(SqlCompilationError.of("options IF NOT EXISTS and OR ALTER are incompatible."));
        }
        if (ctx.CLONE() != null) {
            throw new RuntimeException("Unsupported feature 'CREATE OR ALTER SCHEMA with CLONE'.");
        }
        final NamespaceProperties properties = NamespaceProperties.ofSchema(ctx.schemaProperty());
        properties.requireCatalogParameter(catalog);
        if (!properties.tags().isEmpty()) {
            throw new RuntimeException(SqlCompilationError.of("options CREATE OR ALTER and TAG are incompatible."));
        }
        final String[] parts = catalog.withoutAccount(queryExecutor.createdNameParts(ctx), 2);
        final String containerName = parts.length == 2 ? parts[0] : catalog.getCurrentDatabase();
        if (containerName == null) {
            return false;
        }
        final Database container = catalog.databaseExact(containerName);
        final String schemaName = parts[parts.length - 1];
        if (!container.hasSchemaExact(schemaName)) {
            return false;
        }
        SystemDatabase.refuseChange(containerName);
        final Schema schema = container.schemaExact(schemaName);
        queryExecutor.requireOwnership("SCHEMA", parts, null);
        final boolean transientSchema = ctx.TRANSIENT() != null || container.isTransientObject();
        if (transientSchema != schema.isTransientObject()) {
            throw new RuntimeException("SQL compilation error: Property 'TRANSIENT_DATA' cannot be changed in CREATE"
                + " OR ALTER.");
        }
        final Integer retention = requestedRetention(properties.retention(), transientSchema);
        schema.setDataRetentionTimeInDays(retention);
        schema.setComment(ddl.extractCommentFromList(properties.comments()));
        for (final String parameter : new ArrayList<>(schema.getParameters().entries().keySet())) {
            schema.getParameters().unset(parameter);
        }
        properties.applyParameters(schema.getParameters());
        schema.setManagedAccess(properties.managedAccess());
        ConditionalDdlOutcome.alteredInPlace();
        return true;
    }

    /**
     * The retention a CREATE SCHEMA asks for, judged up front: a negative value, one past the account's
     * limit, or one a transient schema cannot keep is refused. Null when the clause is absent.
     */
    private static Integer requestedRetention(final String written, final boolean transientSchema) {
        if (written == null) {
            return null;
        }
        if (written.startsWith("-")) {
            throw new RuntimeException(SqlCompilationError.invalidValueForParameter(
                written, "DATA_RETENTION_TIME_IN_DAYS"));
        }
        TransientRetentionLimit.requireWithinAccountLimit(written);
        TransientRetentionLimit.requireWithinTransientLimit(transientSchema, written);
        return Integer.valueOf(written);
    }

    /**
     * TEMPORARY, TEMP and VOLATILE PARSE before SCHEMA and are then refused — live's own shape.
     *
     * <p>The distinction matters because the two outcomes are told apart by their wording: a spelling
     * the grammar does not know dies as a syntax error naming the token that could not follow, while
     * these three produce a sentence that QUOTES THE PAIR — proof the words were read and the feature,
     * not the syntax, is what is missing. It carries no compilation prefix, unlike almost every other
     * refusal. LOCAL and GLOBAL sit on the far side of that line: they are syntax errors here, so the
     * grammar deliberately does not accept them before SCHEMA.
     */
    private void rejectUnsupportedSchemaModifier(final FrostlakeParser.CreateStatementContext ctx) {
        final String word;
        if (ctx.TEMPORARY() != null) {
            word = "TEMPORARY";
        } else if (ctx.TEMP() != null) {
            word = "TEMP";
        } else if (ctx.VOLATILE() != null) {
            word = "VOLATILE";
        } else {
            return;
        }
        throw new RuntimeException("Unsupported feature '" + word + " SCHEMA'.");
    }
}
