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
package dev.frostlake.executor.commands;

import dev.frostlake.executor.ParseTreeText;
import dev.frostlake.executor.QueryExecutor;
import dev.frostlake.executor.ShowResultHelpers;
import dev.frostlake.functions.scalar.context.DefinitionOwnership;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.IngestChannel;
import dev.frostlake.metastore.IngestChannels;
import dev.frostlake.metastore.model.Pipe;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.storage.Row;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * The rows of SHOW CHANNELS: the channels clients stream rows by, which the server that serves them holds; an engine
 * no server stands before has none. A channel of a table's default pipe is told under its table, any other under its
 * pipe with the table the pipe loads. A channel is listed to a session that sees the table or the pipe, and one whose
 * table or pipe is not there any more, or is another one under its name, is not listed.
 */
final class ChannelListing {

    /** What a table's default pipe is named by, after the table's name. */
    private static final String DEFAULT_PIPE = "-STREAMING";

    private final Catalog catalog;
    private final DefinitionOwnership ownership;

    ChannelListing(final Catalog catalog, final DefinitionOwnership ownership) {
        this.catalog = catalog;
        this.ownership = ownership;
    }

    /**
     * @param schemas the schemas listed
     * @param table   the one table listed, or null for every one
     * @param pipe    the one pipe listed, or null for every one
     * @return the rows, by place and name
     */
    List<Row> rows(final List<Schema> schemas, final String table, final String pipe) {
        final IngestChannels held = catalog.getIngestChannels();
        final List<Row> rows = new ArrayList<>();
        if (held == null) {
            return rows;
        }
        for (final Schema schema : schemas) {
            for (final IngestChannel channel : held.opened()) {
                if (channel.getDatabase().equals(schema.getDatabaseName())
                        && channel.getSchema().equals(schema.getName())) {
                    add(rows, schema, channel, table, pipe);
                }
            }
        }
        Collections.sort(rows, new Comparator<Row>() {
            @Override
            public int compare(final Row one, final Row other) {
                for (final int cell : new int[] {2, 3, 1, 8}) {
                    final int order = String.valueOf(one.getValue(cell)).compareTo(String.valueOf(other.getValue(cell)));
                    if (order != 0) {
                        return order;
                    }
                }
                return 0;
            }
        });
        return rows;
    }

    private void add(final List<Row> rows, final Schema schema, final IngestChannel channel, final String table,
                     final String pipe) {
        final String through = channel.getPipe();
        final Pipe named = schema.hasPipeExact(through) ? schema.getPipeExact(through) : null;
        final String target;
        if (named != null) {
            if (!ownership.sees("PIPE", schema.qualifiedName(named.getName()), named.getOwner())) {
                return;
            }
            target = loadedTable(named);
        } else {
            target = through.endsWith(DEFAULT_PIPE)
                ? through.substring(0, through.length() - DEFAULT_PIPE.length()) : through;
            final Table loaded = schema.tableExact(target);
            if (loaded == null || loaded.getCreatedTime().toEpochMilli() > channel.getCreatedOnMs()
                    || !ownership.sees("TABLE", schema.qualifiedName(target), loaded.getOwner())) {
                return;
            }
        }
        if (table != null && !table.equals(target) || pipe != null && !pipe.equals(through)) {
            return;
        }
        rows.add(new Row(Arrays.<Object>asList(
            ShowResultHelpers.createdOn(Instant.ofEpochMilli(channel.getCreatedOnMs())), channel.getName(),
            channel.getDatabase(), channel.getSchema(), target, Long.valueOf(channel.getClientSequencer()),
            Long.valueOf(channel.getRowSequencer()), channel.getOffsetToken(), named != null ? through : target,
            named != null ? "PIPE" : "TABLE")));
    }

    /** The table a pipe's COPY loads, by its own name, or null for a definition that names none. */
    private static String loadedTable(final Pipe pipe) {
        final FrostlakeParser.SqlScriptContext script = QueryExecutor.parsedScriptQuietly(pipe.getCopyStatement());
        if (script.flowChain().isEmpty() || script.flowChain(0).statement(0).dmlStatement() == null
                || script.flowChain(0).statement(0).dmlStatement().copyIntoStatement() == null) {
            return null;
        }
        final FrostlakeParser.ObjectNameContext name =
            script.flowChain(0).statement(0).dmlStatement().copyIntoStatement().objectName();
        if (name == null || name.qualifiedName() == null) {
            return null;
        }
        final String[] parts = ParseTreeText.qualifiedNameParts(name.qualifiedName());
        return parts[parts.length - 1];
    }
}
