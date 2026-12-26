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

package dev.frostlake.executor.expressions;

/**
 * The members an IN's subquery answered, held for the IN's node once a row was tested against them: the subquery
 * reads nothing of the row around it, the statement holds its result, and the members are compared with the
 * subject under no collation, so the rows after that one are answered by the same set, looked up by hash. Held with
 * the statement's subquery results it was built from; an IN under other results is evaluated in full again.
 *
 * <p>Only a subject that is not NULL and that the set answers (see {@link PreparedInSet#answers}) is settled here:
 * a NULL subject and one of another kind are judged as before, member by member.
 */
final class SettledMembership {

    private final PreparedInSet members;
    private final SubqueryMemo results;

    /**
     * @param members the members the subquery answered
     * @param results the statement's subquery results the members were read from
     */
    SettledMembership(final PreparedInSet members, final SubqueryMemo results) {
        this.members = members;
        this.results = results;
    }

    /** @return whether the members were read from these results of the statement */
    boolean readFrom(final SubqueryMemo current) {
        return results == current;
    }

    /** @return the members */
    PreparedInSet members() {
        return members;
    }
}
