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

import dev.frostlake.query.MeasuredCellsTestSupport;

import org.junit.jupiter.api.Test;

/**
 * A statement a Python handler issues through session.sql that the account refuses raises Snowpark's
 * snowflake.snowpark.exceptions.SnowparkSQLException, its error_code '1304', its sfqid the failed statement's query
 * ID, which LAST_QUERY_ID() then names, and its text {@code (1304): <query id>: <code> (<state>): <message>}, the code
 * in six digits; its conn_error is the connector's snowflake.connector.errors.ProgrammingError for the refusal.
 * Uncaught, the call's refusal ends on that line (all live-verified).
 */
public class PythonSnowparkSqlExceptionTest extends MeasuredCellsTestSupport {

    private static final String QID = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";

    private void createProcedures() {
        engine.execute("USE SCHEMA test_db.test_schema");
        engine.execute("CREATE OR REPLACE PROCEDURE ph960(q VARCHAR) RETURNS VARCHAR LANGUAGE PYTHON "
            + "RUNTIME_VERSION = '3.11' PACKAGES = ('snowflake-snowpark-python') HANDLER = 'run' AS $$\n"
            + "import re\n"
            + "def run(session, q):\n"
            + "    try:\n"
            + "        session.sql(q).collect()\n"
            + "        return 'ok'\n"
            + "    except Exception as e:\n"
            + "        text = str(e)\n"
            + "        ids = re.findall('" + QID + "', text)\n"
            + "        last = session.sql('SELECT LAST_QUERY_ID()').collect()[0][0]\n"
            + "        same = 'same' if ids and ids[0] == last else 'differs'\n"
            + "        code = str(getattr(e, 'error_code', None))\n"
            + "        sfqid = getattr(e, 'sfqid', None)\n"
            + "        qid = 'none' if sfqid is None else ('same' if sfqid == last else 'other')\n"
            + "        return (type(e).__module__ + '.' + type(e).__name__ + '|' + same + '|' + code + '|'\n"
            + "                + qid + '|'\n"
            + "                + re.sub('" + QID + "', '<QID>', text))\n"
            + "$$");
        engine.execute("CREATE OR REPLACE PROCEDURE pu960(q VARCHAR) RETURNS VARCHAR LANGUAGE PYTHON "
            + "RUNTIME_VERSION = '3.11' PACKAGES = ('snowflake-snowpark-python') HANDLER = 'run' AS $$\n"
            + "def run(session, q):\n"
            + "    session.sql(q).collect()\n"
            + "    return 'ok'\n"
            + "$$");
    }

    @Test
    public void aRefusedStatementRaisesSnowparksException() {
        createProcedures();
        final String raised = "snowflake.snowpark.exceptions.SnowparkSQLException|same|1304|same|(1304): <QID>: ";
        assertAnswer(raised + "002003 (42S02): SQL compilation error: | Object 'NOSUCH960' does not exist or not "
            + "authorized. This executable runs with owner's rights. The owner role <ROLE> must have at least one "
            + "privilege granted on TABLE NOSUCH960.", "CALL ph960('SELECT * FROM nosuch960')");
        assertAnswer(raised + "100051 (22012): Division by zero", "CALL ph960('SELECT 1/0')");
        assertAnswer(raised + "001003 (42000): SQL compilation error: | syntax error line 1 at position 0 "
            + "unexpected 'SELEC'.", "CALL ph960('SELEC 1')");
        assertAnswer(raised + "100038 (22018): Numeric value 'x' is not recognized",
            "CALL ph960('SELECT CAST(''x'' AS INT)')");
    }

    @Test
    public void uncaughtTheCallsRefusalEndsOnSnowparksLine() {
        createProcedures();
        final String refusal = answer("CALL pu960('SELECT * FROM nosuch960')").replaceAll(QID, "<QID>");
        assertEquals("snowflake.snowpark.exceptions.SnowparkSQLException: (1304): <QID>: 002003 (42S02): SQL "
            + "compilation error: | Object 'NOSUCH960' does not exist or not authorized. This executable runs with "
            + "owner's rights. The owner role <ROLE> must have at least one privilege granted on TABLE NOSUCH960. "
            + "|  in function PU960 with handler run",
            refusal.substring(refusal.lastIndexOf("snowflake.snowpark.exceptions.")));
    }

    @Test
    public void theExceptionCarriesTheRefusalsVendorCodeAndWordings() {
        engine.execute("USE SCHEMA test_db.test_schema");
        engine.execute("CREATE OR REPLACE PROCEDURE pa960(q VARCHAR) RETURNS VARCHAR LANGUAGE PYTHON "
            + "RUNTIME_VERSION = '3.11' PACKAGES = ('snowflake-snowpark-python') HANDLER = 'run' AS $$\n"
            + "import re\n"
            + "from snowflake.snowpark.exceptions import SnowparkSQLException\n"
            + "def run(session, q):\n"
            + "    try:\n"
            + "        session.sql(q).collect()\n"
            + "        return 'ok'\n"
            + "    except SnowparkSQLException as e:\n"
            + "        out = []\n"
            + "        for a in ('error_code', 'sql_error_code', 'sfqid', 'query', 'message', 'raw_message'):\n"
            + "            v = getattr(e, a, '<none>')\n"
            + "            out.append(a + '=' + type(v).__name__ + ':' + str(v))\n"
            + "        out.append('args=' + repr(e.args))\n"
            + "        out.append('dir=' + ','.join(x for x in dir(e) if not x.startswith('__')))\n"
            + "        return re.sub('" + QID + "', '<QID>', ' # '.join(out))\n"
            + "$$");
        final String dir = " # dir=_pretty_msg,add_note,args,conn_error,debug_context,error_code,message,query,"
            + "raw_message,sfqid,sql_error_code,telemetry_message,with_traceback";
        assertAnswer("error_code=str:1304 # sql_error_code=int:100051 # sfqid=str:<QID> # query=str:SELECT 1/0 # "
            + "message=str:100051 (22012): Division by zero # raw_message=str:Division by zero # "
            + "args=('100051 (22012): Division by zero',)" + dir, "CALL pa960('SELECT 1/0')");
        assertAnswer("error_code=str:1304 # sql_error_code=int:2003 # sfqid=str:<QID> # query=str:SELECT * FROM "
            + "nosuch960 # message=str:002003 (42S02): SQL compilation error: | Object 'NOSUCH960' does not exist or "
            + "not authorized. This executable runs with owner's rights. The owner role <ROLE> must have at least "
            + "one privilege granted on TABLE NOSUCH960. # raw_message=str:SQL compilation error: | Object "
            + "'NOSUCH960' does not exist or not authorized. This executable runs with owner's rights. The owner "
            + "role <ROLE> must have at least one privilege granted on TABLE NOSUCH960. # args=(\"002003 (42S02): "
            + "SQL compilation error:\\nObject 'NOSUCH960' does not exist or not authorized. This executable runs "
            + "with owner's rights. The owner role <ROLE> must have at least one privilege granted on TABLE "
            + "NOSUCH960.\",)" + dir, "CALL pa960('SELECT * FROM nosuch960')");
        assertAnswer("error_code=str:1304 # sql_error_code=int:1003 # sfqid=str:<QID> # query=str:SELEC 1 # "
            + "message=str:001003 (42000): SQL compilation error: | syntax error line 1 at position 0 unexpected "
            + "'SELEC'. # raw_message=str:SQL compilation error: | syntax error line 1 at position 0 unexpected "
            + "'SELEC'. # args=(\"001003 (42000): SQL compilation error:\\nsyntax error line 1 at position 0 "
            + "unexpected 'SELEC'.\",)" + dir, "CALL pa960('SELEC 1')");
        assertAnswer("error_code=str:1304 # sql_error_code=int:100038 # sfqid=str:<QID> # query=str:SELECT CAST('x' "
            + "AS INT) # message=str:100038 (22018): Numeric value 'x' is not recognized # raw_message=str:Numeric "
            + "value 'x' is not recognized # args=(\"100038 (22018): Numeric value 'x' is not recognized\",)" + dir,
            "CALL pa960('SELECT CAST(''x'' AS INT)')");
    }

    @Test
    public void theExceptionsConnErrorIsTheConnectorsProgrammingError() {
        engine.execute("USE SCHEMA test_db.test_schema");
        engine.execute("CREATE OR REPLACE PROCEDURE pc960(q VARCHAR) RETURNS VARCHAR LANGUAGE PYTHON "
            + "RUNTIME_VERSION = '3.11' PACKAGES = ('snowflake-snowpark-python') HANDLER = 'run' AS $$\n"
            + "from snowflake.snowpark.exceptions import SnowparkSQLException\n"
            + "from snowflake.connector.errors import ProgrammingError\n"
            + "def run(session, q):\n"
            + "    try:\n"
            + "        session.sql(q).collect()\n"
            + "        return 'ok'\n"
            + "    except SnowparkSQLException as e:\n"
            + "        c = e.conn_error\n"
            + "        out = [','.join(k.__module__ + '.' + k.__name__ for k in type(c).__mro__)]\n"
            + "        out.append('isinstance=' + str(isinstance(c, ProgrammingError)))\n"
            + "        out.append('str=' + str(c))\n"
            + "        out.append('repr=' + repr(c))\n"
            + "        out.append('args=' + repr(c.args))\n"
            + "        for a in ('errno', 'sqlstate', 'query', 'msg', 'raw_msg'):\n"
            + "            v = getattr(c, a)\n"
            + "            out.append(a + '=' + type(v).__name__ + ':' + repr(v))\n"
            + "        out.append('sfqid=' + str(c.sfqid == e.sfqid and c.sfqid is not None))\n"
            + "        return ' # '.join(out)\n"
            + "$$");
        final String mro = "snowflake.connector.errors.ProgrammingError,snowflake.connector.errors.DatabaseError,"
            + "snowflake.connector.errors.Error,builtins.Exception,builtins.BaseException,builtins.object";
        assertAnswer(mro + " # isinstance=True # str=100051 (22012): Division by zero # repr=100051 (22012): "
            + "Division by zero # args=('Division by zero',) # errno=int:100051 # sqlstate=str:'22012' # "
            + "query=str:'SELECT 1/0' # msg=str:'100051 (22012): Division by zero' # raw_msg=str:'Division by zero' # "
            + "sfqid=True", "CALL pc960('SELECT 1/0')");
        assertAnswer(mro + " # isinstance=True # str=100038 (22018): Numeric value 'x' is not recognized # "
            + "repr=100038 (22018): Numeric value 'x' is not recognized # args=(\"Numeric value 'x' is not "
            + "recognized\",) # errno=int:100038 # sqlstate=str:'22018' # query=str:\"SELECT CAST('x' AS INT)\" # "
            + "msg=str:\"100038 (22018): Numeric value 'x' is not recognized\" # raw_msg=str:\"Numeric value 'x' is "
            + "not recognized\" # sfqid=True", "CALL pc960('SELECT CAST(''x'' AS INT)')");
        assertAnswer(mro + " # isinstance=True # str=001003 (42000): SQL compilation error: | syntax error line 1 at "
            + "position 0 unexpected 'SELEC'. # repr=001003 (42000): SQL compilation error: | syntax error line 1 at "
            + "position 0 unexpected 'SELEC'. # args=(\"SQL compilation error:\\nsyntax error line 1 at position 0 "
            + "unexpected 'SELEC'.\",) # errno=int:1003 # sqlstate=str:'42000' # query=str:'SELEC 1' # "
            + "msg=str:\"001003 (42000): SQL compilation error:\\nsyntax error line 1 at position 0 unexpected "
            + "'SELEC'.\" # raw_msg=str:\"SQL compilation error:\\nsyntax error line 1 at position 0 unexpected "
            + "'SELEC'.\" # sfqid=True", "CALL pc960('SELEC 1')");
    }
}
