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

package dev.frostlake.http.streaming;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The files a streaming client wrote and no channel has loaded yet take a bounded part of the memory: a file that
 * would carry them past the bound is answered as an object store answers a client it asks to slow down, and there
 * is room again once a channel has loaded a file.
 */
public class StreamingFilesBoundTest {

    @Test
    public void aFilePastTheBoundIsRefusedUntilAFileHeldIsLoaded() {
        final StreamingFiles files = new StreamingFiles(10L);
        final String place = files.pipeInfo("host", "HEX").path("rowset_stage_location").path("location").asString();
        files.store(place + "a", new byte[6]);
        assertEquals(6L, files.heldBytes());
        final StreamingRefusal refused = assertThrows(StreamingRefusal.class, new Executable() {
            @Override
            public void execute() {
                files.store(place + "b", new byte[5]);
            }
        });
        assertEquals(503, refused.status());
        assertEquals("SlowDown", refused.code());
        assertEquals("Please reduce your request rate.", refused.getMessage());
        assertEquals(6L, files.heldBytes());

        // A file written again takes the place of the one held: only its growth counts.
        files.store(place + "a", new byte[10]);
        assertEquals(10L, files.heldBytes());

        files.loaded(place + "a");
        assertEquals(0L, files.heldBytes());
        files.store(place + "b", new byte[5]);
        assertEquals(5L, files.heldBytes());
        files.loaded(place + "never written");
        assertEquals(5L, files.heldBytes());
    }
}
