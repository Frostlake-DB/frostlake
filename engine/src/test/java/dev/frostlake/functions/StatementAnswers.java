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

package dev.frostlake.functions;

import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.storage.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.function.Executable;

/**
 * How a statement answers, for the tests that hold one answer per call: a refused statement as the whole text of its
 * refusal, an answered one as the cells of its first row.
 */
public final class StatementAnswers {

    private StatementAnswers() {
    }

    /** The text {@code sql} is refused with; the test fails when the statement is answered. */
    public static String refusalOf(final DatabaseEngine engine, final String sql) {
        return assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                engine.executeQuery(sql);
            }
        }, sql).getMessage();
    }

    /** The text a driver's statement is refused with; the test fails when the statement is answered. */
    public static String refusalOf(final Statement statement, final String sql) {
        return assertThrows(SQLException.class, new Executable() {
            @Override
            public void execute() throws SQLException {
                statement.executeQuery(sql);
            }
        }, sql).getMessage();
    }

    /** The cells of the first row {@code sql} answers, each as text, a NULL as {@code null}. */
    public static List<String> firstRowOf(final DatabaseEngine engine, final String sql) {
        final ResultSet rs = engine.executeQuery(sql);
        final List<String> cells = new ArrayList<>();
        for (int i = 0; i < rs.getColumns().size(); i++) {
            cells.add(String.valueOf(rs.getRows().get(0).getValue(i)));
        }
        return cells;
    }
}
