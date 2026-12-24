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

import jdk.jfr.FlightRecorder;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordedStackTrace;
import jdk.jfr.consumer.RecordingFile;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The exceptions a piece of work constructs, counted by the JVM's own flight recorder: every {@link Throwable} the
 * calling thread builds while the work runs, thrown or not and caught or not. A conversion that tries one reading
 * by catching another's refusal looks no different from outside; this is how a test sees it.
 *
 * <p>The work runs once before it is recorded, so that classes loading and caches filling for the first time are
 * not counted, and the recording is read back from a file once it has stopped, so the count is exact and waits on
 * nothing.
 */
public final class ConstructedThrowables {

    /** The frames of its stack an exception is described by. */
    private static final int FRAMES_SHOWN = 4;

    private ConstructedThrowables() {
    }

    /**
     * Whether this JVM records what {@link #during} reads.
     *
     * @return whether the flight recorder is there
     */
    public static boolean recorded() {
        return FlightRecorder.isAvailable();
    }

    /**
     * Runs the work once unrecorded and once recorded, and answers the exceptions its second run constructed.
     *
     * @param scratch a directory the recording is written to
     * @param work    the work, which must be repeatable
     * @return one line for each exception the calling thread constructed, its class and where: empty when none
     * @throws Exception when the work fails or the recording cannot be read
     */
    public static List<String> during(final Path scratch, final ProbedWork work) throws Exception {
        work.run();
        final Path file = Files.createTempFile(scratch, "constructed", ".jfr");
        try (Recording recording = new Recording()) {
            recording.enable("jdk.JavaExceptionThrow").withoutThreshold().withStackTrace();
            recording.start();
            try {
                work.run();
            } finally {
                recording.stop();
            }
            recording.dump(file);
        }
        final long self = Thread.currentThread().getId();
        final List<String> constructed = new ArrayList<>();
        for (final RecordedEvent event : RecordingFile.readAllEvents(file)) {
            if (event.getThread() != null && event.getThread().getJavaThreadId() == self) {
                constructed.add(described(event));
            }
        }
        return constructed;
    }

    /** An exception as its class and the first frames of its stack below the constructors. */
    private static String described(final RecordedEvent event) {
        final StringBuilder text = new StringBuilder(event.getClass("thrownClass").getName());
        final RecordedStackTrace stack = event.getStackTrace();
        if (stack == null) {
            return text.toString();
        }
        int shown = 0;
        for (final RecordedFrame frame : stack.getFrames()) {
            if (shown == FRAMES_SHOWN) {
                break;
            }
            if ("<init>".equals(frame.getMethod().getName())) {
                continue;
            }
            text.append(shown == 0 ? " at " : " < ").append(frame.getMethod().getType().getName()).append('.')
                .append(frame.getMethod().getName()).append(':').append(frame.getLineNumber());
            shown++;
        }
        return text.toString();
    }
}
