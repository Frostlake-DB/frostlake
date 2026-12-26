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
import dev.frostlake.metastore.LoadRecord;
import dev.frostlake.metastore.model.Table;
import dev.frostlake.metastore.model.TableColumn;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A snapshot written when the load history was kept by table name, apart from the tables, gives it to its tables, a
 * file of a table's own stage named by that stage and no longer by the stage's directory.
 */
public class FormerTableLoadsTest {

    private static Table table(final Catalog catalog, final String name) {
        final Table table = new Table(name, new ArrayList<TableColumn>(), false);
        catalog.getDatabase("D").getSchema("PUBLIC").addTable(table);
        return table;
    }

    private static LoadRecordSnapshot load(final String storageKey, final String fileName) {
        final LoadRecordSnapshot load = LoadRecordSnapshot.of(new LoadRecord(fileName, "@st", Instant.EPOCH, "LOADED",
            2, 2, 8, 0, 1, null, null, null, null));
        load.storageKey = storageKey;
        return load;
    }

    private static String fileNames(final Table table) {
        final List<String> names = new ArrayList<>();
        for (final LoadRecord load : table.getLoads().records()) {
            names.add(load.getFileName());
        }
        return names.toString();
    }

    @Test
    public void eachTableTakesTheLoadsListedUnderItsName() {
        final Catalog catalog = new Catalog();
        catalog.createDatabase("D");
        final Table plain = table(catalog, "T");
        final Table quoted = table(catalog, "t");
        final CatalogSnapshot snapshot = new CatalogSnapshot();
        snapshot.copyLoadedFiles = new HashMap<>();
        snapshot.copyLoadedFiles.put("D.PUBLIC.T",
            Arrays.asList("@internal/tables/D.PUBLIC.T/x/a.csv|8|1", "@internal/stages/D.PUBLIC.ST/a.csv|8|1"));
        snapshot.copyLoadedFiles.put("D.PUBLIC.t",
            Collections.singletonList("@internal/tables/D.PUBLIC.t~0123456789abcdef/b.csv|8|1"));
        snapshot.loadHistory = Arrays.asList(load("D.PUBLIC.T", "a.csv"), load("D.PUBLIC.t", "b.csv"),
            load("D.PUBLIC.GONE", "c.csv"));
        FormerTableLoads.restore(snapshot, catalog);
        final List<String> files = plain.getLoads().files();
        Collections.sort(files);
        assertEquals(Arrays.asList("@%/x/a.csv|8|1", "@internal/stages/D.PUBLIC.ST/a.csv|8|1"), files);
        assertEquals(Collections.singletonList("@%/b.csv|8|1"), quoted.getLoads().files());
        assertEquals("[a.csv]", fileNames(plain));
        assertEquals("[b.csv]", fileNames(quoted));
    }
}
