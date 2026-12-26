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

import dev.frostlake.executor.SqlCompilationError;
import dev.frostlake.parser.FrostlakeParser;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The properties a CREATE DATABASE, CREATE SCHEMA or CREATE SEQUENCE writes twice, refused by the statement's shape
 * alone: before any name it holds is judged or resolved, before the object or its container is looked up, and while
 * a block holding the statement compiles (live-verified):
 *
 * <pre>
 *   CREATE SCHEMA s COMMENT = 'a' COMMENT = 'b'                       duplicate property 'COMMENT';
 *   CREATE SCHEMA s foo = 1 foo = 2                                   duplicate property 'foo';
 *   CREATE SCHEMA s comment = 'a' COMMENT = 'b'                       (no repeat: two spellings)
 *   CREATE SEQUENCE q START = 1 COMMENT = 'a' COMMENT = 'b' START = 2  duplicate property 'COMMENT';
 *   CREATE SEQUENCE q start = 1 START = 2                             duplicate property 'SEQUENCE_START';
 *   CREATE SEQUENCE q ORDER NOORDER                                   duplicate property 'SEQUENCE_ORDER';
 * </pre>
 *
 * <p>A property is the same property when it is written in the same spelling, and is named as written; the bounds
 * and the ordering of a sequence are its own properties whatever their spelling, named SEQUENCE_START,
 * SEQUENCE_INCREMENT and SEQUENCE_ORDER (ORDER and NOORDER alike). Of several repeats the one written first a second
 * time is refused.
 */
public final class WrittenPropertyRepeats {

    private WrittenPropertyRepeats() {
    }

    /**
     * Refuses a CREATE DATABASE, SCHEMA or SEQUENCE that writes a property twice; any other statement passes.
     *
     * @param ctx a CREATE statement
     */
    static void require(final FrostlakeParser.CreateStatementContext ctx) {
        if (ctx.SEQUENCE() != null && ctx.STREAM() == null) {
            requireSequence(ctx);
        } else if (ctx.SCHEMA() != null && ctx.STREAM() == null) {
            final List<String> names = new ArrayList<String>();
            for (final FrostlakeParser.SchemaPropertyContext property : ctx.schemaProperty()) {
                if (property.databaseProperty() != null) {
                    addName(property.databaseProperty(), names);
                }
            }
            rejectRepeat(names);
        } else if (ctx.DATABASE() != null) {
            final List<String> names = new ArrayList<String>();
            for (final FrostlakeParser.DatabasePropertyContext property : ctx.databaseProperty()) {
                addName(property, names);
            }
            rejectRepeat(names);
        }
    }

    /**
     * Refuses an ALTER SCHEMA … SET that writes a property twice in the same spelling; any other statement passes:
     * {@code ALTER SCHEMA s SET COMMENT = 'a' COMMENT = 'b'} is {@code duplicate property 'COMMENT';}, on a branch of
     * a block that never runs too (live-verified).
     *
     * @param ctx an ALTER statement
     */
    static void requireAltered(final FrostlakeParser.AlterStatementContext ctx) {
        if (ctx.schemaAction() == null || ctx.schemaAction().SET() == null) {
            return;
        }
        final List<String> names = new ArrayList<String>();
        for (final FrostlakeParser.TableSetPropertyContext property : ctx.schemaAction().tableSetProperty()) {
            if (property.propertyName() != null) {
                names.add(property.propertyName().getText());
            }
        }
        rejectRepeat(names);
    }

    /**
     * Refuses the CREATE a statement holds when it writes a property twice, ahead of the session variables its
     * properties name: a repeat is refused even where a variable it names is not set (live-verified).
     *
     * @param statement a statement
     */
    public static void requireInStatement(final FrostlakeParser.StatementContext statement) {
        if (statement.ddlStatement() != null && statement.ddlStatement().createStatement() != null) {
            require(statement.ddlStatement().createStatement());
        }
    }

    private static void addName(final FrostlakeParser.DatabasePropertyContext property, final List<String> names) {
        if (property.DATA_RETENTION_TIME_IN_DAYS() != null) {
            names.add(property.DATA_RETENTION_TIME_IN_DAYS().getText());
        } else if (property.commentClause() != null) {
            names.add(property.commentClause().COMMENT().getText());
        } else if (property.COMMENT() != null) {
            // A COMMENT of NULL.
            names.add(property.COMMENT().getText());
        } else if (property.optionKey() != null) {
            names.add(property.optionKey().getText());
        }
    }

    private static void requireSequence(final FrostlakeParser.CreateStatementContext ctx) {
        final List<String> names = new ArrayList<String>();
        if (ctx.sequenceOptions() != null) {
            for (final FrostlakeParser.SequenceOptionContext option : ctx.sequenceOptions().sequenceOption()) {
                if (option.START() != null) {
                    names.add("SEQUENCE_START");
                } else if (option.INCREMENT() != null) {
                    names.add("SEQUENCE_INCREMENT");
                } else if (option.ORDER() != null || option.NOORDER() != null) {
                    names.add("SEQUENCE_ORDER");
                } else if (option.commentClause() != null) {
                    names.add(option.commentClause().COMMENT().getText());
                } else if (option.propertyName() != null) {
                    names.add(option.propertyName().getText());
                }
            }
        }
        for (final FrostlakeParser.CommentClauseContext comment : ctx.commentClause()) {
            names.add(comment.COMMENT().getText());
        }
        rejectRepeat(names);
    }

    /** Refuses the first name written a second time in the same spelling, named as written. */
    private static void rejectRepeat(final List<String> names) {
        final Set<String> seen = new HashSet<String>();
        for (final String name : names) {
            if (!seen.add(name)) {
                throw new RuntimeException(SqlCompilationError.duplicateProperty(name));
            }
        }
    }
}
