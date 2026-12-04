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

package dev.frostlake.scripting;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.storage.ResultSet;
import org.junit.jupiter.api.Test;

/**
 * A Python procedure's handler may hand its session to a {@code threading.Thread} and join it: the worker's
 * {@code session.sql(...)} runs under the procedure's statement and answers, rather than waiting for that statement
 * to end.
 */
public class PythonSnowparkWorkerThreadTest extends BaseDatabaseTest {

    @Test
    public void sessionSqlFromAJoinedWorkerThreadAnswers() {
        engine.execute("""
            CREATE OR REPLACE PROCEDURE pthr() RETURNS VARCHAR LANGUAGE PYTHON RUNTIME_VERSION = '3.11'
            PACKAGES = ('snowflake-snowpark-python') HANDLER = 'run' AS $$
            import threading
            def run(session):
                out = []
                def work():
                    out.append(str(session.sql('SELECT 41 + 1 AS v').collect()[0][0]))
                t = threading.Thread(target=work)
                t.start()
                t.join(60)
                return 'alive=' + str(t.is_alive()) + ' out=' + ','.join(out)
            $$""");
        final ResultSet rs = engine.executeQuery("CALL pthr()");
        assertEquals("alive=False out=42", String.valueOf(rs.getRows().get(0).getValue(0)));
    }
}
