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
package dev.frostlake.task;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.storage.ResultSet;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * SHOW TASKS names the tasks a task is related to - its predecessors, the root it finalizes, its finalizer - by their
 * fully qualified names, each part spelled as an identifier: a task created under a quoted name that needs its quotes
 * keeps them, so the name read from the listing addresses the same task.
 */
public class QuotedTaskRelationsTest extends BaseDatabaseTest {

    private String taskCell(final String task, final String column) {
        final ResultSet tasks = engine.executeQuery("SHOW TASKS LIKE '" + task + "'");
        return cell(tasks, soleRowWhere(tasks, "name", task), column);
    }

    @Test
    public void aPredecessorCreatedUnderAQuotedNameKeepsItsQuotes() {
        assumeFalse(isLiveSnowflake(), "SHOW TASKS is not run on the live account");
        engine.execute("CREATE TASK \"kid\" AS SELECT 1");
        engine.execute("CREATE TASK plain AFTER \"kid\" AS SELECT 1");
        engine.execute("CREATE TASK \"a b\" AFTER \"kid\", plain AS SELECT 1");
        engine.execute("CREATE TASK \"UPPER\" AFTER plain AS SELECT 1");
        assertEquals("[\"TEST_DB.TEST_SCHEMA.\\\"kid\\\"\"]", taskCell("PLAIN", "predecessors"));
        assertEquals("{\"Predecessors\":[\"TEST_DB.TEST_SCHEMA.\\\"kid\\\"\"]}", taskCell("PLAIN", "task_relations"));
        assertEquals("[\"TEST_DB.TEST_SCHEMA.PLAIN\",\"TEST_DB.TEST_SCHEMA.\\\"kid\\\"\"]",
            taskCell("a b", "predecessors"));
        // TASK_DEPENDENTS names a predecessor the same way.
        final ResultSet dependents = engine.executeQuery("SELECT name, predecessors FROM TABLE(INFORMATION_SCHEMA."
            + "TASK_DEPENDENTS(TASK_NAME => 'test_db.test_schema.\"kid\"', RECURSIVE => FALSE)) ORDER BY name");
        assertEquals("[\"TEST_DB.TEST_SCHEMA.\\\"kid\\\"\"]",
            cell(dependents, soleRowWhere(dependents, "NAME", "PLAIN"), "PREDECESSORS").replaceAll("\\s", ""));
        // A quoted name that needs no quotes is spelled bare.
        assertEquals("[\"TEST_DB.TEST_SCHEMA.PLAIN\"]", taskCell("UPPER", "predecessors"));
    }

    @Test
    public void aFinalizerAndItsRootKeepTheirQuotes() {
        assumeFalse(isLiveSnowflake(), "SHOW TASKS is not run on the live account");
        engine.execute("CREATE TASK \"root\" AS SELECT 1");
        engine.execute("CREATE TASK \"fin\" FINALIZE = \"root\" AS SELECT 1");
        assertEquals("{\"FinalizedRootTask\":\"TEST_DB.TEST_SCHEMA.\\\"root\\\"\",\"Predecessors\":[]}",
            taskCell("fin", "task_relations"));
        assertEquals("{\"Predecessors\":[],\"FinalizerTask\":\"TEST_DB.TEST_SCHEMA.\\\"fin\\\"\"}",
            taskCell("root", "task_relations"));
    }

    @Test
    public void aQuotedSchemaKeepsItsQuotes() {
        assumeFalse(isLiveSnowflake(), "SHOW TASKS is not run on the live account");
        engine.execute("CREATE SCHEMA \"low\"");
        try {
            engine.execute("CREATE TASK \"low\".p AS SELECT 1");
            engine.execute("CREATE TASK \"low\".c AFTER \"low\".p AS SELECT 1");
            final ResultSet tasks = engine.executeQuery("SHOW TASKS LIKE 'C' IN SCHEMA \"low\"");
            assertEquals("[\"TEST_DB.\\\"low\\\".P\"]", cell(tasks, soleRowWhere(tasks, "name", "C"), "predecessors"));
        } finally {
            engine.execute("DROP SCHEMA \"low\"");
        }
    }
}
