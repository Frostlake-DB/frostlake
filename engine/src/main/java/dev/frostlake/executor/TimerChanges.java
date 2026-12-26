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

/**
 * Whether a DDL statement may have changed what the task and alert timers follow: a task or an alert itself, or the
 * schema or the database one is in - dropped, replaced, renamed, moved, brought back. The timers are brought in line
 * with the catalog after such a statement (see {@code TaskScheduler#reconcile}), which walks every task and alert the
 * catalog holds. A statement that makes, drops or alters a table, a view, a stream, a sequence or a routine changes
 * none of them: a task names those in its text and reads them as it runs.
 */
final class TimerChanges {

    private TimerChanges() {
    }

    /**
     * Whether the timers need not be looked at after a DDL statement.
     *
     * @param ddl the statement
     * @return true for a CREATE or a DROP of a plain table, view, stream, sequence, procedure or function, for an
     *     ALTER TABLE, and for an ALTER TASK that suspends or resumes; false for everything else, which is followed
     *     as before
     */
    static boolean leavesTimers(final FrostlakeParser.DdlStatementContext ddl) {
        if (ddl.createStatement() != null) {
            return plain(DatabaseLocalStatements.objectWord(ddl.createStatement()));
        }
        if (ddl.dropStatement() != null) {
            return plain(DatabaseLocalStatements.objectWord(ddl.dropStatement()));
        }
        final FrostlakeParser.AlterStatementContext alter = ddl.alterStatement();
        if (alter == null) {
            return false;
        }
        if (alter.TASK() != null && alter.taskAction() != null
                && (alter.taskAction().SUSPEND() != null || alter.taskAction().RESUME() != null)) {
            // The scheduler was told of this one task as it was suspended or resumed, and armed or cancelled its
            // timer there.
            return true;
        }
        return alter.TABLE() != null && alter.tableAction() != null && alter.ICEBERG() == null;
    }

    private static boolean plain(final int word) {
        return word == FrostlakeParser.TABLE || word == FrostlakeParser.VIEW || word == FrostlakeParser.STREAM
            || word == FrostlakeParser.SEQUENCE || word == FrostlakeParser.PROCEDURE
            || word == FrostlakeParser.FUNCTION;
    }
}
