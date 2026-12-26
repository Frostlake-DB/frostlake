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

package dev.frostlake.executor;

import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.model.Database;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Table;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The tables of a catalog by name, every session's temporary tables among them, as one reading of the catalog found
 * them (see {@link ReadOnlyBodies}), with the bodies of the policies guarding what each name stands for as they
 * are worked out. Requests share it, so the policy bodies are kept by several.
 */
final class TableReading {

    private final Map<String, List<Table>> byName = new HashMap<>();

    private final Map<String, List<String>> guarding = new ConcurrentHashMap<>();

    /**
     * Reads the tables of every schema; what is read is not changed afterwards.
     *
     * @param catalog the catalog
     */
    TableReading(final Catalog catalog) {
        for (final Database database : catalog.getAllDatabases()) {
            for (final Schema schema : database.getAllSchemas()) {
                for (final Table table : schema.allTables()) {
                    List<Table> held = byName.get(table.getName());
                    if (held == null) {
                        held = new ArrayList<>();
                        byName.put(table.getName(), held);
                    }
                    held.add(table);
                }
            }
        }
    }

    /**
     * @param name a name as the catalog keeps it
     * @return the tables of that name, in whichever schema, or null
     */
    List<Table> named(final String name) {
        return byName.get(name);
    }

    /**
     * @param name a name as the catalog keeps it
     * @return the policy bodies kept for the name, or null when none were worked out yet
     */
    List<String> guarding(final String name) {
        return guarding.get(name);
    }

    /**
     * @param name   a name as the catalog keeps it
     * @param bodies the bodies of the policies guarding the tables, views and table streams of that name
     */
    void keepGuarding(final String name, final List<String> bodies) {
        guarding.put(name, bodies);
    }
}
