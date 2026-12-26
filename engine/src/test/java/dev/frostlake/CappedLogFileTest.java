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

package dev.frostlake;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The tests' log holds what was written last, never more than its size. */
public class CappedLogFileTest {

    @TempDir
    private Path directory;

    @Test
    public void aWritePastTheSizeStartsTheFileOver() throws IOException {
        final Path path = directory.resolve("capped.log");
        Files.writeString(path, "an earlier run's");
        try (CappedLogFile log = new CappedLogFile(path.toString(), 10)) {
            log.write("12345".getBytes(StandardCharsets.UTF_8));
            log.write("67890".getBytes(StandardCharsets.UTF_8));
            assertEquals("1234567890", Files.readString(path));
            log.write('a');
            assertEquals("a", Files.readString(path));
            log.write("bcd".getBytes(StandardCharsets.UTF_8));
            assertEquals("abcd", Files.readString(path));
        }
    }
}
