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

import dev.frostlake.executor.commands.FailureCode;
import dev.frostlake.executor.copy.RowsAtFault;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Loads one batch of rows - a request's NDJSON body - through a pipe. A batch is one INSERT, however many rows it
 * holds, committed as it ends, like the same statement sent by any client: it takes the table's locks, is logged
 * where the engine keeps a log, and is what a stream or a dynamic table over the table sees. The request waits for
 * the engine once, for that statement. The rows are no part of the INSERT's text: the statement reads them from
 * the streaming source, and the log keeps them beside the statement.
 *
 * <p>The service loads with {@code ON_ERROR = CONTINUE} (documented): a row that cannot be loaded is counted and
 * left out, and the others are loaded. A line that is no JSON object is such a row. Where the INSERT fails on a
 * value, the engine has judged every row of it alone (see {@link RowsAtFault}): the batch is loaded again in one
 * transaction without the rows at fault, the last of which is loaded alone for the sentence the channel tells. Where
 * the rows could not be judged, or the others do not load without them - two of them hold one key -, the batch is
 * loaded by statements of up to a thousand rows and about a megabyte, and each statement that fails by halves: a half
 * that fails is halved again until the rows at fault stand alone and are left out. The transaction commits the others
 * together. Rows that name different ones of the table's
 * defaulted columns are loaded by a statement each, in one transaction as well. A statement refused for anything
 * but a row's value - the table gone, a privilege missing - fails the request and loads nothing.
 */
public final class StreamingLoader {

    private static final JsonMapper MAPPER = JsonMapper.builder()
        .enable(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .build();

    /** The most rows one statement of a batch that is loaded in several loads. */
    static final int STATEMENT_ROWS = 1000;
    /** The size of the rows' JSON text past which a statement's rows are ended, in such a batch. */
    static final int STATEMENT_CHARS = 1 << 20;

    private final StreamingSql sql;
    private final StreamingPipe pipe;
    private final StreamingLoadResult result = new StreamingLoadResult();

    /**
     * @param sql  the request's statements
     * @param pipe the pipe the rows go through
     */
    public StreamingLoader(final StreamingSql sql, final StreamingPipe pipe) {
        this.sql = sql;
        this.pipe = pipe;
    }

    /**
     * Loads a batch.
     *
     * @param body the rows, one JSON object a line
     * @return what became of them
     * @throws StreamingRefusal          where the body holds no row
     * @throws StreamingStatementFailure where the load is refused for anything but a row's value
     */
    public StreamingLoadResult load(final byte[] body) {
        final Map<String, List<StreamingRow>> byShape = new LinkedHashMap<>();
        final String[] lines = new String(body, StandardCharsets.UTF_8).split("\n", -1);
        for (final String ended : lines) {
            final String line = ended.endsWith("\r") ? ended.substring(0, ended.length() - 1) : ended;
            if (line.isBlank()) {
                continue;
            }
            result.read();
            final StreamingRow row = read(line);
            if (row != null) {
                List<StreamingRow> rows = byShape.get(row.shape());
                if (rows == null) {
                    rows = new ArrayList<>();
                    byShape.put(row.shape(), rows);
                }
                rows.add(row);
            }
        }
        if (result.parsed() == 0) {
            throw StreamingRefusal.badRequest("The request body must be a non-empty NDJSON rowset.");
        }
        if (byShape.isEmpty()) {
            return result;
        }
        RowsAtFault atFault = null;
        if (byShape.size() == 1) {
            // The usual batch: its rows load alike, by one statement, which is the request's one wait for the
            // engine.
            final List<StreamingRow> rows = byShape.values().iterator().next();
            try {
                sql.load(pipe.insert(rows.get(0).shape()), rows);
                result.took(rows.size());
                return result;
            } catch (final StreamingStatementFailure failed) {
                if (!failed.isRowFault()) {
                    throw failed;
                }
                if (rows.size() == 1) {
                    result.rejected(failed.getMessage());
                    return result;
                }
                atFault = failed.rowsAtFault();
            }
        }
        // Rows of one shape go in statements of a bounded size, so a statement that fails is a small one to halve.
        final List<List<StreamingRow>> statements = new ArrayList<>();
        for (final List<StreamingRow> rows : byShape.values()) {
            int from = 0;
            int chars = 0;
            for (int i = 0; i < rows.size(); i++) {
                chars += rows.get(i).size();
                if (i + 1 - from == STATEMENT_ROWS || chars >= STATEMENT_CHARS || i + 1 == rows.size()) {
                    statements.add(rows.subList(from, i + 1));
                    from = i + 1;
                    chars = 0;
                }
            }
        }
        sql.run("BEGIN");
        try {
            if (atFault != null && leavesOut(byShape.values().iterator().next(), atFault)) {
                statements.clear();
            }
            for (final List<StreamingRow> rows : statements) {
                if (statements.size() == 1) {
                    // The whole is known to fail: its halves are tried.
                    halves(rows);
                } else {
                    place(rows);
                }
            }
            sql.run("COMMIT");
        } catch (final RuntimeException failed) {
            sql.attempt("ROLLBACK");
            throw failed;
        }
        return result;
    }

    /** One line of the body as a row, or null where it is none and is counted as rejected. */
    private StreamingRow read(final String line) {
        final JsonNode parsed;
        try {
            parsed = MAPPER.readTree(line);
        } catch (final JacksonException malformed) {
            result.rejected("Row " + result.parsed() + " is not valid JSON.");
            return null;
        }
        if (!(parsed instanceof ObjectNode)) {
            result.rejected("Row " + result.parsed() + " is not a JSON object.");
            return null;
        }
        return pipe.row((ObjectNode) parsed);
    }

    /**
     * Loads rows inside the transaction without those the engine found at fault, and counts these as rejected.
     *
     * @param atFault the rows at fault, or null where the engine did not judge every row
     * @return false where nothing was loaded and the rows at fault are to be found by loading
     */
    private boolean leavesOut(final List<StreamingRow> rows, final RowsAtFault atFault) {
        if (atFault == null || atFault.positions().isEmpty()) {
            return false;
        }
        for (final String sentence : atFault.sentences()) {
            final FailureCode family = FailureCode.ofClientMessage(sentence);
            if (family == null || !StreamingStatementFailure.isRowFault(family.state())) {
                return false;
            }
        }
        final List<Integer> positions = atFault.positions();
        final List<StreamingRow> others = new ArrayList<>(rows.size());
        int next = 0;
        for (int i = 0; i < rows.size(); i++) {
            if (next < positions.size() && positions.get(next).intValue() == i) {
                next++;
            } else {
                others.add(rows.get(i));
            }
        }
        if (!others.isEmpty()) {
            try {
                sql.load(pipe.insert(rows.get(0).shape()), others);
            } catch (final StreamingStatementFailure failed) {
                if (!failed.isRowFault()) {
                    throw failed;
                }
                return false;
            }
            result.took(others.size());
        }
        final int last = positions.size() - 1;
        for (int i = 0; i < last; i++) {
            result.rejected(atFault.sentences().get(i));
        }
        place(rows.subList(positions.get(last).intValue(), positions.get(last).intValue() + 1));
        return true;
    }

    /** Loads rows inside the transaction: together where they load, else without those at fault. */
    private void place(final List<StreamingRow> rows) {
        try {
            sql.load(pipe.insert(rows.get(0).shape()), rows);
            result.took(rows.size());
        } catch (final StreamingStatementFailure failed) {
            if (!failed.isRowFault()) {
                throw failed;
            }
            if (rows.size() == 1) {
                result.rejected(failed.getMessage());
            } else if (!leavesOut(rows, failed.rowsAtFault())) {
                halves(rows);
            }
        }
    }

    private void halves(final List<StreamingRow> rows) {
        final int middle = rows.size() / 2;
        place(rows.subList(0, middle));
        place(rows.subList(middle, rows.size()));
    }
}
