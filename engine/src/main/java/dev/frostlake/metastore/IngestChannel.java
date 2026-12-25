/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package dev.frostlake.metastore;

/** One channel of a pipe as SHOW CHANNELS tells it: its place, its name, its sequencers and its last offset token. */
public final class IngestChannel {

    private final String database;
    private final String schema;
    private final String pipe;
    private final String name;
    private final long createdOnMs;
    private final long clientSequencer;
    private final long rowSequencer;
    private final String offsetToken;

    /**
     * @param database        the pipe's database
     * @param schema          the pipe's schema
     * @param pipe            the pipe, a table's default one included
     * @param name            the channel's name
     * @param createdOnMs     when it was first opened, in milliseconds
     * @param clientSequencer how often it was opened
     * @param rowSequencer    how many batches it took since it was opened last
     * @param offsetToken     the offset token of its last batch, or null
     */
    public IngestChannel(final String database, final String schema, final String pipe, final String name,
                         final long createdOnMs, final long clientSequencer, final long rowSequencer,
                         final String offsetToken) {
        this.database = database;
        this.schema = schema;
        this.pipe = pipe;
        this.name = name;
        this.createdOnMs = createdOnMs;
        this.clientSequencer = clientSequencer;
        this.rowSequencer = rowSequencer;
        this.offsetToken = offsetToken;
    }

    public String getDatabase() {
        return database;
    }

    public String getSchema() {
        return schema;
    }

    public String getPipe() {
        return pipe;
    }

    public String getName() {
        return name;
    }

    public long getCreatedOnMs() {
        return createdOnMs;
    }

    public long getClientSequencer() {
        return clientSequencer;
    }

    public long getRowSequencer() {
        return rowSequencer;
    }

    public String getOffsetToken() {
        return offsetToken;
    }
}
