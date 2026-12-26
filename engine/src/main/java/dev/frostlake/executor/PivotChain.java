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

import java.util.ArrayList;
import java.util.List;

import org.antlr.v4.runtime.ParserRuleContext;

/**
 * The PIVOTs and UNPIVOTs written after a FROM item, in any number and order, each reshaping what the one before it
 * made (live-verified for two of them). The first is the item's own clause and the others follow it as steps.
 */
public final class PivotChain {

    private PivotChain() {
    }

    /**
     * The clauses in written order.
     *
     * @param ref the FROM item
     * @return each {@code pivotClause} and {@code unpivotClause}, none where the item has neither
     */
    static List<ParserRuleContext> clauses(final FrostlakeParser.TableReferenceContext ref) {
        final List<ParserRuleContext> clauses = new ArrayList<>();
        if (ref.pivotClause() != null) {
            clauses.add(ref.pivotClause());
        } else if (ref.unpivotClause() != null) {
            clauses.add(ref.unpivotClause());
        }
        for (final FrostlakeParser.PivotStepContext step : ref.pivotStep()) {
            clauses.add(step.pivotClause() != null ? step.pivotClause() : step.unpivotClause());
        }
        return clauses;
    }

    /** The alias written after a clause of the chain, counted from 0, or null. */
    static FrostlakeParser.PivotAliasContext aliasAfter(final FrostlakeParser.TableReferenceContext ref,
                                                        final int clause) {
        return clause == 0 ? ref.pivotAlias() : ref.pivotStep(clause - 1).pivotAlias();
    }

    /** The last alias written after a PIVOT, an UNPIVOT or a MATCH_RECOGNIZE of the item, or null. */
    static FrostlakeParser.PivotAliasContext lastAlias(final FrostlakeParser.TableReferenceContext ref) {
        for (int i = ref.pivotStep().size(); i > 0; i--) {
            if (aliasAfter(ref, i) != null) {
                return aliasAfter(ref, i);
            }
        }
        return ref.pivotAlias();
    }

    /**
     * The name the chain leaves its relation: the last alias written after a clause; an UNPIVOT with none keeps the
     * name of what it reads, and a PIVOT with none goes by the table's own (live-verified).
     *
     * @param ref         the FROM item
     * @param sourceAlias the item's alias, or null
     * @param tableName   the source table's own name
     * @return the name
     */
    static String name(final FrostlakeParser.TableReferenceContext ref, final String sourceAlias,
                       final String tableName) {
        String name = sourceAlias;
        final List<ParserRuleContext> clauses = clauses(ref);
        for (int i = 0; i < clauses.size(); i++) {
            if (aliasAfter(ref, i) != null) {
                name = ParseTreeText.getIdentifier(aliasAfter(ref, i).identifier());
            } else if (clauses.get(i) instanceof FrostlakeParser.PivotClauseContext) {
                name = null;
            }
        }
        return name == null ? tableName : name;
    }

    /** Whether the chain holds a PIVOT. */
    static boolean pivots(final FrostlakeParser.TableReferenceContext ref) {
        for (final ParserRuleContext clause : clauses(ref)) {
            if (clause instanceof FrostlakeParser.PivotClauseContext) {
                return true;
            }
        }
        return false;
    }

    /** Whether a PIVOT of the chain reads its columns off the rows, by {@code IN (ANY)}. */
    static boolean readsValuesFromRows(final FrostlakeParser.TableReferenceContext ref) {
        for (final ParserRuleContext clause : clauses(ref)) {
            if (readsValuesFromRows(clause)) {
                return true;
            }
        }
        return false;
    }

    /** Whether a clause is a PIVOT over {@code IN (ANY)}. */
    static boolean readsValuesFromRows(final ParserRuleContext clause) {
        return clause instanceof FrostlakeParser.PivotClauseContext
            && ((FrostlakeParser.PivotClauseContext) clause).pivotInList().ANY() != null;
    }

    /** The clauses as a plan's description lists them after their source: {@code  -> UNPIVOT -> PIVOT}. */
    static String described(final FrostlakeParser.TableReferenceContext ref) {
        final StringBuilder text = new StringBuilder();
        for (final ParserRuleContext clause : clauses(ref)) {
            text.append(clause instanceof FrostlakeParser.PivotClauseContext ? " -> PIVOT" : " -> UNPIVOT");
        }
        return text.toString();
    }

    /**
     * Whether an UNPIVOT of the chain reads what a PIVOT made.
     *
     * @param ref the FROM item
     * @return whether one does
     */
    public static boolean unpivotsAPivot(final FrostlakeParser.TableReferenceContext ref) {
        boolean pivoted = false;
        for (final ParserRuleContext clause : clauses(ref)) {
            if (clause instanceof FrostlakeParser.PivotClauseContext) {
                pivoted = true;
            } else if (pivoted) {
                return true;
            }
        }
        return false;
    }

    /** The FROM item a PIVOT is written after. */
    static FrostlakeParser.TableReferenceContext item(final FrostlakeParser.PivotClauseContext pivot) {
        return (FrostlakeParser.TableReferenceContext) (pivot.getParent() instanceof FrostlakeParser.PivotStepContext
            ? pivot.getParent().getParent() : pivot.getParent());
    }
}
