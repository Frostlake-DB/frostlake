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


package dev.frostlake.replication;

import dev.frostlake.metastore.QualifiedName;
import dev.frostlake.persistence.CopiedTable;
import dev.frostlake.persistence.DatabaseCopy;
import dev.frostlake.persistence.ReplicaRefreshOutcome;
import dev.frostlake.storage.TableStorage;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A copy handed over inside one process gives the secondary database the primary's own row objects, however many
 * there are; a copy written to a stream and read back gives it rows of its own that read the same.
 */
public class DatabaseCopyRowsTest {

    private static final int ROWS = 60000;
    private static final String EVERY_TYPE = "SELECT n, f, s, b, d, t, ts, v, a, o, bin FROM %s.public.typed ORDER BY n";

    private ReplicaTestAccount primary;
    private ReplicaTestAccount secondary;

    private void start(final boolean parallelWrites) {
        primary = ReplicaTestAccount.open("PRIM", parallelWrites);
        secondary = ReplicaTestAccount.open("SEC", parallelWrites);
        primary.run("CREATE DATABASE src", "USE SCHEMA src.public",
            "CREATE TABLE big (id INT, payload VARCHAR)",
            "INSERT INTO big SELECT SEQ4(), RPAD('x', 200, 'y') FROM TABLE(GENERATOR(ROWCOUNT => " + ROWS + "))",
            "CREATE TABLE typed (n NUMBER(10,2), f FLOAT, s VARCHAR, b BOOLEAN, d DATE, t TIME, ts TIMESTAMP_NTZ,"
                + " v VARIANT, a ARRAY, o OBJECT, bin BINARY)",
            "INSERT INTO typed SELECT 1.25, 2.5, 'text', TRUE, '2024-02-29'::DATE, '12:34:56'::TIME,"
                + " '2024-02-29 01:02:03'::TIMESTAMP_NTZ, PARSE_JSON('{\"k\": [1, {\"n\": null}]}'),"
                + " ARRAY_CONSTRUCT(1, 'two'), OBJECT_CONSTRUCT('k', 1), TO_BINARY('CAFE', 'HEX')",
            "INSERT INTO typed (n) VALUES (NULL)",
            "CREATE SEQUENCE seq START = 7", "SELECT seq.NEXTVAL");
        secondary.replicate("rep", primary, "src");
    }

    @AfterEach
    public void stop() {
        if (primary != null) {
            primary.close();
        }
        if (secondary != null) {
            secondary.close();
        }
    }

    private static TableStorage storage(final ReplicaTestAccount account, final String database, final String table) {
        return account.engine().getStorageEngine().getSharedTableStorage(QualifiedName.key(database, "PUBLIC", table));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aCopyHandedOverInOneProcessSharesEveryRowObjectWithThePrimary(final boolean parallelWrites) {
        start(parallelWrites);
        final ReplicaRefreshOutcome outcome = secondary.refresh("REP", primary, "SRC");
        assertEquals(ROWS + 2L, outcome.rowsShared());
        assertEquals(0L, outcome.rowsCopied());
        final TableStorage source = storage(primary, "SRC", "BIG");
        final TableStorage replica = storage(secondary, "REP", "BIG");
        assertEquals(ROWS, replica.getRowCount());
        for (int i = 0; i < ROWS; i += 997) {
            assertSame(source.getRow(i), replica.getRow(i));
            assertEquals(source.getRowId(i), replica.getRowId(i));
        }
        // A write on the primary replaces the row there and leaves the secondary's row as it was.
        primary.run("UPDATE big SET payload = 'changed' WHERE id = 0");
        assertEquals("1", primary.say("SELECT COUNT(*) FROM src.public.big WHERE payload = 'changed'"));
        assertEquals("0", secondary.say("SELECT COUNT(*) FROM rep.public.big WHERE payload = 'changed'"));
        assertEquals(String.valueOf(ROWS), secondary.say("SELECT COUNT(*) FROM rep.public.big"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aCopyReadFromAStreamHoldsRowsOfItsOwnThatReadTheSame(final boolean parallelWrites)
            throws IOException {
        start(parallelWrites);
        final DatabaseCopy taken = primary.engine().copyOfDatabase("SRC");
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        taken.writeTo(bytes);
        final DatabaseCopy read = DatabaseCopy.readFrom(new ByteArrayInputStream(bytes.toByteArray()));
        assertEquals(taken.sourceOrganization(), read.sourceOrganization());
        assertEquals("PRIM", read.sourceAccount());
        assertEquals("SRC", read.sourceDatabase());
        assertEquals(taken.sourceRun(), read.sourceRun());
        assertEquals(taken.takenAt(), read.takenAt());
        assertEquals(taken.schemaNames(), read.schemaNames());
        assertEquals(ROWS + 2L, read.rowCount());
        final CopiedTable big = read.table("PUBLIC", "BIG");
        assertFalse(big.isShared());
        assertTrue(taken.table("PUBLIC", "BIG").isShared());
        assertEquals(taken.table("PUBLIC", "BIG").writeMark(), big.writeMark());
        final ReplicaRefreshOutcome outcome = secondary.engine().refreshReplica("REP", read);
        assertEquals(0L, outcome.rowsShared());
        assertEquals(ROWS + 2L, outcome.rowsCopied());
        assertNotSame(storage(primary, "SRC", "BIG").getRow(5), storage(secondary, "REP", "BIG").getRow(5));
        assertEquals(storage(primary, "SRC", "BIG").getRowId(5), storage(secondary, "REP", "BIG").getRowId(5));
        assertEquals(primary.say("SELECT COUNT(*), SUM(id), MIN(payload), MAX(payload) FROM src.public.big"),
            secondary.say("SELECT COUNT(*), SUM(id), MIN(payload), MAX(payload) FROM rep.public.big"));
        assertEquals(primary.say(String.format(EVERY_TYPE, "src")), secondary.say(String.format(EVERY_TYPE, "rep")));
        assertEquals("SEQ|REP|PUBLIC|8|1", secondary.say("SHOW SEQUENCES IN SCHEMA rep.public").substring(0, 18));
        // The copy taken in the process reads the same once it is applied in the stream's place.
        secondary.engine().applyReplica("REP", taken);
        assertEquals(primary.say(String.format(EVERY_TYPE, "src")), secondary.say(String.format(EVERY_TYPE, "rep")));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void oneCopyFillsTwoSecondaryDatabases(final boolean parallelWrites) {
        start(parallelWrites);
        secondary.replicate("rep2", primary, "src");
        final DatabaseCopy copy = primary.engine().copyOfDatabase("SRC");
        secondary.engine().applyReplica("REP", copy);
        secondary.engine().applyReplica("REP2", copy);
        assertEquals(String.valueOf(ROWS), secondary.say("SELECT COUNT(*) FROM rep.public.big"));
        assertEquals(String.valueOf(ROWS), secondary.say("SELECT COUNT(*) FROM rep2.public.big"));
        assertSame(storage(secondary, "REP", "BIG").getRow(1), storage(secondary, "REP2", "BIG").getRow(1));
    }
}
