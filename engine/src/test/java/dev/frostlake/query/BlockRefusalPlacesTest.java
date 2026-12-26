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
 * Where a refusal raised in a block's expression is placed: a typed declaration's value inside the conversion to its
 * type, and a FOR counter written out as a number, in front of a variable of its name.
 */
public class BlockRefusalPlacesTest extends CodedAnswersTestSupport {

    @Test
    public void typedInitialisers() throws SQLException {
        statement.execute("CREATE OR REPLACE FUNCTION fd_place(p DATE) RETURNS INT AS '1'");
        assertAnswer("944|42601|Uncaught exception of type 'EXPRESSION_ERROR' on line 1 at position 55 : SQL compilation "
            + "error: error line 1 at position 15 | named arguments [P] do not match any signature for function "
            + "FD_PLACE",
            "EXECUTE IMMEDIATE $$DECLARE v BOOLEAN DEFAULT TRUE; BEGIN LET r VARCHAR := fd_place(p => v); RETURN r; "
            + "END$$");
        assertAnswer("944|42601|Uncaught exception of type 'EXPRESSION_ERROR' on line 1 at position 55 : SQL compilation "
            + "error: error line 1 at position 22 | named arguments [P] do not match any signature for function "
            + "FD_PLACE",
            "EXECUTE IMMEDIATE $$DECLARE v BOOLEAN DEFAULT TRUE; BEGIN LET r VARCHAR := 'a' || fd_place(p => v); "
            + "RETURN r; END$$");
        assertAnswer("944|42601|Uncaught exception of type 'EXPRESSION_ERROR' on line 1 at position 45 : SQL compilation "
            + "error: error line 1 at position 7 | named arguments [P] do not match any signature for function FD_PLACE",
            "EXECUTE IMMEDIATE $$DECLARE v BOOLEAN DEFAULT TRUE; BEGIN RETURN fd_place(p => v); END$$");
        assertEngineAnswer("944|42601|Uncaught exception of type 'EXPRESSION_ERROR' on line 1 at position 50 : SQL compilation "
            + "error: error line 1 at position 22 | named arguments [P] do not match any signature for function "
            + "FD_PLACE",
            "EXECUTE IMMEDIATE $$DECLARE v BOOLEAN DEFAULT TRUE; r VARCHAR DEFAULT 'a' || fd_place(p => v); BEGIN "
            + "RETURN r; END$$");
    }

    @Test
    public void untypedInitialisersAsTheBlockCompiles() throws SQLException {
        statement.execute("CREATE OR REPLACE FUNCTION fd_place(p DATE) RETURNS INT AS '1'");
        assertAnswer("944|42601|SQL compilation error: error line 1 at position 54 | named arguments [P] do not match any "
            + "signature for function FD_PLACE",
            "EXECUTE IMMEDIATE $$DECLARE v BOOLEAN DEFAULT TRUE; BEGIN LET r := 'a' || fd_place(p => v); RETURN r; "
            + "END$$");
        assertEngineAnswer("944|42601|SQL compilation error: error line 1 at position 63 | named arguments [P] do not match any "
            + "signature for function FD_PLACE",
            "EXECUTE IMMEDIATE $$DECLARE v BOOLEAN DEFAULT TRUE; BEGIN IF (FALSE) THEN LET r := fd_place(p => v); "
            + "END IF; RETURN 1; EXCEPTION WHEN OTHER THEN RETURN 'caught'; END$$");
        assertEngineAnswer("2",
            "EXECUTE IMMEDIATE $$BEGIN LET r := 1 + fd_place(p => '2024-01-02'::DATE); RETURN r; END$$");
    }

    @Test
    public void countersWrittenOut() throws SQLException {
        statement.execute("CREATE OR REPLACE TABLE wn_place (k INT)");
        statement.execute("INSERT INTO wn_place VALUES (1), (NULL)");
        assertAnswer("939|22023|Uncaught exception of type 'EXPRESSION_ERROR' on line 1 at position 32 : SQL compilation "
            + "error: error line 1 at position 36 | too many arguments for function [ABS(1, 2)] expected 1, got 2",
            "EXECUTE IMMEDIATE $$BEGIN FOR i IN 1 TO 1 DO RETURN i + (SELECT ABS(1, 2)); END FOR; END$$");
        assertAnswer("939|22023|Uncaught exception of type 'EXPRESSION_ERROR' on line 1 at position 32 : SQL compilation "
            + "error: error line 1 at position 33 | too many arguments for function [ABS(1, 2)] expected 1, got 2",
            "EXECUTE IMMEDIATE $$BEGIN FOR i IN 1 TO 1 DO RETURN :i + (SELECT ABS(1, 2)); END FOR; END$$");
        assertAnswer("2031|42601|Uncaught exception of type 'EXPRESSION_ERROR' on line 1 at position 63 : SQL compilation "
            + "error: | Unsupported subquery type cannot be evaluated at line 1, position 34",
            "EXECUTE IMMEDIATE $$DECLARE i VARCHAR DEFAULT 'a'; BEGIN FOR i IN 1 TO 1 DO RETURN i NOT IN (SELECT k "
            + "FROM wn_place); END FOR; END$$");
        assertEngineAnswer("a",
            "EXECUTE IMMEDIATE $$DECLARE i VARCHAR DEFAULT 'a'; BEGIN FOR i IN 1 TO 2 DO NULL; END FOR; RETURN i; "
            + "END$$");
        assertEngineAnswer("939|22023|Uncaught exception of type 'EXPRESSION_ERROR' on line 1 at position 60 : SQL compilation "
            + "error: error line 1 at position 20 | too many arguments for function [ABS(1, 2)] expected 1, got 2",
            "EXECUTE IMMEDIATE $$BEGIN FOR i IN 1 TO 1 DO BEGIN LET i VARCHAR := 'a'; RETURN :i || (SELECT ABS(1, "
            + "2)); END; END FOR; END$$");
    }
}
