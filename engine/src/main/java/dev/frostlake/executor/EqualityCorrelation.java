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

import java.util.ArrayList;
import java.util.List;

/**
 * How a subquery reads the outer row when it reads it only through equalities written as conjuncts of its WHERE, each
 * an expression over its own relations equal to one over the outer row: {@code EXISTS (SELECT 1 FROM b WHERE b.id =
 * a.id AND b.k = a.v AND b.n > 3)}. Every other part of the subquery reads its own relations alone, so what it keeps
 * for an outer row is what it keeps for every outer row with equal keys, and the subquery can be computed once for all
 * of them (see {@link CorrelatedSubqueryRule#equalityCorrelation}).
 *
 * <p>A correlation may also carry a residual: conjuncts that read the outer row other than through the equalities,
 * {@code b.k > a.v} beside {@code b.id = a.id}. The rows the subquery keeps are then computed once with the columns
 * the residual reads, and an outer row tests the residual over the rows of its own keys alone (see
 * {@link CorrelatedSubqueryRule#residualCorrelation}).
 */
public final class EqualityCorrelation {

    private final List<String> innerKeys;
    private final List<String> outerKeys;
    private final String from;
    private final List<String> otherConjuncts;
    private final String aggregateItem;
    private final boolean rowPerKeptRow;
    private final String memberItem;
    private final List<String> residual = new ArrayList<>();
    private final List<String> residualItems = new ArrayList<>();
    private String aggregateOverArguments;
    private final List<String> aggregateArguments = new ArrayList<>();

    /**
     * @param innerKeys      each equality's side over the subquery's relations, as written
     * @param outerKeys      each equality's side over the outer row, as written, in the same order
     * @param from           the subquery's FROM clause after the keyword, as written
     * @param otherConjuncts the WHERE's other conjuncts, as written
     * @param aggregateItem  the select list's one item when it is an aggregate expression, as written, or null
     * @param rowPerKeptRow  whether no select item aggregates, so the subquery answers a row for each row it keeps
     * @param memberItem     the select list's one item when it is an expression that aggregates nothing, as
     *                       written, or null: the member an IN over the subquery compares with
     */
    public EqualityCorrelation(final List<String> innerKeys, final List<String> outerKeys, final String from,
                               final List<String> otherConjuncts, final String aggregateItem,
                               final boolean rowPerKeptRow, final String memberItem) {
        this.innerKeys = new ArrayList<>(innerKeys);
        this.outerKeys = new ArrayList<>(outerKeys);
        this.from = from;
        this.otherConjuncts = new ArrayList<>(otherConjuncts);
        this.aggregateItem = aggregateItem;
        this.rowPerKeptRow = rowPerKeptRow;
        this.memberItem = memberItem;
    }

    /**
     * @param conjuncts the conjuncts reading the outer row other than the equalities, each over the columns
     *                  {@code "$R<n>"} of the items
     * @param items     each column's expression over the subquery's relations, as written, in column order
     * @return this correlation with those conjuncts as its residual
     */
    public EqualityCorrelation withResidual(final List<String> conjuncts, final List<String> items) {
        final EqualityCorrelation copy = new EqualityCorrelation(innerKeys, outerKeys, from, otherConjuncts,
            aggregateItem, rowPerKeptRow, memberItem);
        copy.residual.addAll(conjuncts);
        copy.residualItems.addAll(items);
        return copy;
    }

    /**
     * @param overArguments the aggregate item with each aggregate's argument written as the column {@code "$A<n>"}
     * @param arguments     each argument's expression over the subquery's relations, as written, in column order
     * @return this correlation with its aggregate item over those columns as well
     */
    public EqualityCorrelation withAggregateArguments(final String overArguments, final List<String> arguments) {
        final EqualityCorrelation copy = withResidual(residual, residualItems);
        copy.aggregateOverArguments = overArguments;
        copy.aggregateArguments.addAll(arguments);
        return copy;
    }

    /**
     * @return the aggregate item with each aggregate's argument written as the column {@code "$A<n>"} of
     *         {@link #residualAggregateRowsQuery}'s rows, or null where the item is not read that way
     */
    public String getAggregateOverArguments() {
        return aggregateOverArguments;
    }

    /**
     * @param heldKeys a conjunct read ahead of the other conjuncts, or null for none
     * @return the query of the inner keys, the residual's columns and the aggregates' arguments of each row the other
     *         conjuncts keep, the keys first
     */
    public String residualAggregateRowsQuery(final String heldKeys) {
        final StringBuilder items = new StringBuilder();
        for (int i = 0; i < residualItems.size(); i++) {
            items.append(", ").append(residualItems.get(i)).append(" AS \"$R").append(i).append('"');
        }
        for (int i = 0; i < aggregateArguments.size(); i++) {
            items.append(", ").append(aggregateArguments.get(i)).append(" AS \"$A").append(i).append('"');
        }
        return "SELECT " + String.join(", ", innerKeys) + items + " FROM " + from + filter(heldKeys);
    }

    /** @return how many columns the aggregates' arguments take */
    public int aggregateArgumentCount() {
        return aggregateArguments.size();
    }

    /**
     * @return the conjuncts reading the outer row other than the equalities, joined by AND, each part reading the
     *         subquery's relations alone written as the column {@code "$R<n>"} of {@link #residualRowsQuery}'s rows
     *         after the keys; null where the equalities are the subquery's only reading of the outer row
     */
    public String getResidual() {
        if (residual.isEmpty()) {
            return null;
        }
        final StringBuilder text = new StringBuilder();
        for (int i = 0; i < residual.size(); i++) {
            text.append(i > 0 ? " AND (" : "(").append(residual.get(i)).append(')');
        }
        return text.toString();
    }

    /** @return the conjuncts {@link #getResidual} joins, each as it writes them */
    public List<String> residualConjuncts() {
        return new ArrayList<>(residual);
    }

    /**
     * @param conjunct      one of the {@link #residualConjuncts}
     * @param items         the residual's columns the conjunct reads, by their position
     * @param outerRelation the stored relation the outer row is read from, spelled for a FROM clause with the name the
     *                      conjunct reads it by
     * @return the query answering a row where some row of the subquery's relations and some row of the outer relation
     *         satisfy the conjunct together, whatever their keys and the subquery's other conjuncts
     */
    public String residualPairQuery(final String conjunct, final List<Integer> items, final String outerRelation) {
        final StringBuilder columns = new StringBuilder();
        for (final Integer item : items) {
            columns.append(columns.length() == 0 ? "" : ", ").append(residualItems.get(item)).append(" AS \"$R")
                .append(item).append('"');
        }
        return "SELECT 1 FROM (SELECT " + (columns.length() == 0 ? "1 AS \"$ONE\"" : columns) + " FROM " + from
            + ") AS \"$INNER\" JOIN " + outerRelation + " ON " + conjunct + " LIMIT 1";
    }

    /**
     * @param index         which of the equalities
     * @param outerRelation the stored relation the outer row is read from, spelled for a FROM clause with the name
     *                      the equality's outer side reads it by
     * @return the query answering a row where some row of the subquery's relations and some row of the outer table
     *         satisfy the equality together, whatever the subquery's other conjuncts
     */
    public String keyPairQuery(final int index, final String outerRelation) {
        return "SELECT 1 FROM (SELECT " + innerKeys.get(index) + " AS \"$K\" FROM " + from + ") AS \"$INNER\" JOIN "
            + "(SELECT " + outerKeys.get(index) + " AS \"$O\" FROM " + outerRelation
            + ") AS \"$OUTER\" ON \"$INNER\".\"$K\" = \"$OUTER\".\"$O\" LIMIT 1";
    }

    /** @return how many columns the residual reads */
    public int residualItemCount() {
        return residualItems.size();
    }

    /**
     * @param heldKeys a conjunct read ahead of the other conjuncts, or null for none
     * @return the query of the inner keys and the residual's columns of each row the other conjuncts keep, the keys
     *         first
     */
    public String residualRowsQuery(final String heldKeys) {
        final StringBuilder items = new StringBuilder();
        for (int i = 0; i < residualItems.size(); i++) {
            items.append(", ").append(residualItems.get(i)).append(" AS \"$R").append(i).append('"');
        }
        return "SELECT " + String.join(", ", innerKeys) + items + " FROM " + from + filter(heldKeys);
    }

    /**
     * @param heldKeys a conjunct read ahead of the other conjuncts, or null for none
     * @return {@link #residualRowsQuery} over the rows the other conjuncts keep, the select list's one member
     *         ({@link #getMemberItem}) after the residual's columns as the column {@code "$MEMBER"}
     */
    public String residualMembersQuery(final String heldKeys) {
        final StringBuilder items = new StringBuilder();
        for (int i = 0; i < residualItems.size(); i++) {
            items.append(", ").append(residualItems.get(i)).append(" AS \"$R").append(i).append('"');
        }
        return "SELECT " + String.join(", ", innerKeys) + items + ", " + memberItem + " AS \"$MEMBER\" FROM " + from
            + filter(heldKeys);
    }

    /** @return the select list's one item an IN compares with, or null when the select list is anything else */
    public String getMemberItem() {
        return memberItem;
    }

    /**
     * @return the query of the inner keys and the member of each row the subquery's other conjuncts keep, the keys
     *         first
     */
    public String membersQuery() {
        return membersQuery(null);
    }

    /**
     * @param heldKeys a conjunct read ahead of the other conjuncts, or null for none
     * @return {@link #membersQuery()} over the rows the conjunct keeps as well
     */
    public String membersQuery(final String heldKeys) {
        return "SELECT " + String.join(", ", innerKeys) + ", " + memberItem + " FROM " + from + filter(heldKeys);
    }

    /** @return the equalities' sides over the subquery's relations, as written */
    public List<String> getInnerKeys() {
        return new ArrayList<>(innerKeys);
    }

    /**
     * @return whether no select item aggregates: only then is the subquery's existence for an outer row whether an
     *         inner row it keeps has the row's keys, where an aggregate's one row exists for every outer row
     */
    public boolean answersARowPerKeptRow() {
        return rowPerKeptRow;
    }

    /** @return the equalities' sides over the outer row, as written */
    public List<String> getOuterKeys() {
        return new ArrayList<>(outerKeys);
    }

    /** @return how many equalities correlate the subquery */
    public int keyCount() {
        return innerKeys.size();
    }

    /** @return the select list's one aggregate item, or null when the select list is anything else */
    public String getAggregateItem() {
        return aggregateItem;
    }

    /**
     * @return every text the subquery computes over its own relations: the inner keys, the other conjuncts and the
     *         residual's columns
     */
    public List<String> innerTexts() {
        final List<String> texts = new ArrayList<>(otherConjuncts);
        texts.addAll(innerKeys);
        texts.addAll(residualItems);
        texts.addAll(aggregateArguments);
        return texts;
    }

    /** @return the query of the inner keys of every row of the subquery's relations, whatever its conjuncts keep */
    public String everyKeyQuery() {
        return "SELECT " + String.join(", ", innerKeys) + " FROM " + from;
    }

    /**
     * @return the query of the inner keys the subquery's other conjuncts keep, one row for each row they keep
     */
    public String keysQuery() {
        return keysQuery(null);
    }

    /**
     * @param heldKeys a conjunct read ahead of the other conjuncts, or null for none
     * @return {@link #keysQuery()} over the rows the conjunct keeps as well
     */
    public String keysQuery(final String heldKeys) {
        return "SELECT " + String.join(", ", innerKeys) + " FROM " + from + filter(heldKeys);
    }

    /**
     * @return the query of the aggregate item's value for each combination of inner keys the other conjuncts keep,
     *         the keys first
     */
    public String groupedQuery() {
        return groupedQuery(null);
    }

    /**
     * @param heldKeys a conjunct read ahead of the other conjuncts, or null for none
     * @return {@link #groupedQuery()} over the rows the conjunct keeps as well
     */
    public String groupedQuery(final String heldKeys) {
        final String keys = String.join(", ", innerKeys);
        return "SELECT " + keys + ", " + aggregateItem + " FROM " + from + filter(heldKeys) + " GROUP BY " + keys;
    }

    /** @return the query counting the rows the subquery's other conjuncts keep */
    public String countQuery() {
        return "SELECT COUNT(*) FROM " + from + filter(null);
    }

    /** The WHERE of the other conjuncts, a conjunct read ahead of them first where one is given. */
    private String filter(final String heldKeys) {
        final List<String> conjuncts = new ArrayList<>();
        if (heldKeys != null) {
            conjuncts.add(heldKeys);
        }
        conjuncts.addAll(otherConjuncts);
        if (conjuncts.isEmpty()) {
            return "";
        }
        final StringBuilder where = new StringBuilder(" WHERE ");
        for (int i = 0; i < conjuncts.size(); i++) {
            where.append(i > 0 ? " AND (" : "(").append(conjuncts.get(i)).append(')');
        }
        return where.toString();
    }
}
