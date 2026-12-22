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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.jline.terminal.impl.DumbTerminal;

/**
 * One console session driven from a test: the console reads the given lines as a person would type them, and what it
 * prints is the answer. The session ends at its exit command or with its input.
 */
final class ConsoleSession {

    private ConsoleSession() {
    }

    /**
     * Runs a console over these lines.
     *
     * @param historyFile where the session keeps its history
     * @param lines       what is typed, a line each
     * @return everything the console printed, with the line ends of every platform read as one
     * @throws IOException when the terminal cannot be made
     */
    static String printed(final Path historyFile, final String... lines) throws IOException {
        final StringBuilder typed = new StringBuilder();
        for (final String line : lines) {
            typed.append(line).append('\n');
        }
        final ByteArrayOutputStream output = new ByteArrayOutputStream();
        final DumbTerminal terminal = new DumbTerminal(
            new ByteArrayInputStream(typed.toString().getBytes(StandardCharsets.UTF_8)), output);
        new ConsoleClient(terminal, historyFile).run();
        return output.toString(StandardCharsets.UTF_8).replace("\r\n", "\n").replace("\r", "\n");
    }

    /**
     * What a console answers these lines with, from its first prompt on: the banner, every statement's time and
     * every query id are left out, since no two runs agree on them.
     *
     * @param historyFile where the session keeps its history
     * @param lines       what is typed, a line each
     * @return the prompts and the answers
     * @throws IOException when the terminal cannot be made
     */
    static String answered(final Path historyFile, final String... lines) throws IOException {
        final String printed = printed(historyFile, lines);
        return printed.substring(printed.indexOf("frostlake> ")).replaceAll("\\(\\d+ ms\\)", "(N ms)")
            .replaceAll("(?m)^query_id: .*\\n", "");
    }
}
