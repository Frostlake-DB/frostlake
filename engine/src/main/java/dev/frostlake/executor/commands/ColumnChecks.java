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

import dev.frostlake.executor.ParseTreeText;
import dev.frostlake.executor.SqlCompilationError;
import dev.frostlake.executor.SqlIdentifiers;
import dev.frostlake.metastore.model.CheckConstraint;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.parser.FrostlakeParser;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.tree.ParseTree;

import java.util.List;
import java.util.Set;

/**
 * What the CHECK constraints of a table ask of a statement that drops or adds a column (live-verified): a check that
 * reads the dropped column alone goes with it, one that reads another column too keeps it, and a check written in a
 * column's definition reads that column and no other.
 */
public final class ColumnChecks {

    private ColumnChecks() {
    }

    /**
     * Refuses to drop a column that a check reads together with another column.
     *
     * @param table    the table
     * @param dropping the names of the columns the statement drops, the first of them that is kept being reported
     */
    static void refuseDropped(final Table table, final Set<String> dropping) {
        for (final String column : dropping) {
            for (final CheckConstraint check : table.getCheckConstraints()) {
                final List<String> read = check.getReferencedColumns();
                if (read.size() > 1 && read.contains(column)) {
                    throw new RuntimeException(SqlCompilationError.inline("Attempting to drop column " + column
                        + " which is used in a multi-column CHECK constraint " + check.getName()
                        + ". Please drop the constraint before dropping the column."));
                }
            }
        }
    }

    /**
     * Refuses a CREATE OR ALTER TABLE whose column list declares a check, on a column or on the table: a CHECK
     * constraint cannot be specified there (documented).
     *
     * @param columnList the statement's column list, or null where it has none
     */
    static void refuseOnOrAlter(final FrostlakeParser.ColumnListContext columnList) {
        if (columnList == null) {
            return;
        }
        for (final FrostlakeParser.ColumnOrConstraintContext item : columnList.columnOrConstraint()) {
            boolean declared = item.tableConstraint() != null && item.tableConstraint().checkConstraint() != null;
            if (item.columnDef() != null) {
                for (final FrostlakeParser.ColumnConstraintContext constraint : item.columnDef().columnConstraint()) {
                    declared = declared || constraint.CHECK() != null;
                }
            }
            if (declared) {
                throw new RuntimeException("Unsupported feature 'CREATE OR ALTER TABLE with CHECK constraints'.");
            }
        }
    }

    /**
     * Refuses a statement that loads files into a table with a check: a COPY INTO such a table fails, and so does
     * the creation of a pipe that loads it (documented).
     *
     * @param table     the table loaded
     * @param statement what loads it, as the refusal names it
     */
    public static void refuseLoadInto(final Table table, final String statement) {
        if (!table.getCheckConstraints().isEmpty()) {
            throw new RuntimeException("Unsupported feature '" + statement + " on a table with CHECK constraints'.");
        }
    }

    /**
     * Refuses a check that reads a name the table has no column of, at the name.
     *
     * @param expression  the check's condition
     * @param columnNames the table's columns
     */
    static void requireKnownColumns(final ParseTree expression, final List<String> columnNames) {
        if (expression instanceof FrostlakeParser.QualifiedNameExprContext) {
            final FrostlakeParser.QualifiedNameExprContext read = (FrostlakeParser.QualifiedNameExprContext) expression;
            final String[] parts = ParseTreeText.qualifiedNameParts(read.qualifiedName());
            final String last = parts[parts.length - 1];
            if (!columnNames.contains(last)) {
                final Token start = read.getStart();
                throw new RuntimeException(SqlCompilationError.invalidIdentifier(start.getLine(),
                    start.getCharPositionInLine(), SqlIdentifiers.spellCanonical(last)));
            }
            return;
        }
        for (int i = 0; i < expression.getChildCount(); i++) {
            requireKnownColumns(expression.getChild(i), columnNames);
        }
    }

    /**
     * Refuses a constraint an ALTER TABLE adds under a name one of the table's constraints has.
     *
     * @param table the table
     * @param named the added constraint's name, or null where it is given none
     */
    static void requireFreeName(final Table table, final FrostlakeParser.ConstraintNameContext named) {
        if (named == null) {
            return;
        }
        final String name = ParseTreeText.getIdentifier(named.identifier());
        if (table.hasConstraintNamed(name)) {
            throw ColumnDefinitionParser.constraintNameTaken(name, false, table.getName());
        }
    }

    /**
     * Refuses a check of a column's definition that reads another column.
     *
     * @param check  the check
     * @param column the column whose definition holds it
     */
    static void requireOwnColumn(final CheckConstraint check, final String column) {
        for (final String read : check.getReferencedColumns()) {
            if (!read.equals(column)) {
                throw new RuntimeException(SqlCompilationError.of(
                    "Cannot specify more than one referencing column for inline constraints\n"));
            }
        }
    }
}
