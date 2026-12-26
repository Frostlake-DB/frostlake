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

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.TimeUnit;

/** A process that asks for a data directory once, says whether it got it and ends (see DataDirectoryLockTest). */
public final class LockingProcess {

    private LockingProcess() {
    }

    /**
     * Runs one.
     *
     * @param directory the directory it asks for
     * @return {@code taken}, or the message it was refused with
     */
    static String run(final Path directory) throws IOException, InterruptedException {
        final Path answer = Files.createTempFile("fl-locking", ".txt");
        final Path printed = Files.createTempFile("fl-locking", ".out");
        try {
            final Process process = new ProcessBuilder(
                System.getProperty("java.home") + File.separator + "bin" + File.separator + "java", "-Xmx64m",
                "-Dfile.encoding=UTF-8", "-cp", System.getProperty("java.class.path"), LockingProcess.class.getName(),
                directory.toString(), answer.toString())
                .directory(answer.getParent().toFile())
                .redirectErrorStream(true)
                .redirectOutput(printed.toFile())
                .start();
            if (!process.waitFor(120, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return "the process did not end: " + Files.readString(printed);
            }
            return process.exitValue() == 0 ? Files.readString(answer, StandardCharsets.UTF_8)
                : Files.readString(printed);
        } finally {
            Files.delete(answer);
            Files.delete(printed);
        }
    }

    public static void main(final String[] args) throws IOException {
        String answer;
        try {
            DataDirectoryLock.acquire(Paths.get(args[0]));
            answer = "taken";
        } catch (final IOException refused) {
            answer = refused.getMessage();
        }
        Files.writeString(Paths.get(args[1]), answer, StandardCharsets.UTF_8);
    }
}
