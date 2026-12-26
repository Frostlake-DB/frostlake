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
package dev.frostlake.ddl;

import dev.frostlake.query.MeasuredCellsTestSupport;
import org.junit.jupiter.api.Test;

/** An option no routine has, the packages of a routine altered, and a PACKAGES clause that names none. */
public class UnknownRoutineOptionTest extends MeasuredCellsTestSupport {

    private static final String ERROR = "REFUSED SQL compilation error: | ";
    private static final String BODY = " AS 'def f(a): return a'";
    private static final String PYTHON = " LANGUAGE PYTHON RUNTIME_VERSION = '3.11' HANDLER = 'f' ";

    @Test
    public void anUnknownWordIsNoProperty() {
        assertAnswer(ERROR + "invalid property '\"ARTIFACT_REPOSITORY_PACKAGES\"' for 'FUNCTION'",
            "CREATE FUNCTION uro(a NUMBER) RETURNS NUMBER" + PYTHON
                + "\"ARTIFACT_REPOSITORY_PACKAGES\" = ('x')" + BODY);
        assertAnswer(ERROR + "invalid property 'ARTIFACT_REPOSITORY_PACKAGE' for 'FUNCTION'",
            "CREATE FUNCTION uro(a NUMBER) RETURNS NUMBER" + PYTHON + "ARTIFACT_REPOSITORY_PACKAGE = ('x')" + BODY);
        assertAnswer(ERROR + "invalid property 'foo' for 'FUNCTION'",
            "CREATE PROCEDURE uro() RETURNS NUMBER LANGUAGE SQL foo = 1 AS 'BEGIN RETURN 1; END'");
    }

    @Test
    public void aWordWithoutAValueStaysASyntaxError() {
        assertAnswer(ERROR + "syntax error line 1 at position 49 unexpected 'AS'.",
            "CREATE FUNCTION uro(a NUMBER) RETURNS NUMBER foo AS 'a'");
    }

    @Test
    public void thePackagesAreNotAltered() {
        engine.execute("CREATE FUNCTION uro(a NUMBER) RETURNS NUMBER AS 'a'");
        assertAnswer("REFUSED Unsupported feature 'ALTER FUNCTION SET PACKAGES'.",
            "ALTER FUNCTION uro(NUMBER) SET PACKAGES = ('x')");
        assertAnswer("REFUSED Unsupported feature 'ALTER FUNCTION SET PACKAGES'.",
            "ALTER FUNCTION uro(NUMBER) SET ARTIFACT_REPOSITORY_PACKAGES = ('x')");
        assertAnswer(ERROR + "invalid property 'FOO' for 'FUNCTION'", "ALTER FUNCTION uro(NUMBER) SET FOO = 'x'");
    }

    @Test
    public void anEmptyPackagesClauseIsTold() {
        engine.execute("CREATE FUNCTION uro_e(a NUMBER) RETURNS NUMBER" + PYTHON + "PACKAGES = ()" + BODY);
        engine.execute("CREATE FUNCTION uro_n(a NUMBER) RETURNS NUMBER" + PYTHON + BODY);
        assertAnswer("URO_E|[] ;; URO_N|null", "SELECT function_name, packages FROM information_schema.functions "
            + "WHERE function_name LIKE 'URO%' ORDER BY 1");
    }

    @Test
    public void aMissingRepositoryHasItsOwnCode() {
        assertAnswer("2001 02000", """
            BEGIN
              CREATE FUNCTION uro(a NUMBER) RETURNS NUMBER LANGUAGE PYTHON RUNTIME_VERSION = '3.11'
                ARTIFACT_REPOSITORY = nosuch_repo PACKAGES = () HANDLER = 'f' AS 'def f(a): return a';
              RETURN 'none';
            EXCEPTION
              WHEN OTHER THEN RETURN SQLCODE || ' ' || SQLSTATE;
            END""");
    }
}
