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

package dev.frostlake.persistence;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.storage.Row;

import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The data directories 0.5.0, 0.6.0, 0.7.0 and 0.8.0 wrote open: what they hold is answered as the release answers it,
 * taken over into this version's form, written to, and there after a restart. Each release has one directory with a log -
 * a checkpoint and statements after it, as a crash leaves it - and one kept by snapshots.
 *
 * <p>{@code released/answers.txt} holds the statements and their answers: {@code ? statement}, its rows on the lines
 * after it, {@code ! statement} for one that runs and whose answer holds a date, and {@code = restart} where the
 * engine is started again. The releases gave the answers themselves. Nothing here depends on the day it is asked.
 */
public class ReleasedDirectoriesTest {

    private static final String RESTART = "= restart";
    /** The GEOMETRY as versions from 0.7.0 on answer it; the two before gave its whole numbers as such. */
    private static final String SHAPE = "{\"coordinates\":[[0.000000000000000e+00,0.000000000000000e+00],"
        + "[3.000000000000000e+00,4.000000000000000e+00]],\"type\":\"LineString\"}";

    @TempDir
    Path dir;

    private static List<String> expected() throws IOException {
        final List<String> lines = new ArrayList<String>();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                ReleasedDirectoriesTest.class.getResourceAsStream("/released/answers.txt"), StandardCharsets.UTF_8))) {
            for (String line = in.readLine(); line != null; line = in.readLine()) {
                lines.add(line);
            }
        }
        return lines;
    }

    private static void ask(final DatabaseEngine engine, final String statement, final List<String> answers) {
        answers.add("? " + statement);
        try {
            for (final Row row : engine.executeQuery(statement).getRows()) {
                final StringBuilder line = new StringBuilder("  ");
                for (int i = 0; i < row.size(); i++) {
                    line.append(i > 0 ? " | " : "").append(row.getValue(i));
                }
                answers.add(line.toString().replace("\n", "\\n").replace("\t", "\\t"));
            }
        } catch (final RuntimeException refused) {
            answers.add("  REFUSED " + refused.getMessage().replace("\n", "\\n"));
        }
    }

    private static DatabaseEngine start(final Path directory, final boolean log) {
        final DatabaseEngine engine = new DatabaseEngine(ReleasedDirectories.config(directory, log));
        assertTrue(engine.getWalReplayFailures().isEmpty(), String.valueOf(engine.getWalReplayFailures()));
        engine.execute("USE SCHEMA kept.s");
        return engine;
    }

    private static void assertOpens(final Path directory, final boolean log) throws IOException {
        final List<String> expected = expected();
        final List<String> answers = new ArrayList<String>();
        DatabaseEngine engine = start(directory, log);
        try {
            for (final String line : expected) {
                if (line.startsWith("? ")) {
                    ask(engine, line.substring(2), answers);
                } else if (line.startsWith("! ")) {
                    engine.execute(line.substring(2));
                    answers.add(line);
                } else if (line.equals(RESTART)) {
                    engine.shutdown();
                    engine = start(directory, log);
                    answers.add(RESTART);
                }
            }
        } finally {
            engine.shutdown();
        }
        assertEquals(String.join("\n", expected), String.join("\n", answers));
        engine = start(directory, log);
        try {
            assertEquals(SHAPE, String.valueOf(engine.executeQuery("SELECT m FROM places WHERE id = 2").getRows().get(0)
                .getValue(0)));
        } finally {
            engine.shutdown();
        }
    }

    @ParameterizedTest
    @CsvSource({"0.5.0, log", "0.5.0, snapshot", "0.6.0, log", "0.6.0, snapshot", "0.7.0, log", "0.7.0, snapshot",
        "0.8.0, log", "0.8.0, snapshot"})
    public void whatAReleaseWroteOpensAndGoesOn(final String version, final String form) throws IOException {
        assertOpens(ReleasedDirectories.unpack(version + "-" + form, dir.resolve("data")), form.equals("log"));
    }

    /** One a build between two releases wrote, whose numeric type had another number. */
    @ParameterizedTest
    @CsvSource({"log", "snapshot"})
    public void whatABuildAfterTheLastReleaseWroteOpens(final String form) throws IOException {
        final Path directory = ReleasedDirectories.unpack("0.7.0-" + form, dir.resolve("data"));
        assertTrue(ReleasedDirectories.renumber(directory, 5833316455573016141L) > 1);
        assertOpens(directory, form.equals("log"));
    }

    /** One no engine ever wrote is refused, and never opened empty in its place. */
    @ParameterizedTest
    @CsvSource({"0.5.0, log", "0.5.0, snapshot", "0.7.0, log", "0.7.0, snapshot"})
    public void aNumberNoVersionHadIsRefused(final String version, final String form) throws IOException {
        final Path directory = ReleasedDirectories.unpack(version + "-" + form, dir.resolve("data"));
        assertTrue(ReleasedDirectories.renumber(directory, 42L) > 1);
        final Map<String, String> before = DirectoryCopies.contents(directory);
        Throwable refused = assertThrows(RuntimeException.class,
            new Executable() {
                @Override
                public void execute() {
                    new DatabaseEngine(ReleasedDirectories.config(directory, form.equals("log")));
                }
            });
        final StringBuilder said = new StringBuilder();
        for (; refused != null; refused = refused.getCause()) {
            said.append(refused.getMessage()).append('\n');
        }
        assertTrue(said.toString().contains("dev.frostlake.types.NumericType; local class incompatible: stream "
            + "classdesc serialVersionUID = 42"), said.toString());
        assertEquals(before, DirectoryCopies.contents(directory));
    }
}
