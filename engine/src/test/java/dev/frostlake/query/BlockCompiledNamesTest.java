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

package dev.frostlake.query;

import dev.frostlake.jdbc.CodedAnswersTestSupport;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;

/**
 * What refuses a block before any statement of it runs, so that no handler catches it and a branch never reached is
 * refused too: a call under a missing database's INFORMATION_SCHEMA, a quoted location that names no stage, and a
 * property ALTER SCHEMA sets twice.
 */
public class BlockCompiledNamesTest extends CodedAnswersTestSupport {

    @Test
    public void refusedAsTheBlockCompiles() throws SQLException {
        assertAnswer("2001|02000|SQL compilation error: | Object 'NOSUCH' does not exist or not authorized.",
            "EXECUTE IMMEDIATE $$BEGIN SELECT NOSUCH.INFORMATION_SCHEMA.UPPER('a'); RETURN 'ok'; EXCEPTION WHEN "
            + "OTHER THEN RETURN SQLCODE; END$$");
        assertAnswer("1011|42601|SQL compilation error: | invalid URL prefix found in: 'st/x/'",
            "EXECUTE IMMEDIATE $$BEGIN LIST 'st/x/'; RETURN 'ok'; EXCEPTION WHEN OTHER THEN RETURN SQLCODE; END$$");
        assertAnswer("1011|42601|SQL compilation error: | invalid URL prefix found in: 'st/x'",
            "EXECUTE IMMEDIATE $$BEGIN SELECT $1 FROM 'st/x'; RETURN 'ok'; EXCEPTION WHEN OTHER THEN RETURN SQLCODE; "
            + "END$$");
        assertAnswer("1424|22023|SQL compilation error: | duplicate property 'COMMENT';",
            "EXECUTE IMMEDIATE $$BEGIN IF (FALSE) THEN ALTER SCHEMA public SET COMMENT = 'a' COMMENT = 'b'; END IF; "
            + "END$$");
        assertEngineAnswer("1424|22023|SQL compilation error: | duplicate property 'COMMENT';",
            "ALTER SCHEMA public SET COMMENT = 'a' COMMENT = 'b'");
        assertEngineAnswer("ok",
            "EXECUTE IMMEDIATE $$BEGIN SELECT INFORMATION_SCHEMA.UPPER('a'); RETURN 'ok'; END$$");
        assertEngineAnswer("2001",
            "EXECUTE IMMEDIATE $$BEGIN IF (FALSE) THEN CREATE DATABASE nosuch_made; END IF; SELECT "
            + "NOSUCH_MADE.INFORMATION_SCHEMA.UPPER('a'); RETURN 'ok'; EXCEPTION WHEN OTHER THEN RETURN SQLCODE; END$$");
    }
}
