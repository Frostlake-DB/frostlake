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

package dev.frostlake.console;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.frostlake.BuildInfo;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A console session driven line by line: what is typed is read from the terminal the console is given, and what the
 * console prints there is the answer the tests read.
 */
public class ConsoleClientTest {

    @TempDir
    private Path dir;

    private Path history() {
        return dir.resolve("history");
    }

    private String answered(final String... lines) throws IOException {
        return ConsoleSession.answered(history(), lines);
    }

    @Test
    public void aSessionOpensWithItsBanner() throws IOException {
        final String version = "     Version " + BuildInfo.version();
        assertEquals("╔" + "═".repeat(60) + "╗\n"
            + "║     Frostlake SQL Engine - Interactive Console             ║\n"
            + "║" + version + " ".repeat(60 - version.length()) + "║\n"
            + "╚" + "═".repeat(60) + "╝\n"
            + "\n"
            + "Type SQL commands followed by semicolon (;) to execute.\n"
            + "Type !help for help, !quit to quit.\n"
            + "Use UP/DOWN arrows to navigate command history.\n"
            + "\n"
            + "frostlake> ", ConsoleSession.printed(history()));
    }

    @Test
    public void aStatementIsAnsweredAsATable() throws IOException {
        assertEquals("""
            frostlake> ┼───┼───┼
            │ A │ B │
            ┼───┼───┼
            │ 1 │ x │
            ┼───┼───┼
            1 row(s) returned (N ms)

            frostlake>\s""", answered("SELECT 1 AS a, 'x' AS b;"));
        final String printed = ConsoleSession.printed(history(), "SELECT 1 AS a;");
        assertTrue(printed.matches("(?s).*\n1 row\\(s\\) returned \\(\\d+ ms\\)\nquery_id: [0-9a-f-]{36}\n\nfrostlake> "),
            printed);
    }

    @Test
    public void aStatementRunsOverSeveralLinesUntilItsSemicolon() throws IOException {
        assertEquals("""
            frostlake> ... ... ┼────────┼
            │ ANSWER │
            ┼────────┼
            │ 42     │
            ┼────────┼
            1 row(s) returned (N ms)

            frostlake>\s""", answered("SELECT", "  41 + 1 AS answer", ";"));
    }

    @Test
    public void aRefusalIsPrintedAndTheSessionGoesOn() throws IOException {
        assertEquals("""
            frostlake> ERROR: SQL compilation error:
            syntax error line 1 at position 6 unexpected '<EOF>'.

            frostlake> ┼─────┼
            │ TWO │
            ┼─────┼
            │ 2   │
            ┼─────┼
            1 row(s) returned (N ms)

            frostlake>\s""", answered("SELECT;", "SELECT 2 AS two;"));
    }

    @Test
    public void anEmptyLineBeforeAStatementAsksAgain() throws IOException {
        assertEquals("""
            frostlake> frostlake> frostlake> ... ... ┼─────┼
            │ ONE │
            ┼─────┼
            │ 1   │
            ┼─────┼
            1 row(s) returned (N ms)

            frostlake>\s""", answered("", "   ", "SELECT", "", "1 AS one;"),
            "an empty line starts no statement, and inside one it is a line of it");
        assertEquals("frostlake> frostlake> Goodbye!\n", answered("", "!quit"));
    }

    @Test
    public void anAnswerOfNoRowsSaysSo() throws IOException {
        assertEquals("""
            frostlake> (No rows)
            0 row(s) returned (N ms)

            frostlake>\s""", answered("SELECT 1 AS one WHERE 1 = 0;"));
    }

    @Test
    public void anExitCommandEndsTheSessionWhateverFollows() throws IOException {
        for (final String exit : new String[] {"!quit", "!exit", "!QUIT", "\\q", "\\quit", "\\exit", "  !quit  "}) {
            assertEquals("frostlake> Goodbye!\n", answered(exit, "SELECT 'after' AS never;"), exit);
        }
        assertEquals("frostlake> ... Goodbye!\n", answered("SELECT 1", "!quit"),
            "a command is read in the middle of a statement, which is dropped");
    }

    @Test
    public void theEndOfTheInputEndsTheSession() throws IOException {
        assertEquals("frostlake> ", answered());
        assertEquals("frostlake> ... ", answered("SELECT 1"), "an unfinished statement is not run");
    }

    @Test
    public void thePromptNamesTheCurrentDatabaseAndSchema() throws IOException {
        assertEquals("""
            frostlake> ┼───────────────────────────────────────────┼
            │ status                                    │
            ┼───────────────────────────────────────────┼
            │ Database CONSOLE_DB successfully created. │
            ┼───────────────────────────────────────────┼
            1 row(s) returned (N ms)

            CONSOLE_DB.PUBLIC> ┼──────────────────────────────────┼
            │ status                           │
            ┼──────────────────────────────────┼
            │ Statement executed successfully. │
            ┼──────────────────────────────────┼
            1 row(s) returned (N ms)

            CONSOLE_DB.INFORMATION_SCHEMA>\s""",
            answered("CREATE DATABASE console_db;", "USE SCHEMA information_schema;"));
    }

    @Test
    public void aVariableStandsInAStatementTypedAfterIt() throws IOException {
        assertEquals("""
            frostlake> Variable 'N' set to: 7
            frostlake> Variable 'WORD' defined: seven of them
            frostlake> Output format set to: csv
            frostlake> N,WORD
            7,seven of them
            1 row(s) returned (N ms)

            frostlake>\s""",
            answered("!set N 7", "!define WORD seven of them", "!set output_format csv",
                "SELECT &N AS n, '&WORD' AS word;"));
    }

    @Test
    public void theSmallCommandsAnswerALine() throws IOException {
        assertEquals("""
            frostlake> Command aborted.
            frostlake> Unknown command: !nosuch
            Type !help for help.
            frostlake> Unknown command: \\nosuch
            Type !help for help.
            frostlake>\s""", answered("!abort", "!nosuch", "\\nosuch"));
    }

    @Test
    public void aCommandThatNeedsAnArgumentAnswersItsUsageWithoutOne() throws IOException {
        assertEquals("""
            frostlake> Usage: !source FILE
            frostlake> Usage: !source FILE
            frostlake> Usage: !source FILE
            frostlake> Usage: !system COMMAND
            frostlake> Usage: !system COMMAND
            frostlake> Usage: !system COMMAND
            frostlake> Usage: !define NAME VALUE
            frostlake> Usage: !define NAME VALUE
            frostlake> Usage: !define NAME VALUE
            frostlake> Usage: !set [NAME VALUE]
            frostlake>\s""",
            answered("!source", "\\source", "\\i", "!system", "\\system", "\\!", "!define", "\\define", "!define ONE",
                "!set ONE"));
    }

    @Test
    public void helpListsEveryCommand() throws IOException {
        for (final String help : new String[] {"!help", "\\h", "\\help", "\\?"}) {
            assertEquals("""
                frostlake>\s
                Commands (SnowSQL-style with ! prefix):
                  !quit, !exit           Exit the console
                  !help                  Show this help
                  !abort                 Abort current command
                  !clear                 Clear screen
                  !history               Show command history

                Variables and settings:
                  !set [NAME VALUE]      Set variable or show all variables
                  !define NAME VALUE     Define substitution variable
                  !print [VAR]           Print variable value or all variables
                  !options               Display connection options

                File operations:
                  !source FILE           Execute SQL from file
                  !spool [FILE]          Write output to file (or stop spooling)
                  !system COMMAND        Execute system shell command

                Quick queries:
                  !databases             Show all databases (SHOW DATABASES)
                  !tables                Show tables in current database (SHOW TABLES)
                  !views                 Show views in current database (SHOW VIEWS)
                  !functions             Show functions in current database (SHOW FUNCTIONS)
                  !procedures            Show procedures in current database (SHOW PROCEDURES)
                  !list                  List all databases (INFORMATION_SCHEMA)

                Compatibility:
                  Commands also work with \\ prefix (psql-style)
                  Example: \\quit, \\help, \\databases

                Navigation:
                  UP/DOWN arrows         Navigate command history
                  Ctrl+C                 Cancel current command / Exit
                  Ctrl+D                 Exit

                SQL commands:
                  Enter any SQL statement followed by semicolon (;)
                  Multi-line statements are supported
                  Use &VARIABLE syntax for variable substitution

                Examples:
                  CREATE DATABASE mydb;
                  USE DATABASE mydb;
                  CREATE TABLE users (id INTEGER, name VARCHAR);
                  SELECT * FROM users;
                  !define DB_NAME testdb
                  USE DATABASE &DB_NAME;
                  !set output_format csv
                  !spool output.txt
                  !databases             # Show all databases
                  !quit                  # Exit console

                frostlake>\s""", answered(help), help);
        }
    }

    /** The example statements the help prints are statements the console runs. */
    @Test
    public void theHelpsExamplesRun() throws IOException {
        final String answered = answered("CREATE DATABASE mydb;", "USE DATABASE mydb;",
            "CREATE TABLE users (id INTEGER, name VARCHAR);", "SELECT * FROM users;");
        assertFalse(answered.contains("ERROR"), answered);
        assertTrue(answered.endsWith("""
            │ Table USERS successfully created. │
            ┼───────────────────────────────────┼
            1 row(s) returned (N ms)

            MYDB.PUBLIC> (No rows)
            0 row(s) returned (N ms)

            MYDB.PUBLIC>\s"""), answered);
    }

    @Test
    public void theSettingsCommandsShowTheFormatTheSpoolFileAndTheVariables() throws IOException {
        final Path spool = dir.resolve("spool.txt");
        assertEquals("""
            frostlake>\s
            Connection Options:
              Database: (none)
              Schema: (none)

            Display Options:
              output_format: table

            File Options:
              spool: OFF

            frostlake>\s
            Current settings:
              output_format = table

            Variables:
              (none)

            frostlake>\s
            Variables:
              (none defined)

            frostlake> Variable 'A' set to: 1
            frostlake> Variable 'B' defined: two words
            frostlake> Output format set to: json
            frostlake> ERROR: Invalid output format. Valid values: table, csv, json, xml, html
            frostlake> Spooling to file: SPOOL
            frostlake>\s
            Connection Options:
              Database: (none)
              Schema: (none)

            Display Options:
              output_format: json

            File Options:
              spool: ON (writing to SPOOL)

            frostlake>\s
            Current settings:
              output_format = json
              spool_file = SPOOL

            Variables:
              A = 1
              B = two words

            frostlake>\s
            Variables:
              A = 1
              B = two words

            frostlake> A = 1
            frostlake> Variable 'NOTHING' not defined
            frostlake> Spooling stopped. Output written to: SPOOL
            frostlake> Spooling is not active
            frostlake>\s""",
            answered("!options", "!set", "!print", "!set A 1", "!define B two words", "!set output_format JSON",
                "!set output_format yaml", "!spool " + spool, "\\options", "\\set", "\\print", "!print A",
                "\\print NOTHING", "!spool", "\\spool").replace(spool.toString(), "SPOOL"));
    }

    @Test
    public void theOptionsNameTheCurrentDatabaseAndSchema() throws IOException {
        final String answered = answered("!set output_format csv", "CREATE DATABASE console_db;", "!options");
        assertTrue(answered.endsWith("""
            CONSOLE_DB.PUBLIC>\s
            Connection Options:
              Database: CONSOLE_DB
              Schema: PUBLIC

            Display Options:
              output_format: csv

            File Options:
              spool: OFF

            CONSOLE_DB.PUBLIC>\s"""), answered);
    }

    /** Each quick command runs its SHOW statement or its INFORMATION_SCHEMA query. */
    @Test
    public void theQuickCommandsListTheCatalog() throws IOException {
        final String[] setup = {"!set output_format csv", "CREATE DATABASE console_db;", "CREATE TABLE t (id INT);",
            "CREATE VIEW v AS SELECT id FROM t;",
            "CREATE FUNCTION console_fn() RETURNS NUMBER AS '1';",
            "CREATE PROCEDURE console_proc() RETURNS NUMBER LANGUAGE SQL AS 'BEGIN RETURN 1; END';"};
        assertListed(setup, new String[] {"!tables", "\\dt", "\\tables"},
            ",T,CONSOLE_DB,PUBLIC,TABLE,,,0,0,SYSADMIN,1,", "\n1 row(s) returned (N ms)\n");
        assertListed(setup, new String[] {"!views", "\\dv", "\\views"},
            ",V,,CONSOLE_DB,PUBLIC,SYSADMIN,,CREATE VIEW v AS SELECT id FROM t,false,false,ROLE,OFF\n"
                + "1 row(s) returned (N ms)\n");
        assertListed(setup, new String[] {"!databases", "\\db", "\\databases"},
            ",CONSOLE_DB,N,Y,,SYSADMIN,,,1,STANDARD,ROLE,NULL,NULL,NULL\n", "\n2 row(s) returned (N ms)\n");
        assertListed(setup, new String[] {"!list", "\\l", "\\list"},
            "DATABASE_NAME,DATABASE_OWNER,IS_TRANSIENT,COMMENT,CREATED,LAST_ALTERED,RETENTION_TIME,TYPE,"
                + "REPLICABLE_WITH_FAILOVER_GROUPS,OWNER_ROLE_TYPE\n"
                + "CONSOLE_DB,SYSADMIN,NO,NULL,TIME,TIME,1,STANDARD,UNSET,ROLE\n1 row(s) returned (N ms)\n");
        assertListed(setup, new String[] {"!functions", "\\df", "\\functions"}, ",CONSOLE_FN,PUBLIC,N,N,N,0,0,");
        assertListed(setup, new String[] {"!procedures", "\\dp", "\\procedures"}, ",CONSOLE_PROC,PUBLIC,N,N,N,0,0,");
    }

    /** After the setup lines, each spelling of a command answers the same, and that answer holds every text. */
    private void assertListed(final String[] setup, final String[] spellings, final String... expected)
            throws IOException {
        final String before = answered(setup);
        String first = null;
        for (final String spelling : spellings) {
            final String[] lines = new String[setup.length + 1];
            System.arraycopy(setup, 0, lines, 0, setup.length);
            lines[setup.length] = spelling;
            final String listed = answered(lines).substring(before.length())
                .replaceAll("\\d{4}-\\d\\d-\\d\\dT[0-9:.]+Z", "TIME");
            for (final String text : expected) {
                assertTrue(listed.contains(text), spelling + ": '" + text + "' in: " + listed);
            }
            if (first == null) {
                first = listed;
            }
            assertEquals(first, listed, spelling);
        }
    }

    @Test
    public void clearPrintsTheBannerAgain() throws IOException {
        final String once = ConsoleSession.printed(history());
        for (final String clear : new String[] {"!clear", "\\c", "\\clear"}) {
            assertEquals(once + once, ConsoleSession.printed(dir.resolve("history-" + clear.substring(1)), clear),
                clear);
        }
    }

    @Test
    public void historyListsTheLinesTypedAndIsKeptBetweenSessions() throws IOException {
        assertEquals("""
            frostlake> ┼───┼
            │ A │
            ┼───┼
            │ 1 │
            ┼───┼
            1 row(s) returned (N ms)

            frostlake> Command aborted.
            frostlake>\s
            Command History:
              1: SELECT 1 AS a;
              2: !abort
              3: !history

            Total: 3 commands
            History file: HISTORY

            frostlake>\s""", answered("SELECT 1 AS a;", "!abort", "!history").replace(history().toString(), "HISTORY"));
        assertTrue(Files.readString(history()).matches("\\d+:SELECT 1 AS a;\n\\d+:!abort\n\\d+:!history\n"),
            Files.readString(history()));
        assertEquals("""
            frostlake>\s
            Command History:
              1: SELECT 1 AS a;
              2: !abort
              3: !history
              4: \\history

            Total: 4 commands
            History file: HISTORY

            frostlake> Goodbye!
            """, answered("\\history", "!quit").replace(history().toString(), "HISTORY"));
    }
}
