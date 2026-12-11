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
package dev.frostlake.transaction;

import dev.frostlake.metastore.model.Stream;
import dev.frostlake.metastore.model.StreamVersion;

import java.util.List;

/**
 * What a statement of a lasting transaction leaves for the transaction's end where it changed a table streams read:
 * the version of the table it wrote, which the COMMIT writes into those streams and a ROLLBACK drops. It touches
 * the streams' records and nothing else, so a transaction that holds only such work beside its rows is ended
 * holding the engine's data alone (see {@link Transaction#endsOverRowsAndStreams}).
 */
public final class StreamVersionOutcome implements DataHeldOutcome {

    private final List<Stream> streams;
    private final StreamVersion version;

    /**
     * @param streams the streams that read the table
     * @param version the version of the table the statement wrote
     */
    public StreamVersionOutcome(final List<Stream> streams, final StreamVersion version) {
        this.streams = streams;
        this.version = version;
    }

    @Override
    public void committed() {
        for (final Stream stream : streams) {
            stream.addVersion(version);
        }
    }

    @Override
    public void rolledBack() {
        // A version of a transaction that rolled back was never written.
    }
}
