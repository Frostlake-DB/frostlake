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

import dev.frostlake.executor.expressions.ColumnReferenceExpression;
import dev.frostlake.executor.expressions.Expression;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The columns of a relation its clustering key names as they are: the keys of CLUSTER BY that are a column's bare
 * name. A scan keeps each stored chunk's least and greatest value of these (see
 * {@link dev.frostlake.storage.ChunkBounds}); a key that is an expression over a column - {@code LEFT(c, 4)},
 * {@code TO_DATE(ts)} - has none.
 */
final class ClusteringColumns {

    private ClusteringColumns() {
    }

    /**
     * The positions of the key's plain columns.
     *
     * @param keys    the key's expressions, each as written after CLUSTER BY
     * @param columns the relation's column names, in order
     * @return the positions in the keys' order, or null where no key is a column's name
     */
    static int[] of(final List<String> keys, final List<String> columns) {
        if (keys == null || keys.isEmpty()) {
            return null;
        }
        final List<Integer> found = new ArrayList<Integer>();
        for (final String key : keys) {
            final Expression parsed;
            try {
                parsed = ExpressionEvaluator.parse(key);
            } catch (final RuntimeException unreadable) {
                continue;
            }
            if (parsed == null || parsed.getClass() != ColumnReferenceExpression.class) {
                continue;
            }
            final ColumnReferenceExpression reference = (ColumnReferenceExpression) parsed;
            if (reference.isQualified() || reference.getColumnName() == null) {
                continue;
            }
            final int at = columns.indexOf(nameOf(reference.getColumnName()));
            if (at >= 0 && !found.contains(Integer.valueOf(at))) {
                found.add(Integer.valueOf(at));
            }
        }
        if (found.isEmpty()) {
            return null;
        }
        final int[] positions = new int[found.size()];
        for (int i = 0; i < positions.length; i++) {
            positions[i] = found.get(i).intValue();
        }
        return positions;
    }

    /**
     * The name of the column a bare reference names: as written between its quotation marks, or folded to upper
     * case where it has none.
     *
     * @param written the reference's column name as written
     * @return the column's name
     */
    static String nameOf(final String written) {
        final boolean quoted = written.length() > 1 && written.startsWith("\"") && written.endsWith("\"");
        return quoted ? written.substring(1, written.length() - 1) : written.toUpperCase(Locale.ROOT);
    }
}
