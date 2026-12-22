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
package dev.frostlake.values;

/** What a select reading a relation under an aggregation policy does that a query holding it as a subquery is judged by. */
public enum PolicedTrait {
    /** It is a DISTINCT without a GROUP BY. */
    DISTINCT,
    /** It hands the relation's rows out and reads the row of the query around it. */
    CORRELATED_ROWS,
    /** It aggregates into one group and reads the row of the query around it. */
    CORRELATED_AGGREGATE,
    /** It groups and reads the row of the query around it. */
    CORRELATED_GROUPING
}
