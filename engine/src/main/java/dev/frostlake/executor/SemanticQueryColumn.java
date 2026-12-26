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

/** A column a semantic view's query answers: the clause that asks for it, what computes it and its name. */
final class SemanticQueryColumn {

    /** METRICS, DIMENSIONS or FACTS. */
    final String clause;

    /** The expression over the columns of the query's inner relation. */
    final String text;

    /** The column's name. */
    final String name;

    SemanticQueryColumn(final String clause, final String text, final String name) {
        this.clause = clause;
        this.text = text;
        this.name = name;
    }
}
