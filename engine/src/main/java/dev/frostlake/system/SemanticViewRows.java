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

package dev.frostlake.system;

import dev.frostlake.executor.ShowResultHelpers;
import dev.frostlake.metastore.model.SemanticExpression;
import dev.frostlake.metastore.model.SemanticExpressionKind;
import dev.frostlake.metastore.model.SemanticRelationship;
import dev.frostlake.metastore.model.SemanticTable;
import dev.frostlake.metastore.model.SemanticView;
import dev.frostlake.storage.Row;
import dev.frostlake.values.VariantValue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * The rows one semantic view gives the INFORMATION_SCHEMA SEMANTIC_* views, in each view's column order
 * (live-verified):
 *
 * <ul>
 *   <li>SEMANTIC_VIEWS - the view, its owner, creation instant and comment; MAX_STALENESS_SEC and the two AI_*
 *       columns NULL;</li>
 *   <li>SEMANTIC_TABLES - one row per logical table: its alias, the base table, the primary key, synonyms and
 *       unique keys as arrays (NULL where the clause is absent), DISTINCT_RANGES an empty array;</li>
 *   <li>SEMANTIC_DIMENSIONS, SEMANTIC_FACTS, SEMANTIC_METRICS - one row per item: its table (an empty text for a
 *       derived metric, which belongs to none), name, data type, expression as written, synonyms, comment and
 *       access modifier;</li>
 *   <li>SEMANTIC_RELATIONSHIPS - one row per relationship with its foreign and referenced keys.</li>
 * </ul>
 *
 * Every column the model does not hold (labels, Cortex Search bindings, level-of-detail dimensions, imports) is
 * NULL.
 */
final class SemanticViewRows {

    private SemanticViewRows() {
    }

    /**
     * The rows a semantic view gives the named INFORMATION_SCHEMA view.
     *
     * @param viewName     SEMANTIC_VIEWS, SEMANTIC_TABLES, SEMANTIC_DIMENSIONS, SEMANTIC_FACTS, SEMANTIC_METRICS or
     *                     SEMANTIC_RELATIONSHIPS
     * @param databaseName the database holding it
     * @param schemaName   the schema holding it
     * @param view         the semantic view
     * @return its rows, none for another view name
     */
    static List<Row> of(final String viewName, final String databaseName, final String schemaName,
                        final SemanticView view) {
        final List<Row> rows = new ArrayList<Row>();
        final String name = view.getName();
        switch (viewName) {
            case "SEMANTIC_VIEWS":
                rows.add(new Row(databaseName, schemaName, name, view.getOwner(),
                    ShowResultHelpers.createdOn(view.getCreatedTime()), view.getComment(), null, null, null));
                break;
            case "SEMANTIC_TABLES":
                for (final SemanticTable table : view.getTables()) {
                    rows.add(new Row(databaseName, schemaName, name, table.getAlias(), table.getDatabaseName(),
                        table.getSchemaName(), table.getTableName(), textArray(table.getPrimaryKey()),
                        textArray(table.getSynonyms()), keyArrays(table.getUniqueKeys()), VariantValue.of("[]"),
                        table.getComment(), null, null, null, null, null));
                }
                break;
            case "SEMANTIC_DIMENSIONS":
                for (final SemanticExpression item : items(view, SemanticExpressionKind.DIMENSION, null)) {
                    rows.add(new Row(databaseName, schemaName, name, item.getTable(), item.getName(),
                        item.getDataType(), item.getExpression(), textArray(item.getSynonyms()), item.getComment(),
                        null, null, null, null, null, null, null, access(item), null));
                }
                break;
            case "SEMANTIC_FACTS":
                for (final SemanticExpression item : items(view, SemanticExpressionKind.FACT, null)) {
                    rows.add(new Row(databaseName, schemaName, name, item.getTable(), item.getName(),
                        item.getDataType(), item.getExpression(), textArray(item.getSynonyms()), item.getComment(),
                        null, access(item), null, null, null));
                }
                break;
            case "SEMANTIC_METRICS":
                for (final SemanticExpression item : items(view, SemanticExpressionKind.METRIC,
                        SemanticExpressionKind.DERIVED_METRIC)) {
                    rows.add(new Row(databaseName, schemaName, name, item.getTable() == null ? "" : item.getTable(),
                        item.getName(), item.getDataType(), item.getExpression(), textArray(item.getSynonyms()),
                        item.getComment(), null, null, null, access(item), null));
                }
                break;
            case "SEMANTIC_RELATIONSHIPS":
                for (final SemanticRelationship relationship : view.getRelationships()) {
                    rows.add(new Row(databaseName, schemaName, name, relationship.getName(), relationship.getTable(),
                        textArray(relationship.getForeignKey()), relationship.getRefTable(),
                        textArray(relationship.getRefKey()), null));
                }
                break;
            default:
                break;
        }
        return rows;
    }

    /** The view's items of a kind (or of either of two), by table and then by name. */
    private static List<SemanticExpression> items(final SemanticView view, final SemanticExpressionKind kind,
                                                  final SemanticExpressionKind alsoKind) {
        final List<SemanticExpression> found = new ArrayList<SemanticExpression>();
        for (final SemanticExpression expression : view.getExpressions()) {
            if (expression.getKind() == kind || expression.getKind() == alsoKind) {
                found.add(expression);
            }
        }
        Collections.sort(found, new Comparator<SemanticExpression>() {
            @Override
            public int compare(final SemanticExpression a, final SemanticExpression b) {
                final String left = a.getTable() == null ? "" : a.getTable();
                final String right = b.getTable() == null ? "" : b.getTable();
                final int byTable = left.compareTo(right);
                return byTable != 0 ? byTable : a.getName().compareTo(b.getName());
            }
        });
        return found;
    }

    private static String access(final SemanticExpression item) {
        return item.isPrivateAccess() ? "PRIVATE" : "PUBLIC";
    }

    /** Texts as an ARRAY cell, or NULL where there are none. */
    private static VariantValue textArray(final List<String> texts) {
        return texts.isEmpty() ? null : VariantValue.of(jsonTexts(texts));
    }

    /** Key lists as an ARRAY of ARRAYs, or NULL where there are none. */
    private static VariantValue keyArrays(final List<List<String>> keys) {
        if (keys.isEmpty()) {
            return null;
        }
        final StringBuilder out = new StringBuilder("[");
        for (final List<String> key : keys) {
            out.append(out.length() > 1 ? "," : "").append(jsonTexts(key));
        }
        return VariantValue.of(out.append(']').toString());
    }

    private static String jsonTexts(final List<String> texts) {
        final StringBuilder out = new StringBuilder("[");
        for (final String text : texts) {
            out.append(out.length() > 1 ? "," : "").append('"')
                .append(text.replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
        }
        return out.append(']').toString();
    }
}
