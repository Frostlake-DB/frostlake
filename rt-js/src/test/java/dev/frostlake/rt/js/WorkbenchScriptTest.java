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
package dev.frostlake.rt.js;

import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.DatabaseHttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the Workbench's script does in a browser, over a server of its own: the page's file as it is served runs
 * here, driven by its buttons and its editor.
 */
public class WorkbenchScriptTest {

    private DatabaseHttpServer server;
    private Map<String, String> storage;
    private WorkbenchWindow window;

    @BeforeEach
    public void setUp() throws IOException {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_HTTP_PORT, "0");
        config.setProperty(EngineConfig.PROP_HTTP_UI_ENABLED, "true");
        server = new DatabaseHttpServer(config);
        server.start();
        storage = new LinkedHashMap<String, String>();
        window = open();
    }

    @AfterEach
    public void tearDown() {
        window.close();
        server.stop();
    }

    private WorkbenchWindow open() throws IOException {
        return new WorkbenchWindow(server.getPort(), storage);
    }

    private void run(final String sql) {
        window.act("page.runAll(`" + sql.replace("\\", "\\\\") + "`)");
    }

    private String say(final String sql) {
        run(sql);
        return window.eval("page.rows()");
    }

    private String sheetNamed(final String name) {
        for (final Map.Entry<String, String> entry : storage.entrySet()) {
            if (entry.getValue().contains("\"name\":\"" + name + "\"")) {
                return entry.getKey();
            }
        }
        return null;
    }

    @Test
    public void aNumberIsShownWithEveryDigitTheServerSent() {
        assertEquals("12345678901234567890|9007199254740993|1.10|0.12345678901234567890123|-0.50|7",
            say("SELECT 12345678901234567890, 9007199254740993, 1.10::NUMBER(5,2), 0.12345678901234567890123,"
                + " -0.50::NUMBER(5,2), 7"));
        assertEquals("0.1|12000000000|NULL|1.10|text 1.10 \"9007199254740993\"",
            say("SELECT 0.1::FLOAT, 1.2e10::FLOAT, NULL::NUMBER, '1.10', 'text 1.10 \"9007199254740993\"'"));
    }

    @Test
    public void numbersAreSortedByEveryDigit() {
        run("SELECT * FROM VALUES (9007199254740993), (9007199254740992), (-9007199254740993), (10), (9),"
            + " (NULL) AS v(n)");
        final String rising = "-9007199254740993 ;; 9 ;; 10 ;; 9007199254740992 ;; 9007199254740993 ;; NULL";
        window.act("page.pane().querySelectorAll('.grid th')[1].click()");
        assertEquals(rising, window.eval("page.rows()"));
        assertEquals("-1,1,0,1,-1", window.eval("[['1.10','1.2'],['-1.10','-1.2'],['1.10','1.1'],"
            + "['0.12345678901234567891','0.1234567890123456789'],['-2',1]].map(function (p) {"
            + " return frostlakeWorkbench.compareNumbers(p[0], p[1]); }).join()"));
    }

    @Test
    public void theExportsCarryTheDigitsAndTellAnEmptyTextFromNull() {
        run("SELECT 12345678901234567890 AS n, 1.10::NUMBER(5,2) AS d, '1.10' AS s, '' AS e, NULL AS z, 1 AS n");
        window.act("page.button('CSV').click()");
        assertEquals("N,D,S,E,Z,N\r\n12345678901234567890,1.10,1.10,\"\",,1\r\n", window.eval("page.downloaded"));
        window.act("page.button('JSON').click()");
        assertEquals("""
            [
              {
                "N": 12345678901234567890,
                "D": 1.10,
                "S": "1.10",
                "E": "",
                "Z": null,
                "N_2": 1
              }
            ]
            """, window.eval("page.downloaded"));
    }

    @Test
    public void aValueOpenedFormattedKeepsItsText() {
        assertEquals("12345678901234567890", window.eval("frostlakeWorkbench.pretty('12345678901234567890')"));
        assertEquals("00042", window.eval("frostlakeWorkbench.pretty('00042')"));
        assertEquals("""
            {
              "a": 12345678901234567890,
              "b": [
                1.10,
                "x, {y}: \\"z\\""
              ],
              "c": {},
              "d": []
            }""", window.eval("frostlakeWorkbench.pretty("
                + "'{\"a\":12345678901234567890,\"b\":[1.10,\"x, {y}: \\\\\"z\\\\\"\"],\"c\":{},\"d\":[ ]}')"));
    }

    @Test
    public void thePagesButtonsLeaveTheWorksheetsTransactionOpen() {
        run("CREATE DATABASE d; CREATE TABLE d.public.t (i INT); CREATE TABLE d.public.gone (i INT);"
            + " CREATE TASK d.public.k SCHEDULE = '60 MINUTE' AS SELECT 1; DROP TABLE d.public.gone");
        run("BEGIN; INSERT INTO d.public.t VALUES (1)");
        window.act("document.getElementById('tree-refresh').click()");
        window.act("page.open('D')");
        window.act("page.open('PUBLIC')");
        window.act("page.open('Tasks')");
        window.act("page.open('K')");
        for (final String button : List.of("Resume", "Execute now", "Suspend", "Resume")) {
            window.act("document.getElementById('toast').textContent = ''");
            window.act("page.button('" + button + "').click()");
            assertEquals("Done", window.eval("document.getElementById('toast').textContent"), button);
        }
        window.act("document.getElementById('tree-dropped').checked = true;"
            + " document.getElementById('tree-dropped').dispatchEvent(new Event('change'))");
        window.act("page.open('D')");
        window.act("page.open('PUBLIC')");
        window.act("page.open('Tables')");
        window.act("document.getElementById('tree').querySelectorAll('button').filter(function (button) {"
            + " return button.textContent === 'Undrop'; })[0].click()");
        window.act("page.tab('Worksheet 1').click()");
        assertEquals("started", say("SHOW TASKS IN SCHEMA d.public ->> SELECT \"state\" FROM $1"));
        assertEquals("GONE, T", say("SHOW TABLES IN SCHEMA d.public"
            + " ->> SELECT LISTAGG(\"name\", ', ') WITHIN GROUP (ORDER BY \"name\") FROM $1"));
        assertEquals("true", say("SELECT CURRENT_TRANSACTION() IS NOT NULL"));
        run("ROLLBACK");
        assertEquals("0", say("SELECT COUNT(*) FROM d.public.t"));
    }

    @Test
    public void twoWindowsKeepEachOthersWorksheets() throws IOException {
        window.act("page.type('-- one'); page.runTimers()");
        try (WorkbenchWindow second = open()) {
            assertEquals("-- one", second.eval("page.area().value"));
            second.act("document.getElementById('tab-new').click()");
            second.act("page.type('-- two'); page.runTimers()");
            window.act("page.type('-- one, changed'); page.runTimers()");
            // The other window shows what was typed here, unless something is being typed there.
            final String first = sheetNamed("Worksheet 1");
            second.hear(first);
            second.act("page.tab('Worksheet 1').click()");
            assertEquals("-- one, changed", second.eval("page.area().value"));
            second.act("page.type('-- typing')");
            window.act("page.type('-- one, again'); page.runTimers()");
            second.hear(first);
            assertEquals("-- typing", second.eval("page.area().value"));
            // What was typed last goes with the page, though no pause came.
            second.act("page.fire('pagehide')");
        }
        try (WorkbenchWindow later = open()) {
            assertEquals("Worksheet 1, Worksheet 2", later.eval("page.tabNames()"));
            later.act("page.tab('Worksheet 1').click()");
            assertEquals("-- typing", later.eval("page.area().value"));
            later.act("page.tab('Worksheet 2').click()");
            assertEquals("-- two", later.eval("page.area().value"));
            // A worksheet deleted in one window goes in the other, and does not come back.
            final String second = sheetNamed("Worksheet 2");
            later.act("page.tab('Worksheet 2').querySelector('.x').click()");
            assertFalse(storage.containsKey(second));
        }
        try (WorkbenchWindow last = open()) {
            assertEquals("Worksheet 1", last.eval("page.tabNames()"));
        }
    }

    @Test
    public void theWorksheetsAFormerVersionStoredTogetherAreTakenOver() throws IOException {
        storage.clear();
        storage.put("frostlake.workbench.v1", "{\"sheets\":[{\"id\":\"s2\",\"name\":\"Second made\",\"text\":\"B\"},"
            + "{\"id\":\"s1\",\"name\":\"Other\",\"text\":\"A\"}],\"active\":\"s1\"}");
        for (int i = 0; i < 2; i++) {
            try (WorkbenchWindow later = open()) {
                assertEquals("Second made, Other", later.eval("page.tabNames()"));
                assertEquals("A", later.eval("page.area().value"));
            }
            assertFalse(storage.containsKey("frostlake.workbench.v1"));
        }
    }

    @Test
    public void oneWorksheetRunsAtATimeAndCancelIsItsOwn() {
        window.act("page.held = 'running here'");
        run("SELECT 'running here'");
        assertEquals("true,true,false", window.eval("[page.button('Run').disabled, page.button('Run all').disabled,"
            + " page.button('Cancel').disabled].join()"));
        window.act("document.getElementById('tab-new').click()");
        assertEquals("true,true",
            window.eval("[page.button('Run all').disabled, page.button('Cancel').disabled].join()"));
        // The keys do no more than the buttons.
        window.act("page.type('SELECT 2'); var enter = new Event('keydown'); enter.ctrlKey = true; enter.key = 'Enter';"
            + " page.area().dispatchEvent(enter)");
        assertEquals("\"Worksheet 1\" is still running", window.eval("document.getElementById('toast').textContent"));
        assertEquals("", window.eval("page.results()"));
        // A worksheet that runs is not closed.
        window.act("page.tab('Worksheet 1').querySelector('.x').click()");
        assertEquals("Worksheet 1, Worksheet 2", window.eval("page.tabNames()"));
        window.act("page.held = null");
        assertEquals("false,true",
            window.eval("[page.button('Run all').disabled, page.button('Cancel').disabled].join()"));
        assertEquals("2", say("SELECT 2"));
    }

    @Test
    public void aCanceledRunSaysSoWhereStatementsWereLeftOut() {
        window.act("page.held = 'first'");
        run("SELECT 'first'; SELECT 'second'");
        window.act("page.button('Cancel').click()");
        window.act("page.held = null");
        assertTrue(window.eval("page.state()").startsWith("Canceled \u2014 1 result of 2 statements"),
            window.eval("page.state()"));
    }

    @Test
    public void aRunWhoseConnectionIsLostSaysWhereItStopped() {
        window.act("page.lost = 'two'");
        run("SELECT 'one'; SELECT 'two'; SELECT 'three'");
        assertTrue(window.eval("page.state()").startsWith("Failed \u2014 1 result of 3 statements"),
            window.eval("page.state()"));
        assertEquals("Result 1, Error", window.eval("page.results()"));
        final String shown = window.eval("page.shown()");
        assertTrue(shown.contains("SELECT 'two'"), shown);
        assertTrue(shown.contains("The connection to the server was lost before it answered."), shown);
        assertTrue(shown.contains("The statement may have run."), shown);
        window.act("page.lost = null");
        assertEquals("four", say("SELECT 'four'"));
        assertTrue(window.eval("page.state()").startsWith("Done \u2014 1 result,"), window.eval("page.state()"));
    }

    /** The statements the page finds in a text, each on its own line of the answer. */
    private String split(final String sql) {
        return window.eval("(function (text) { return frostlakeWorkbench.statements(text).map(function (part) {"
            + " return text.substring(part.start, part.end).replace(/\\s+/g, ' ').trim(); }).join('\\n'); }(`"
            + sql.replace("\\", "\\\\").replace("$", "\\$") + "`))");
    }

    @Test
    public void aBodyWrittenWithoutQuotesIsOneStatement() {
        for (final String whole : List.of(
                "CREATE PROCEDURE p() RETURNS INT LANGUAGE SQL AS BEGIN LET x := 1; RETURN x; END",
                "CREATE PROCEDURE p() RETURNS INT LANGUAGE SQL EXECUTE AS OWNER AS DECLARE x INT; BEGIN RETURN 1; END",
                "CREATE TASK t SCHEDULE = '1 MINUTE' AS BEGIN SELECT 1; SELECT 2; END",
                "ALTER TASK t MODIFY AS BEGIN SELECT 1; SELECT 2; END",
                "CREATE ALERT a IF (EXISTS (SELECT 1)) THEN BEGIN SELECT 1; SELECT 2; END",
                "WITH p AS PROCEDURE () RETURNS INT LANGUAGE SQL AS BEGIN LET x := 1; RETURN x; END CALL p()",
                "BEGIN BEGIN TRANSACTION; INSERT INTO f VALUES (1); COMMIT; RETURN 1; END",
                "BEGIN LET r RESULTSET := (BEGIN SELECT 1; END); RETURN TABLE(r); END",
                "BEGIN BEGIN SELECT 1; END; IF (TRUE) THEN BEGIN SELECT 2; END; END IF; RETURN 1; END",
                "BEGIN CASE (1) WHEN 1 THEN RETURN 1; ELSE RETURN CASE WHEN TRUE THEN 2 END; END CASE; END",
                "BEGIN FOR i IN 1 TO 3 DO LET y := i; END FOR; WHILE (FALSE) DO BREAK; END WHILE; RETURN 1; END",
                "BEGIN SELECT t.end, v:end, 1 AS end, end FROM t; RETURN 1; END",
                "BEGIN SELECT t.begin, begin FROM t; SELECT t.case FROM t; RETURN 1; END",
                "BEGIN RETURN 1 END")) {
            assertEquals(whole + "\nSELECT 9", split(whole + ";\nSELECT 9;"));
        }
    }

    @Test
    public void aWordOfABlockThatIsANameOpensNone() {
        for (final String plain : List.of("BEGIN", "BEGIN TRANSACTION", "BEGIN WORK", "BEGIN NAME x",
                "SELECT 1 AS begin", "SELECT 1 AS begin, 2 AS b", "SELECT begin FROM t", "SELECT 1 AS begin FROM t",
                "CREATE TABLE c AS SELECT 1 AS begin WHERE TRUE", "SELECT CASE WHEN TRUE THEN 1 END AS case",
                "SELECT t.begin, t.end FROM t", "CREATE TABLE c (begin INT, end INT, declare INT)")) {
            assertEquals(plain + "\nSELECT 9", split(plain + ";\nSELECT 9;"));
        }
    }

    @Test
    public void aLocationsSlashesStartNoComment() {
        assertEquals("PUT file:///tmp/a.csv @s\nGET @s file:///tmp/out/\nCOPY INTO t FROM s3://b/k\nSELECT 1",
            split("PUT file:///tmp/a.csv @s; GET @s file:///tmp/out/; COPY INTO t FROM s3://b/k; SELECT 1"));
        assertEquals("SELECT 1 // file: a;b\nSELECT 2".replace("\n", " "), split("SELECT 1 // file: a;b\nSELECT 2;"));
    }

    @Test
    public void aScriptWithBodiesRunsWhole() {
        run("""
            CREATE DATABASE d;
            CREATE PROCEDURE p() RETURNS INT LANGUAGE SQL AS
            BEGIN
              LET x := 41;
              RETURN x + 1;
            END;
            CALL p();
            """);
        assertTrue(window.eval("page.state()").startsWith("Done \u2014 3 results of 3 statements"),
            window.eval("page.state()"));
        window.act("page.pane().querySelectorAll('.res-tabs button')[2].click()");
        assertEquals("42", window.eval("page.rows()"));
    }

    @Test
    public void theLastQueryStaysTheWorksheetsOwn() {
        run("CREATE DATABASE d; CREATE PROCEDURE p() RETURNS INT LANGUAGE SQL AS BEGIN RETURN 42; END");
        run("CALL p()");
        assertEquals("42", say("SELECT * FROM TABLE(RESULT_SCAN(LAST_QUERY_ID()))"));
        run("CREATE SCHEMA d.other; CREATE ROLE watcher; GRANT ROLE watcher TO ROLE sysadmin; USE SCHEMA d.other");
        assertEquals("D|OTHER", window.eval("document.getElementById('ctx-database').value + '|'"
            + " + document.getElementById('ctx-schema').value"));
        assertEquals("Statement executed successfully.", say("SELECT * FROM TABLE(RESULT_SCAN(LAST_QUERY_ID()))"));
        // The role the session moves to does not see the database it keeps.
        run("USE ROLE PUBLIC");
        assertEquals("PUBLIC||", window.eval("['role', 'database', 'schema'].map(function (name) {"
            + " return document.getElementById('ctx-' + name).value; }).join('|')"));
    }

    private String tab(final int start, final int end, final boolean shift) {
        window.act("page.area().setSelectionRange(" + start + ", " + end + "); var tab = new Event('keydown');"
            + " tab.key = 'Tab'; tab.shiftKey = " + shift + "; page.area().dispatchEvent(tab)");
        return window.eval("page.area().value + '#' + page.area().selectionStart + '-' + page.area().selectionEnd");
    }

    @Test
    public void tabMovesTheLinesSelectedAndLosesNone() {
        window.act("page.type('one\\ntwo\\n\\nthree')");
        assertEquals("  one\n  two\n\nthree#3-11", tab(1, 7, false));
        assertEquals("one\ntwo\n\nthree#1-7", tab(3, 11, true));
        assertEquals("one\ntwo\n\nthree#1-7", tab(1, 7, true));
        // A selection that ends where a line begins does not touch that line.
        assertEquals("  one\ntwo\n\nthree#2-6", tab(0, 4, false));
        // With nothing selected Tab is two spaces, and Shift+Tab moves the line.
        assertEquals("  one\ntw  o\n\nthree#10-10", tab(8, 8, false));
        assertEquals("one\ntw  o\n\nthree#1-1", tab(3, 3, true));
    }

    @Test
    public void signingOutLeavesNothingOnThePageAndDoesNotConnectAgain() throws IOException {
        run("SELECT 'secret'");
        window.act("document.getElementById('signin-password').value = 'pw';"
            + " document.getElementById('signout').click()");
        assertEquals("true|", window.eval("page.reloaded + '|' + document.getElementById('signin-password').value"));
        try (WorkbenchWindow after = window.reloaded(server.getPort())) {
            assertEquals("true,false", after.eval("[document.getElementById('app').hidden,"
                + " document.getElementById('signin').hidden].join()"));
            assertEquals("", after.eval("page.results()"));
            after.act("document.getElementById('signin-form').dispatchEvent(new Event('submit'))");
            assertEquals("false", after.eval("document.getElementById('app').hidden"));
            // Reloaded without a sign-out, the page connects by itself.
            try (WorkbenchWindow again = after.reloaded(server.getPort())) {
                assertEquals("false", again.eval("document.getElementById('app').hidden"));
            }
        }
    }

    @Test
    public void aLinkNeverNamesTheServerThePasswordGoesTo() throws IOException {
        try (WorkbenchWindow linked = new WorkbenchWindow(server.getPort(), storage,
                new LinkedHashMap<String, String>(), "?server=http://elsewhere.example")) {
            assertEquals("false,false,", linked.eval("[document.getElementById('signin').hidden,"
                + " document.getElementById('signin-url-row').hidden,"
                + " document.getElementById('signin-url').value].join()"));
        }
        // The browser is to leave a refusal to the page, and not to ask for a password itself.
        assertEquals("omit", window.eval("page.credentials"));
    }

    @Test
    public void aPageTheBackButtonBringsBackOffersToReconnect() {
        window.act("page.fire('pagehide'); page.fire('pageshow', 'persisted')");
        assertEquals("false", window.eval("document.getElementById('banner').hidden"));
        window.act("document.getElementById('banner-action').click()");
        assertEquals("true", window.eval("document.getElementById('banner').hidden"));
        assertEquals("5", say("SELECT 5"));
    }

    /** Opens the tree down to the objects of one kind in D.PUBLIC. */
    private void openKind(final String heading) {
        window.act("document.getElementById('tree-refresh').click()");
        window.act("page.open('D')");
        window.act("page.open('PUBLIC')");
        window.act("page.open('" + heading + "')");
    }

    @Test
    public void anObjectNamedByAReservedWordIsQuoted() {
        run("CREATE DATABASE d; CREATE TABLE d.public.\"ORDER\" (\"GROUP\" INT);"
            + " INSERT INTO d.public.\"ORDER\" VALUES (77)");
        openKind("Tables");
        window.act("page.open('ORDER')");
        final String shown = window.eval("page.pane().textContent");
        assertTrue(shown.contains("TABLE  D.PUBLIC.\"ORDER\""), shown);
        assertTrue(shown.contains("77"), shown);
        assertFalse(shown.contains("syntax error"), shown);
    }

    @Test
    public void reloadReadsTheObjectAgain() {
        run("CREATE DATABASE d; CREATE TASK d.public.k_1 SCHEDULE = '60 MINUTE' AS SELECT 1;"
            + " CREATE TASK d.public.kx1 SCHEDULE = '60 MINUTE' AS SELECT 1");
        openKind("Tasks");
        window.act("page.open('K_1')");
        assertTrue(window.eval("page.pane().textContent").contains("statesuspended"));
        window.act("page.button('Resume').click()");
        assertTrue(window.eval("page.pane().textContent").contains("statestarted"));
        window.act("page.tab('Worksheet 1').click()");
        run("DROP TASK d.public.k_1");
        window.act("page.tab('K_1').click()");
        window.act("page.button('Reload').click()");
        assertTrue(window.eval("page.pane().textContent").contains("is no longer there"));
    }

    @Test
    public void aFunctionIsNamedByItsWholeSignature() {
        run("CREATE DATABASE d; CREATE FUNCTION d.public.fv(v VECTOR(FLOAT, 3), n NUMBER) RETURNS NUMBER AS 'n + 111';"
            + " CREATE FUNCTION d.public.fd(a NUMBER, b NUMBER DEFAULT 2) RETURNS NUMBER AS 'a + 222'");
        openKind("Functions");
        window.act("page.open('FV(VECTOR(FLOAT, 3), NUMBER)')");
        assertTrue(window.eval("page.pane().querySelector('pre').textContent").contains("n + 111"),
            window.eval("page.pane().textContent"));
        window.act("page.open('FD(NUMBER, NUMBER)')");
        assertTrue(window.eval("page.pane().querySelector('pre').textContent").contains("a + 222"),
            window.eval("page.pane().textContent"));
    }

    private String namesShown() {
        return window.eval("document.getElementById('tree').querySelectorAll('.node').filter(function (node) {"
            + " for (var at = node; at.parentNode; at = at.parentNode) { if (at.hidden) { return false; } }"
            + " return true;"
            + " }).map(function (node) { return node.children[0].querySelector('.name').textContent; }).join()");
    }

    @Test
    public void aFilteredNodeShowsWhatIsUnderIt() {
        run("CREATE DATABASE dwell; CREATE TABLE dwell.public.orders (i INT); CREATE TABLE dwell.public.other (i INT)");
        window.act("document.getElementById('tree-refresh').click()");
        final String filter = "document.getElementById('tree-filter').dispatchEvent(new Event('input'))";
        window.act("document.getElementById('tree-filter').value = 'dwe'; " + filter);
        assertEquals("DWELL", namesShown());
        window.act("page.open('DWELL')");
        assertEquals("DWELL,INFORMATION_SCHEMA,PUBLIC", namesShown());
        window.act("page.open('PUBLIC')");
        window.act("page.open('Tables')");
        window.act("page.open('PUBLIC')");
        // A name further down opens the way to it and leaves out its neighbours.
        window.act("document.getElementById('tree-filter').value = 'orde'; " + filter);
        assertEquals("DWELL,PUBLIC,Tables,ORDERS", namesShown());
        window.act("document.getElementById('tree-filter').value = 'nothing'; " + filter);
        assertEquals("", namesShown());
    }

    @Test
    public void theHistoryReachesBackAndKeepsTheLatestSearch() {
        run("SELECT 'nee' || 'dle'");
        for (int i = 0; i < 1050; i++) {
            window.send("SELECT " + i);
        }
        window.act("document.getElementById('hist-scope').value = 'all'; document.getElementById('hist-text').value"
            + " = 'dle'; document.getElementById('hist-refresh').click()");
        assertEquals("SELECT 'nee' || 'dle'",
            window.eval("document.getElementById('hist-list').querySelectorAll('.sql')[0].textContent"));
        // The first search's answer comes last.
        window.act("page.held = '%slow%'; document.getElementById('hist-text').value = 'slow';"
            + " document.getElementById('hist-refresh').click()");
        window.act("document.getElementById('hist-text').value = 'dle';"
            + " document.getElementById('hist-refresh').click()");
        window.act("page.held = null");
        assertEquals("SELECT 'nee' || 'dle'",
            window.eval("document.getElementById('hist-list').querySelectorAll('.sql')[0].textContent"));
    }

    @Test
    public void onlyTheLinesInSightArePainted() {
        window.act("page.area().clientHeight = 200; page.type('/* one\\n' + 'x\\n'.repeat(4999) + '*/ SELECT 1')");
        assertEquals("51|1|0", window.eval("[page.pane().querySelectorAll('.gutter div').length - 1,"
            + " page.pane().querySelectorAll('.gutter div')[1].textContent,"
            + " page.pane().querySelectorAll('.tk-kw').length].join('|')"));
        window.act("page.area().scrollTop = 4990 * 20; page.area().dispatchEvent(new Event('scroll'))");
        assertEquals("4951|5001|1|translateY(-800px)", window.eval("(function (lines) { return [lines[1].textContent,"
            + " lines[lines.length - 1].textContent, page.pane().querySelectorAll('.tk-kw').length,"
            + " lines[0].style.transform].join('|'); }(page.pane().querySelectorAll('.gutter div')))"));
        // A comment that began far above is one still.
        assertTrue(window.eval("page.pane().querySelector('.tk-com').textContent").startsWith("x"));
    }
}
