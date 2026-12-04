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

import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.storage.ResultSetColumn;
import dev.frostlake.storage.Row;

import java.util.List;

/**
 * A set operation's column that still projects one folded constant text. Read as a FLOAT, a text the plan folds
 * is the infinity of its sign where it is past the double's range (see ApproximateText), and live folds such a
 * text through a set operation whose every arm projects that same text: {@code x::FLOAT} over
 * {@code SELECT '2e308' AS x UNION ALL SELECT '2e308'}, its UNION, its INTERSECT, three such arms and an arm
 * reading a table all answer inf, while arms holding different texts — {@code '2e308'} beside {@code '1'}, or
 * beside {@code '2E308'} — are "Numeric value '2e308' is not recognized". An EXCEPT or MINUS answers its first
 * operand's rows alone, and folds that operand's text whatever the later ones project: {@code x::FLOAT} over
 * {@code SELECT '2e308' AS x EXCEPT SELECT '1'} answers inf (all live-verified).
 */
final class SetOperationFoldedTexts {

    private SetOperationFoldedTexts() {
    }

    /**
     * Marks each combined column every arm of which projects the same folded constant text.
     *
     * @param combined  the set operation's columns, replaced in place where marked
     * @param branches  every arm's own columns, positionally aligned with the combined ones
     * @param rows      every arm's rows
     * @param operators the set operation's operators
     */
    static void keep(final List<ResultSetColumn> combined, final List<List<ResultSetColumn>> branches,
                     final List<List<Row>> rows, final List<FrostlakeParser.SetOperatorContext> operators) {
        final List<List<ResultSetColumn>> answering = answeringArms(branches, operators);
        final List<List<Row>> answeringRows = answeringArms(rows, operators);
        for (int i = 0; i < combined.size(); i++) {
            if (!combined.get(i).isFoldedText() && allArmsFold(i, answering) && projectsOneText(i, answeringRows)) {
                combined.set(i, combined.get(i).withFoldedText());
            }
        }
    }

    /**
     * The arms whose rows the set operation answers: the first alone where every operator is an EXCEPT or a MINUS,
     * every arm otherwise.
     */
    private static <T> List<T> answeringArms(final List<T> arms,
                                             final List<FrostlakeParser.SetOperatorContext> operators) {
        if (arms.isEmpty() || operators.isEmpty()) {
            return arms;
        }
        for (final FrostlakeParser.SetOperatorContext operator : operators) {
            if (operator.EXCEPT() == null && operator.MINUS_KW() == null) {
                return arms;
            }
        }
        return arms.subList(0, 1);
    }

    /**
     * Whether any of the combined columns could be marked — every arm's column projects a folded text — so that
     * {@link #keep} needs the arms' rows to decide; decided from the arms' shapes alone.
     *
     * @param columns   how many columns the set operation combines
     * @param branches  every arm's own columns, positionally aligned with the combined ones
     * @param operators the set operation's operators
     * @return whether the rows are needed
     */
    static boolean needsRows(final int columns, final List<List<ResultSetColumn>> branches,
                             final List<FrostlakeParser.SetOperatorContext> operators) {
        final List<List<ResultSetColumn>> answering = answeringArms(branches, operators);
        for (int i = 0; i < columns; i++) {
            if (allArmsFold(i, answering)) {
                return true;
            }
        }
        return false;
    }

    private static boolean allArmsFold(final int column, final List<List<ResultSetColumn>> branches) {
        if (branches.isEmpty()) {
            return false;
        }
        for (final List<ResultSetColumn> branch : branches) {
            if (column >= branch.size() || !branch.get(column).isFoldedText()) {
                return false;
            }
        }
        return true;
    }

    private static boolean projectsOneText(final int column, final List<List<Row>> rows) {
        Object shared = null;
        for (final List<Row> branchRows : rows) {
            for (final Row row : branchRows) {
                final Object value = column < row.size() ? row.getValue(column) : null;
                if (!(value instanceof CharSequence)) {
                    return false;
                }
                final String text = value.toString();
                if (shared != null && !shared.equals(text)) {
                    return false;
                }
                shared = text;
            }
        }
        return true;
    }
}
