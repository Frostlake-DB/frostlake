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

import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.SystemDatabase;
import dev.frostlake.metastore.model.Database;
import dev.frostlake.parser.FrostlakeParser;

import java.util.Locale;

import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.tree.ParseTree;
import org.antlr.v4.runtime.tree.TerminalNode;

/**
 * The refusals that keep the SNOWFLAKE database as the account ships it. A CREATE inside it is refused, since it is
 * a share and takes no object of an account's own:
 *
 * <pre>
 *   SQL execution error: Creating table on shared database 'SNOWFLAKE' is not allowed.
 * </pre>
 *
 * <p>The object is named by its kind in lower case, its words joined by an underscore: {@code table} for a
 * temporary one too, {@code file_format}, {@code masking_policy}, {@code materialized_view},
 * {@code database_role}, {@code schema}. OR REPLACE and IF NOT EXISTS change nothing, over a schema that exists
 * too. The statement must first name a place that exists: with no current schema it is refused for that, and in
 * a schema the database does not hold for the schema.
 */
final class SharedDatabaseCreates {

    private SharedDatabaseCreates() {
    }

    /**
     * Refuses a statement that creates an object in the SNOWFLAKE database.
     *
     * @param statement the statement
     * @param catalog   the catalog, for the session's current database and schema
     */
    static void refuse(final FrostlakeParser.StatementContext statement, final Catalog catalog) {
        ParseTree rule = statement;
        while (rule.getChildCount() > 0 && !(rule.getChild(0) instanceof TerminalNode)) {
            rule = rule.getChild(0);
        }
        if (rule.getChildCount() == 0
                || ((TerminalNode) rule.getChild(0)).getSymbol().getType() != FrostlakeParser.CREATE) {
            return;
        }
        boolean container = false;
        boolean database = false;
        for (int i = 1; i < rule.getChildCount(); i++) {
            final ParseTree child = rule.getChild(i);
            if (child instanceof TerminalNode) {
                final int type = ((TerminalNode) child).getSymbol().getType();
                if (type == FrostlakeParser.SCHEMA || database && type == FrostlakeParser.ROLE) {
                    container = true;
                }
                database = type == FrostlakeParser.DATABASE;
                continue;
            }
            if (child instanceof FrostlakeParser.IdentifierContext) {
                return;
            }
            final FrostlakeParser.QualifiedNameContext name = nameIn(child);
            if (name == null) {
                continue;
            }
            if (database) {
                return;
            }
            final String[] parts = ParseTreeText.qualifiedNameParts(name);
            final String inDatabase = parts.length == (container ? 2 : 3) ? parts[0] : catalog.getCurrentDatabase();
            if (parts.length > (container ? 2 : 3) || !SystemDatabase.is(inDatabase)) {
                return;
            }
            if (!container) {
                final String schema = parts.length >= 2 ? parts[parts.length - 2] : catalog.getCurrentSchema();
                final Database shared = catalog.getDatabase(inDatabase);
                if (schema == null || !shared.hasSchema(schema)) {
                    return;
                }
            }
            throw new RuntimeException("SQL execution error: Creating " + kindOf(statement) + " on shared database '"
                + SystemDatabase.NAME + "' is not allowed.");
        }
    }

    /**
     * Refuses a statement that changes a table or a view of the SNOWFLAKE database — a DROP, an ALTER, a COMMENT,
     * a TRUNCATE or a write of its rows — as the account refuses a write of a share's view:
     *
     * <pre>
     *   SQL access control error:
     *   Insufficient privileges to operate on view 'QUERY_HISTORY'. Provider share does not have sufficient privileges.
     * </pre>
     *
     * <p>and an ALTER that renames an object into that database, with the database's read-only sentence. A name
     * that reaches no table or view there is left to the statement's own answer.
     *
     * @param statement the statement
     * @param catalog   the catalog, for the session's current database and schema
     */
    static void refuseChange(final FrostlakeParser.StatementContext statement, final Catalog catalog) {
        ParseTree rule = statement;
        while (rule.getChildCount() > 0 && !(rule.getChild(0) instanceof TerminalNode)) {
            rule = rule.getChild(0);
        }
        if (rule.getChildCount() == 0) {
            return;
        }
        final int verb = ((TerminalNode) rule.getChild(0)).getSymbol().getType();
        if (verb != FrostlakeParser.DROP && verb != FrostlakeParser.ALTER && verb != FrostlakeParser.UNDROP
                && verb != FrostlakeParser.COMMENT && verb != FrostlakeParser.TRUNCATE
                && verb != FrostlakeParser.INSERT && verb != FrostlakeParser.UPDATE
                && verb != FrostlakeParser.DELETE && verb != FrostlakeParser.MERGE && verb != FrostlakeParser.COPY) {
            return;
        }
        if (verb == FrostlakeParser.ALTER) {
            refuseRenameInto(rule);
        }
        for (int i = 1; i < rule.getChildCount(); i++) {
            final ParseTree child = rule.getChild(i);
            if (child instanceof TerminalNode) {
                final int type = ((TerminalNode) child).getSymbol().getType();
                if (type == FrostlakeParser.DATABASE || type == FrostlakeParser.SCHEMA
                        || type == FrostlakeParser.WAREHOUSE || type == FrostlakeParser.USER
                        || type == FrostlakeParser.ROLE || type == FrostlakeParser.INTEGRATION
                        || type == FrostlakeParser.POOL || type == FrostlakeParser.ACCOUNT
                        || type == FrostlakeParser.SESSION || type == FrostlakeParser.SHARE) {
                    return;
                }
                continue;
            }
            if (child instanceof FrostlakeParser.IdentifierContext) {
                return;
            }
            final FrostlakeParser.QualifiedNameContext name = nameIn(child);
            if (name == null) {
                continue;
            }
            final String[] parts = ParseTreeText.qualifiedNameParts(name);
            final String inDatabase = parts.length == 3 ? parts[0] : catalog.getCurrentDatabase();
            final String inSchema = parts.length >= 2 ? parts[parts.length - 2] : catalog.getCurrentSchema();
            if (parts.length > 3 || inSchema == null || !SystemDatabase.is(inDatabase)) {
                return;
            }
            final Database shared = catalog.getDatabase(inDatabase);
            if (!shared.hasSchema(inSchema)) {
                return;
            }
            final String object = parts[parts.length - 1];
            final boolean view = shared.getSchema(inSchema).hasView(object);
            if (!view && !shared.getSchema(inSchema).hasTable(object)) {
                return;
            }
            throw new RuntimeException("SQL access control error:\nInsufficient privileges to operate on "
                + (view ? "view" : "table") + " '" + object + "'. Provider share does not have sufficient privileges.");
        }
    }

    /** Refuses an ALTER whose RENAME TO names a place in the SNOWFLAKE database. */
    private static void refuseRenameInto(final ParseTree node) {
        for (int i = 0; i + 2 < node.getChildCount(); i++) {
            final ParseTree word = node.getChild(i);
            final ParseTree to = node.getChild(i + 1);
            if (word instanceof TerminalNode && to instanceof TerminalNode
                    && ((TerminalNode) word).getSymbol().getType() == FrostlakeParser.RENAME
                    && ((TerminalNode) to).getSymbol().getType() == FrostlakeParser.TO) {
                final FrostlakeParser.QualifiedNameContext target = firstName(node.getChild(i + 2));
                if (target != null) {
                    final String[] parts = ParseTreeText.qualifiedNameParts(target);
                    if (parts.length == 3 && SystemDatabase.is(parts[0])) {
                        throw new RuntimeException(SystemDatabase.readOnly());
                    }
                }
            }
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (!(node.getChild(i) instanceof TerminalNode)) {
                refuseRenameInto(node.getChild(i));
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

    /** The name a rule of a CREATE writes its object by, or null where the rule is no name. */
    private static FrostlakeParser.QualifiedNameContext nameIn(final ParseTree child) {
        if (child instanceof FrostlakeParser.QualifiedNameContext) {
            return (FrostlakeParser.QualifiedNameContext) child;
        }
        final FrostlakeParser.ObjectNameContext written;
        if (child instanceof FrostlakeParser.ObjectNameContext) {
            written = (FrostlakeParser.ObjectNameContext) child;
        } else if (child instanceof FrostlakeParser.CreatedNameContext
                || child instanceof FrostlakeParser.CreatedPolicyNameContext
                || child instanceof FrostlakeParser.RoutineNameContext
                || child instanceof FrostlakeParser.DynamicTableNameContext
                || child instanceof FrostlakeParser.AlertNameContext
                || child instanceof FrostlakeParser.ContainerNameContext) {
            written = ((ParserRuleContext) child).getRuleContext(FrostlakeParser.ObjectNameContext.class, 0);
        } else {
            return null;
        }
        return written == null ? null : written.qualifiedName();
    }

    /** The object's kind as the refusal names it. */
    private static String kindOf(final FrostlakeParser.StatementContext statement) {
        String kind = StatementKindText.of(statement);
        if (kind.startsWith("CREATE ")) {
            kind = kind.substring("CREATE ".length());
        }
        if (kind.startsWith("TEMP") && !kind.startsWith("TEMPLATE")) {
            kind = kind.substring("TEMP".length());
        }
        return kind.trim().toLowerCase(Locale.ROOT).replace(' ', '_');
    }
}
