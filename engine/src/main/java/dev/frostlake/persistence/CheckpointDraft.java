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

import dev.frostlake.storage.TableStorage;
import dev.frostlake.storage.WrittenChunk;
import dev.frostlake.storage.WrittenRows;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/** A checkpoint that is written and that the log does not name yet. */
final class CheckpointDraft {

    final long number;
    final RowFilesWriter files;
    Map<TableStorage, WrittenRows> written;
    Map<Long, WrittenFrame> frames;
    Map<Long, Integer> liveRows;
    Map<Long, Long> fileBytes;

    CheckpointDraft(final long number, final RowFilesWriter files) {
        this.number = number;
        this.files = files;
    }

    /**
     * Notes the frames the checkpoint names, of those it wrote and those written before, and the files they are in.
     *
     * @param before      the frames of the last successful checkpoint
     * @param bytesBefore the sizes of its files
     */
    void account(final Map<Long, WrittenFrame> before, final Map<Long, Long> bytesBefore) {
        final LiveRows live = new LiveRows();
        for (final WrittenRows table : written.values()) {
            for (final WrittenChunk chunk : table.chunks().values()) {
                live.add(chunk.runs());
            }
        }
        liveRows = live.counts();
        frames = new LinkedHashMap<Long, WrittenFrame>();
        fileBytes = new HashMap<Long, Long>();
        for (final Long number : liveRows.keySet()) {
            WrittenFrame frame = files.frames().get(number);
            if (frame == null) {
                frame = before.get(number);
            }
            frames.put(number, frame);
            final Long file = Long.valueOf(frame.file);
            final Long bytes = files.fileBytes().get(file);
            fileBytes.put(file, bytes != null ? bytes : bytesBefore.get(file));
        }
    }
}
