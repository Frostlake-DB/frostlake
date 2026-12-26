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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for console commands (!set, !define, !source, !spool, etc.). Each test types its lines into a console of its
 * own and reads what that console prints and spools; one test starts the program itself.
 */
public class ConsoleCommandsTest {

    @TempDir
    private Path dir;

    /** What the console prints when these lines are typed and then its input ends. */
    private String console(final String... lines) throws IOException {
        return ConsoleSession.printed(dir.resolve("history.txt"), lines);
    }

    /** What the console spools of these lines, its times and query ids left out. */
    private String spooled(final String... lines) throws IOException {
        final Path spool = dir.resolve("spool.txt");
        final String[] all = new String[lines.length + 2];
        all[0] = "!spool " + spool;
        System.arraycopy(lines, 0, all, 1, lines.length);
        all[lines.length + 1] = "!spool";
        final String printed = console(all);
        assertTrue(printed.contains("Spooling to file: " + spool), printed);
        assertTrue(printed.contains("Spooling stopped. Output written to: " + spool), printed);
        return Files.readString(spool).replaceAll("\\(\\d+ ms\\)", "(N ms)")
            .replaceAll("(?m)^query_id: .*\\R", "").replace("\r\n", "\n");
    }

    private static void assertPrinted(final String printed, final String... expected) {
        for (final String text : expected) {
            assertTrue(printed.contains(text), "'" + text + "' in: " + printed);
        }
    }

    @Test
    public void aVariableStandsWhereverItsNameIsWritten() throws IOException {
        assertEquals("""
            N,WORD
            7,seven
            1 row(s) returned (N ms)

            """, spooled("!set output_format csv", "!set COL 7", "!define WORD seven",
            "SELECT &COL AS n, '&WORD' AS word WHERE &COL > 6;"));
        assertPrinted(console("!set COL 7", "!define WORD seven", "!print COL", "!print NOTHING", "!set ONE",
            "!define ONE"),
            "Variable 'COL' set to: 7", "Variable 'WORD' defined: seven", "COL = 7",
            "Variable 'NOTHING' not defined", "Usage: !set [NAME VALUE]", "Usage: !define NAME VALUE");
    }

    @Test
    public void aSourceFileRunsItsStatementsAndItsCommands() throws IOException {
        final Path source = dir.resolve("source.sql");
        Files.writeString(source, """
            -- This is a comment
            CREATE DATABASE test_source_db;
            # Another comment style
            CREATE TABLE test_table (id INTEGER, name VARCHAR);

            INSERT INTO test_table
              VALUES (1, 'Alice;'),
                     (2, 'Bob');
            !set output_format csv
            SELECT * FROM test_table ORDER BY id;
            -- Comment at end
            """);
        assertPrinted(spooled("!source " + source), "\nID,NAME\n1,Alice;\n2,Bob\n2 row(s) returned (N ms)\n");
        assertPrinted(console("!source " + source), "Finished executing 11 lines from " + source);
        assertPrinted(console("!source " + dir.resolve("nothing.sql")), "ERROR: Failed to read file: ");
    }

    /**
     * A variable stands for its value in every statement of a source file: one that ends with its semicolon, one a
     * command's line ends, and the one the file ends in.
     */
    @Test
    public void aSourceFilesStatementsReadTheVariables() throws IOException {
        final Path source = dir.resolve("variables.sql");
        Files.writeString(source, """
            !define N 7
            SELECT &N AS a;
            SELECT &N + 1 AS b
            !define M 5
            SELECT &N + &M AS c
            """);
        assertPrinted(spooled("!set output_format csv", "!source " + source), "A\n7\n1 row(s) returned (N ms)\n",
            "B\n8\n1 row(s) returned (N ms)\n", "C\n12\n1 row(s) returned (N ms)\n");
    }

    @Test
    public void aSpoolFileHoldsARefusalToo() throws IOException {
        assertEquals("""
            ERROR: SQL compilation error:
            syntax error line 1 at position 6 unexpected '<EOF>'.

            """, spooled("SELECT;"));
        assertPrinted(console("!spool"), "Spooling is not active");
    }

    @Test
    public void aCsvAnswerQuotesWhatNeedsIt() throws IOException {
        assertEquals("""
            A,B,C,D
            Simple,"Contains,comma","Contains""quote","Contains
            newline"
            1 row(s) returned (N ms)

            """, spooled("!set output_format csv",
            "SELECT 'Simple' a, 'Contains,comma' b, 'Contains\"quote' c, 'Contains\\nnewline' d;"));
    }

    @Test
    public void aJsonAnswerWritesNumbersBareAndEscapesText() throws IOException {
        assertEquals("""
            [
              {"ID": 1, "NAME": "Text with \\"quotes\\"", "V": null},
              {"ID": 2, "NAME": "Text with\\nnewline", "V": true},
              {"ID": 3, "NAME": "Path\\\\with", "V": false}
            ]
            3 row(s) returned (N ms)

            """, spooled("!set output_format json", "SELECT column1 id, column2 name, column3 v FROM VALUES"
                + " (1, 'Text with \"quotes\"', NULL), (2, 'Text with\\nnewline', TRUE), (3, 'Path\\\\with', FALSE)"
                + " ORDER BY 1;"));
    }

    @Test
    public void anXmlAnswerEscapesText() throws IOException {
        assertEquals("""
            <?xml version="1.0" encoding="UTF-8"?>
            <resultset>
              <row>
                <ID>1</ID>
                <NAME>&lt;tags&gt; &amp; &quot;quotes&quot; and &apos;apostrophes&apos;</NAME>
              </row>
            </resultset>
            1 row(s) returned (N ms)

            """, spooled("!set output_format xml",
            "SELECT 1 id, '<tags> & \"quotes\" and ''apostrophes''' name;"));
    }

    @Test
    public void anHtmlAnswerIsATable() throws IOException {
        assertEquals("""
            <table border="1">
              <thead>
                <tr>
                  <th>ID</th>
                  <th>NAME</th>
                </tr>
              </thead>
              <tbody>
                <tr>
                  <td>1</td>
                  <td>&lt;Alice&gt;</td>
                </tr>
              </tbody>
            </table>
            1 row(s) returned (N ms)

            """, spooled("!set output_format html", "SELECT 1 id, '<Alice>' name;"));
    }

    @Test
    public void anUnknownFormatIsRefusedAndTheOldOneKept() throws IOException {
        assertPrinted(console("!set output_format csv", "!set output_format yaml", "!set"),
            "Output format set to: csv",
            "ERROR: Invalid output format. Valid values: table, csv, json, xml, html", "  output_format = csv");
    }

    /**
     * The program itself, started as a person starts it: it runs the file named after {@code -f}, then reads its
     * standard input until that ends.
     */
    @Test
    public void theProgramRunsItsStartupFileThenItsInput() throws IOException, InterruptedException {
        final Path startup = dir.resolve("startup.sql");
        Files.writeString(startup, """
            !set output_format csv
            !define N 7
            """);
        final Path input = dir.resolve("input.txt");
        final Path output = dir.resolve("output.txt");
        Files.write(input, List.of("SELECT &N + 1 AS typed;"), StandardCharsets.UTF_8);
        final Process process = new ProcessBuilder(
            System.getProperty("java.home") + File.separator + "bin" + File.separator + "java", "-Xmx1g",
            "-Duser.home=" + dir, "-Dfile.encoding=UTF-8", "-cp", System.getProperty("java.class.path"),
            ConsoleClient.class.getName(), "-f", startup.toString())
            .directory(dir.toFile())
            .redirectErrorStream(true)
            .redirectInput(input.toFile())
            .redirectOutput(output.toFile())
            .start();
        try {
            assertTrue(process.waitFor(120, TimeUnit.SECONDS), "the console ends with its input");
        } finally {
            process.destroyForcibly();
        }
        assertEquals(0, process.exitValue());
        final String printed = Files.readString(output).replace("\r\n", "\n");
        assertPrinted(printed, "Executing SQL from file: " + startup + "\n", "> !set output_format csv\n",
            "Output format set to: csv\n", "Variable 'N' defined: 7\n",
            "Finished executing 2 lines from " + startup + "\n", "TYPED\n8\n1 row(s) returned (");
        assertTrue(printed.indexOf("Finished executing 2 lines") < printed.indexOf("Type !help for help, !quit"),
            "the file runs before the banner: " + printed);
    }

    @Test
    public void aSystemCommandAnswersItsOutputAndItsExitCode() throws IOException {
        final String java = System.getProperty("java.home") + File.separator + "bin" + File.separator + "java";
        assertPrinted(console("!system " + java + " -version"), "Command completed with exit code: 0");
    }
}
