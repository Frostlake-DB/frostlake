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

package dev.frostlake.testkit;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.ExecutionResult;
import dev.frostlake.executor.commands.FailureCode;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.ResultSetColumn;
import dev.frostlake.storage.Row;
import dev.frostlake.values.VariantJsonFormat;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * Runs statements on an in-process {@link DatabaseEngine} — the path {@code BaseDatabaseTest} takes.
 * The engine reports a refusal either as an exception or as a failed result; both come back as the
 * result's message, with the code and the state a client's driver reads for it.
 */
public final class EngineBackend implements Backend {

    private final DatabaseEngine engine = new DatabaseEngine();
    /** The role the engine's session opened with, which a case may change and the next one starts with again. */
    private final String openingRole = engine.getCurrentRole();

    @Override
    public String name() {
        return "engine";
    }

    @Override
    public Set<Capability> capabilities() {
        return EnumSet.allOf(Capability.class);
    }

    @Override
    public ExecResult execute(final String sql) {
        final ExecResult out = new ExecResult();
        final ExecutionResult result;
        try {
            result = engine.execute(sql);
        } catch (final RuntimeException refused) {
            out.setErrorMessage(FailureCode.messageOf(refused));
            readFamily(FailureCode.ofClient(refused), out);
            return out;
        }
        if (!result.isSuccess()) {
            out.setErrorMessage(result.getErrorMessage() == null ? "(no message)" : result.getErrorMessage());
            readFamily(FailureCode.ofClientMessage(out.getErrorMessage()), out);
            return out;
        }
        out.setUpdateCount(result.getRowsAffected());
        final List<ResultSet> sets = result.getResultSets();
        if (sets != null && !sets.isEmpty()) {
            final ResultSet first = sets.get(0);
            final List<String> names = new ArrayList<>();
            final List<CellKind> kinds = new ArrayList<>();
            for (final ResultSetColumn column : first.getColumns()) {
                names.add(column.getName());
                kinds.add(CellKind.of(column.getDataType() == null ? null : column.getDataType().getName()));
            }
            final boolean scriptingAnswer = first.isScriptingAnswer();
            final List<List<String>> grid = new ArrayList<>();
            for (final Row row : first.getRows()) {
                final List<String> cells = new ArrayList<>();
                for (final Object value : row.getValues()) {
                    cells.add(value == null ? null : cellText(value, scriptingAnswer));
                }
                grid.add(cells);
            }
            out.setColumns(names);
            out.setKinds(kinds);
            out.setRows(grid);
        }
        return out;
    }

    /** The code and the state a client's driver reads for a refusal; none where its family is not known. */
    private static void readFamily(final FailureCode family, final ExecResult out) {
        if (family != null) {
            out.setErrorCode(String.valueOf(family.code()));
            out.setSqlState(family.state());
        }
    }

    /**
     * A cell as a client is handed it: an array or object a Snowflake Scripting RETURN answers laid out across
     * lines, as the driver and the HTTP wire carry it, and any other cell as the engine displays it.
     */
    private static String cellText(final Object value, final boolean scriptingAnswer) {
        final String laidOut = scriptingAnswer ? VariantJsonFormat.scriptingAnswerText(value) : null;
        return laidOut != null ? laidOut : String.valueOf(value);
    }

    @Override
    public void resetContext() {
        // The engine's one session serves every case: a role or the secondary roles a case took are given back first,
        // since the reset itself, and whatever the next case reads, depends on them.
        engine.execute(Backend.useRole(openingRole));
        engine.execute(NO_SECONDARY_ROLES);
        for (final String statement : RESET_CONTEXT) {
            engine.execute(statement);
        }
    }

    @Override
    public void close() {
        engine.shutdown();
    }
}
