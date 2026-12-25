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

import dev.frostlake.executor.commands.DatabaseReplicationHandler;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.model.Database;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Sequence;
import dev.frostlake.metastore.model.Stream;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.parser.UnmodelledDropKind;
import dev.frostlake.replication.ReplicationRefusals;

import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.tree.ParseTree;
import org.antlr.v4.runtime.tree.TerminalNode;

/**
 * The refusals that keep a secondary database as its primary's last refresh left it. A secondary database is
 * read-only (documented): its content changes only when {@code ALTER DATABASE … REFRESH} replaces it. So every
 * statement that would make, change or drop an object in it, or write the rows of one of its tables, is refused
 * before it runs:
 *
 * <pre>
 *   Database 'SALES_REPLICA' is read-only
 * </pre>
 *
 * <p>One judgement serves every kind of statement, made on what the statement is written as: a CREATE, an ALTER, a
 * DROP, an UNDROP, a COMMENT, a TRUNCATE and an EXECUTE are judged by the first name they write and the kind's word
 * before it - a database's name is whole in one part, a schema's or a database role's in two, any other object's in
 * three, a column's in four, and a name of fewer parts stands in the session's current database; an INSERT, an
 * UPDATE, a DELETE, a MERGE and a COPY INTO a table by the table they write. An ALTER that renames an object into
 * the database, or swaps one with an object of it, changes it too. The objects of the account - a warehouse, a
 * user, a role, an integration - are in no database, and what reads is never judged: a query, SHOW, DESCRIBE, USE,
 * a clone of the database or of an object of it made elsewhere.
 *
 * <p>The secondary database itself is dropped and replaced as any database is, refreshed, renamed, and given a
 * comment and parameters, which are its own and not its primary's; and privileges are granted on it and on its
 * objects in its account, since a primary's grants are not replicated (documented). Its tags are its primary's.
 */
final class SecondaryDatabaseWrites {

    private SecondaryDatabaseWrites() {
    }

    /**
     * Refuses a statement that changes a secondary database or what it holds.
     *
     * @param statement the statement
     * @param executor  the executor, for the catalog and the names a statement computes
     */
    static void refuse(final FrostlakeParser.StatementContext statement, final QueryExecutor executor) {
        if (!Database.anySecondaryDeclared()) {
            return;
        }
        final Catalog catalog = executor.getCatalog();
        final FrostlakeParser.DmlStatementContext dml = statement.dmlStatement();
        if (dml != null) {
            refuseWrite(dml, executor);
            return;
        }
        final ParserRuleContext rule = changing(statement);
        if (rule == null) {
            return;
        }
        if (rule instanceof FrostlakeParser.DropClassStatementContext && !dropsSchemaObject(
                (FrostlakeParser.DropClassStatementContext) rule)) {
            return;
        }
        refuseRenameInto(rule, catalog);
        refuseStreamOnSecondary(rule, executor);
        boolean database = false;
        int whole = 3;
        for (int i = 1; i < rule.getChildCount(); i++) {
            final ParseTree child = rule.getChild(i);
            if (child instanceof TerminalNode) {
                final int word = ((TerminalNode) child).getSymbol().getType();
                if (word == FrostlakeParser.SCHEMA || database && word == FrostlakeParser.ROLE) {
                    whole = 2;
                    database = false;
                } else if (word == FrostlakeParser.COLUMN) {
                    whole = 4;
                } else if (word == FrostlakeParser.DATABASE) {
                    database = true;
                } else if (word == FrostlakeParser.SESSION && i + 1 < rule.getChildCount()
                        && rule.getChild(i + 1) instanceof TerminalNode
                        && ((TerminalNode) rule.getChild(i + 1)).getSymbol().getType() == FrostlakeParser.POLICY) {
                    // A session policy is a schema's object, which the session itself is not.
                    continue;
                } else if (word == FrostlakeParser.WAREHOUSE || word == FrostlakeParser.USER
                        || word == FrostlakeParser.ROLE || word == FrostlakeParser.INTEGRATION
                        || word == FrostlakeParser.POOL || word == FrostlakeParser.ACCOUNT
                        || word == FrostlakeParser.SESSION || word == FrostlakeParser.SHARE
                        || word == FrostlakeParser.MONITOR || word == FrostlakeParser.VOLUME) {
                    // An object of the account is in no database.
                    return;
                }
                continue;
            }
            if (child instanceof FrostlakeParser.IdentifierContext || namesAccountObject(child)) {
                return;
            }
            final String[] parts = nameParts(child, executor);
            if (parts == null) {
                continue;
            }
            if (database) {
                if (parts.length == 1) {
                    refuseDatabaseChange(rule, parts[0], catalog);
                }
                return;
            }
            if (parts.length > whole) {
                return;
            }
            final String in = parts.length == whole ? parts[0] : catalog.getCurrentDatabase();
            if (isSecondary(in, catalog)) {
                throw ReplicationRefusals.readOnly(in);
            }
            return;
        }
    }

    /**
     * Refuses a stream created, in whatever database, on a table or a view of a secondary database: the stream
     * would turn the tracking of changes on for an object that is its primary's to change.
     */
    private static void refuseStreamOnSecondary(final ParserRuleContext rule, final QueryExecutor executor) {
        for (int i = 0; i < rule.getChildCount(); i++) {
            if (!(rule.getChild(i) instanceof FrostlakeParser.StreamSourceContext)) {
                continue;
            }
            final String[] parts = resolved(
                ((FrostlakeParser.StreamSourceContext) rule.getChild(i)).objectName(), executor);
            if (parts == null || parts.length > 3) {
                return;
            }
            final Catalog catalog = executor.getCatalog();
            final String in = parts.length == 3 ? parts[0] : catalog.getCurrentDatabase();
            if (isSecondary(in, catalog)) {
                throw ReplicationRefusals.readOnly(in);
            }
            return;
        }
    }

    /**
     * Refuses a statement that consumes a stream a secondary database holds: the stream's offset would move, which
     * only a refresh moves. A query reads such a stream and leaves it where it stands.
     *
     * @param stream  the stream a writing statement reads
     * @param catalog the catalog
     */
    static void requireNoStreamConsumption(final Stream stream, final Catalog catalog) {
        if (!Database.anySecondaryDeclared()) {
            return;
        }
        for (final Database database : catalog.readAllDatabases()) {
            if (database.getReplicaOf() == null) {
                continue;
            }
            for (final Schema schema : database.getAllSchemas()) {
                if (schema.getStreamExact(stream.getName()) == stream) {
                    throw ReplicationRefusals.readOnly(database.getName());
                }
            }
        }
    }

    /**
     * Whether a DROP that names its kind by plain words drops an object a schema holds: a kind of the account - a
     * resource monitor, a share, a connection, a failover group - is in no database, and a class has no instance to
     * drop.
     */
    private static boolean dropsSchemaObject(final FrostlakeParser.DropClassStatementContext drop) {
        if (drop.droppedClass != null || drop.unmodelledKind() == null && drop.className() == null) {
            return false;
        }
        final UnmodelledDropKind kind = UnmodelledDropKind.of(drop);
        return kind != null && kind.isSchemaObject();
    }

    /** Whether a kind an ALTER or a COMMENT names by plain words is one of the account's. */
    private static boolean namesAccountObject(final ParseTree child) {
        if (child instanceof FrostlakeParser.UnmodelledKindContext) {
            return !UnmodelledDropKind.of((FrostlakeParser.UnmodelledKindContext) child).isSchemaObject();
        }
        if (child instanceof FrostlakeParser.CommentedKindContext) {
            final FrostlakeParser.UnmodelledCommentKindContext plain =
                ((FrostlakeParser.CommentedKindContext) child).unmodelledCommentKind();
            return plain != null && namesAccountObject(plain);
        }
        if (!(child instanceof FrostlakeParser.UnmodelledCommentKindContext)) {
            return false;
        }
        final FrostlakeParser.UnmodelledCommentKindContext kind = (FrostlakeParser.UnmodelledCommentKindContext) child;
        if (kind.APPLICATION() != null) {
            return true;
        }
        final UnmodelledDropKind named = kind.model == null ? null : UnmodelledDropKind.of(kind.model);
        return named != null && !named.isSchemaObject();
    }

    /**
     * Refuses a draw from a sequence a secondary database holds, which would move it.
     *
     * @param sequence the sequence about to be drawn from
     * @param catalog  the catalog
     */
    static void requireNoSequenceMove(final Sequence sequence, final Catalog catalog) {
        if (!Database.anySecondaryDeclared()) {
            return;
        }
        for (final Database database : catalog.readAllDatabases()) {
            if (database.getReplicaOf() == null) {
                continue;
            }
            for (final Schema schema : database.getAllSchemas()) {
                if (schema.getSequenceExact(sequence.getName()) == sequence) {
                    throw ReplicationRefusals.readOnly(database.getName());
                }
            }
        }
    }

    /**
     * The rule of a statement that changes what it names - one written CREATE, ALTER, DROP, UNDROP, COMMENT,
     * TRUNCATE or EXECUTE - or null for any other: a GRANT, a REVOKE, a query, a listing, a USE, a block.
     */
    private static ParserRuleContext changing(final FrostlakeParser.StatementContext statement) {
        ParseTree rule = statement;
        while (rule.getChildCount() > 0 && !(rule.getChild(0) instanceof TerminalNode)) {
            rule = rule.getChild(0);
        }
        if (rule.getChildCount() == 0 || !(rule instanceof ParserRuleContext)) {
            return null;
        }
        final int verb = ((TerminalNode) rule.getChild(0)).getSymbol().getType();
        return verb == FrostlakeParser.CREATE || verb == FrostlakeParser.ALTER || verb == FrostlakeParser.DROP
            || verb == FrostlakeParser.UNDROP || verb == FrostlakeParser.COMMENT || verb == FrostlakeParser.TRUNCATE
            || verb == FrostlakeParser.EXECUTE && statement.taskStatement() != null ? (ParserRuleContext) rule : null;
    }

    /**
     * A statement that names a secondary database itself: a DROP and a CREATE that replaces it are a database's own,
     * and an ALTER is refused unless it is one a secondary database takes.
     */
    private static void refuseDatabaseChange(final ParserRuleContext rule, final String name, final Catalog catalog) {
        if (!(rule instanceof FrostlakeParser.AlterStatementContext)) {
            return;
        }
        final FrostlakeParser.DatabaseActionContext action =
            ((FrostlakeParser.AlterStatementContext) rule).databaseAction();
        if (action == null) {
            return;
        }
        if (isSecondary(name, catalog) && action.replicationWord == null
                && !DatabaseReplicationHandler.secondaryTakes(action)) {
            throw ReplicationRefusals.readOnly(name);
        }
        if (action.SWAP() != null && action.identifier() != null) {
            final String with = SqlIdentifiers.canonical(action.identifier());
            if (isSecondary(with, catalog)) {
                throw ReplicationRefusals.readOnly(with);
            }
        }
    }

    /** Refuses an INSERT, an UPDATE, a DELETE, a MERGE or a COPY that writes a table of a secondary database. */
    private static void refuseWrite(final FrostlakeParser.DmlStatementContext dml, final QueryExecutor executor) {
        final ParserRuleContext written = (ParserRuleContext) dml.getChild(0);
        if (written instanceof FrostlakeParser.MultiTableInsertStatementContext) {
            refuseTargets(written, executor);
            return;
        }
        for (int i = 0; i < written.getChildCount(); i++) {
            final ParseTree child = written.getChild(i);
            if (child instanceof FrostlakeParser.ObjectNameContext) {
                refuseTable((FrostlakeParser.ObjectNameContext) child, executor);
                return;
            }
            if (!(child instanceof TerminalNode)) {
                // A COPY INTO a stage, or a name read as nothing.
                return;
            }
        }
    }

    /** Refuses a multi-table INSERT one of whose INTO clauses names a table of a secondary database. */
    private static void refuseTargets(final ParseTree node, final QueryExecutor executor) {
        if (node instanceof FrostlakeParser.MultiInsertIntoContext) {
            refuseTable(((FrostlakeParser.MultiInsertIntoContext) node).objectName(), executor);
            return;
        }
        if (node instanceof FrostlakeParser.SelectStatementContext) {
            return;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            refuseTargets(node.getChild(i), executor);
        }
    }

    private static void refuseTable(final FrostlakeParser.ObjectNameContext name, final QueryExecutor executor) {
        final String[] parts = resolved(name, executor);
        if (parts == null || parts.length > 3) {
            return;
        }
        final Catalog catalog = executor.getCatalog();
        final String in = parts.length == 3 ? parts[0] : catalog.getCurrentDatabase();
        if (isSecondary(in, catalog)) {
            throw ReplicationRefusals.readOnly(in);
        }
    }

    /**
     * Refuses an ALTER whose RENAME TO places its object in a secondary database, or whose SWAP WITH names an object
     * of one: a name of three parts by its first, a schema's of two by its first.
     */
    private static void refuseRenameInto(final ParserRuleContext rule, final Catalog catalog) {
        if (!(rule instanceof FrostlakeParser.AlterStatementContext)) {
            return;
        }
        final boolean schema = ((FrostlakeParser.AlterStatementContext) rule).schemaAction() != null;
        refuseRenameInto(rule, schema ? 2 : 3, catalog);
    }

    private static void refuseRenameInto(final ParseTree node, final int whole, final Catalog catalog) {
        for (int i = 0; i + 2 < node.getChildCount(); i++) {
            final ParseTree word = node.getChild(i);
            final ParseTree next = node.getChild(i + 1);
            if (!(word instanceof TerminalNode) || !(next instanceof TerminalNode)) {
                continue;
            }
            final int first = ((TerminalNode) word).getSymbol().getType();
            final int second = ((TerminalNode) next).getSymbol().getType();
            if (first == FrostlakeParser.RENAME && second == FrostlakeParser.TO
                    || first == FrostlakeParser.SWAP && second == FrostlakeParser.WITH) {
                final FrostlakeParser.QualifiedNameContext target = firstName(node.getChild(i + 2));
                if (target != null) {
                    final String[] parts = ParseTreeText.qualifiedNameParts(target);
                    if (parts.length == whole && isSecondary(parts[0], catalog)) {
                        throw ReplicationRefusals.readOnly(parts[0]);
                    }
                }
            }
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (!(node.getChild(i) instanceof TerminalNode)) {
                refuseRenameInto(node.getChild(i), whole, catalog);
            }
        }
    }

    /** The first name written below a node, or null where none is. */
    private static FrostlakeParser.QualifiedNameContext firstName(final ParseTree node) {
        if (node instanceof FrostlakeParser.QualifiedNameContext) {
            return (FrostlakeParser.QualifiedNameContext) node;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            final FrostlakeParser.QualifiedNameContext found = firstName(node.getChild(i));
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /** The parts of the name a rule of a statement writes its object by, or null where the rule is no name. */
    private static String[] nameParts(final ParseTree child, final QueryExecutor executor) {
        if (child instanceof FrostlakeParser.QualifiedNameContext) {
            return ParseTreeText.qualifiedNameParts((FrostlakeParser.QualifiedNameContext) child);
        }
        if (child instanceof FrostlakeParser.ObjectNameContext) {
            return resolved((FrostlakeParser.ObjectNameContext) child, executor);
        }
        if (child instanceof FrostlakeParser.CreatedNameContext
                || child instanceof FrostlakeParser.CreatedPolicyNameContext
                || child instanceof FrostlakeParser.RoutineNameContext
                || child instanceof FrostlakeParser.DynamicTableNameContext
                || child instanceof FrostlakeParser.AlertNameContext
                || child instanceof FrostlakeParser.ContainerNameContext
                || child instanceof FrostlakeParser.UndroppedNameContext
                || child instanceof FrostlakeParser.DropInstanceNameContext) {
            final FrostlakeParser.ObjectNameContext written =
                ((ParserRuleContext) child).getRuleContext(FrostlakeParser.ObjectNameContext.class, 0);
            if (written != null) {
                return resolved(written, executor);
            }
            final FrostlakeParser.QualifiedNameContext plain =
                ((ParserRuleContext) child).getRuleContext(FrostlakeParser.QualifiedNameContext.class, 0);
            return plain == null ? null : ParseTreeText.qualifiedNameParts(plain);
        }
        return null;
    }

    /** A name's canonical parts, an IDENTIFIER() reference read to what it names; null where it names nothing. */
    private static String[] resolved(final FrostlakeParser.ObjectNameContext name, final QueryExecutor executor) {
        if (name == null) {
            return null;
        }
        try {
            return executor.resolveObjectNameParts(name);
        } catch (final RuntimeException unresolved) {
            // A name that resolves to nothing is the statement's own to refuse.
            return null;
        }
    }

    private static boolean isSecondary(final String databaseName, final Catalog catalog) {
        return databaseName != null && catalog.hasDatabaseExact(databaseName)
            && catalog.databaseExact(databaseName).getReplicaOf() != null;
    }
}
