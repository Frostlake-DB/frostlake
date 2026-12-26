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

import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.QualifiedName;
import dev.frostlake.metastore.model.Database;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Table;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

/**
 * What COPY had loaded into each table, as a snapshot kept it before the tables did: by the table's storage key, a file
 * of the table's own stage by the directory the stage had. Given to the tables, which keep both from then on.
 */
final class FormerTableLoads {

    private FormerTableLoads() {
    }

    /**
     * Gives each restored table what an older snapshot lists under its key; a newer one lists nothing here.
     *
     * @param snapshot the snapshot
     * @param catalog  the catalog, its tables restored
     */
    static void restore(final CatalogSnapshot snapshot, final Catalog catalog) {
        if (snapshot.copyLoadedFiles == null && snapshot.loadHistory == null) {
            return;
        }
        for (final Database database : catalog.getAllDatabases()) {
            for (final Schema schema : database.getAllSchemas()) {
                final List<Table> tables = new ArrayList<>(schema.getTables());
                tables.addAll(schema.getShadowedTables());
                for (final Table table : tables) {
                    restore(snapshot, QualifiedName.key(database.getName(), schema.getName(), table.getName()), table);
                }
            }
        }
    }

    private static void restore(final CatalogSnapshot snapshot, final String key, final Table table) {
        // The files of a permanent table alone were kept.
        final List<String> files = snapshot.copyLoadedFiles == null || table.isTemporary() ? null
            : snapshot.copyLoadedFiles.get(key);
        if (files != null) {
            final Pattern ownStage = Pattern.compile("^@internal/tables/"
                + Pattern.quote(key.replace('/', '_').replace('\\', '_')) + "(~[0-9a-f]{16})?/");
            for (final String file : files) {
                table.getLoads().addFiles(Collections.singletonList(ownStage.matcher(file).replaceFirst("@%/")));
            }
        }
        if (snapshot.loadHistory != null) {
            for (final LoadRecordSnapshot load : snapshot.loadHistory) {
                if (load.temporary == table.isTemporary() && key.equals(load.storageKey)) {
                    table.getLoads().addRecords(Collections.singletonList(load.toRecord()));
                }
            }
        }
    }
}
