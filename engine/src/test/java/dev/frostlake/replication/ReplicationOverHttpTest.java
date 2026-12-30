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

import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.DatabaseHttpServer;
import dev.frostlake.http.SessionContext;
import dev.frostlake.storage.Row;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.ObjectOutputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A secondary database refreshed from an account that is a server at a URL. Neither account registers in the
 * process, so each finds the other by its configuration only. What the server refuses is refused in its own words,
 * and an answer that does not come, breaks off or holds what a copy does not hold leaves the secondary as it was.
 */
public class ReplicationOverHttpTest {

    private static final String PASSWORD = "Right-Passw0rd-123";
    private static final String DONE = "Statement executed successfully.";

    private DatabaseHttpServer server;
    private HttpServer fake;
    private ExecutorService fakeThreads;
    private ReplicaTestAccount secondary;

    @AfterEach
    public void tearDown() {
        if (secondary != null) {
            secondary.close();
        }
        if (server != null) {
            server.stop();
        }
        if (fake != null) {
            fake.stop(0);
            fakeThreads.shutdownNow();
        }
    }

    /** Starts the primary's account as a server, and runs statements on it. */
    private void serve(final boolean parallelWrites, final String authentication, final String... statements)
            throws IOException {
        final EngineConfig config = ReplicationAccounts.config(ReplicaTestAccount.ORGANIZATION, "PRIM", "LOCPRIM");
        config.setProperty(EngineConfig.PROP_HTTP_PORT, "0");
        config.setProperty(EngineConfig.PROP_HTTP_AUTHENTICATION, authentication);
        config.setProperty(EngineConfig.PROP_REPLICATION_REGISTER, "false");
        config.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        server = new DatabaseHttpServer(config);
        server.start();
        onPrimary(statements);
    }

    private void onPrimary(final String... statements) {
        final SessionContext session = server.getEngine().getOrCreateSession("setup");
        for (final String sql : statements) {
            server.getEngine().executeQuery(sql, session);
        }
    }

    private String url() {
        return "http://localhost:" + server.getPort();
    }

    /** Starts the secondary's account, which knows the primary's by a URL and signs in as a user, or as nobody. */
    private void ask(final boolean parallelWrites, final String url, final String user, final String password) {
        if (secondary != null) {
            secondary.close();
        }
        final Properties settings = new Properties();
        final String peer = EngineConfig.PROP_REPLICATION_PEER_PREFIX + ReplicaTestAccount.ORGANIZATION + ".PRIM";
        settings.setProperty(peer, url);
        if (user != null) {
            settings.setProperty(peer + ".user", user);
            settings.setProperty(peer + ".password", password);
        }
        settings.setProperty(EngineConfig.PROP_REPLICATION_REGISTER, "false");
        settings.setProperty(EngineConfig.PROP_REPLICATION_COPY_WAIT_MILLIS, "2000");
        secondary = ReplicaTestAccount.open("SEC", parallelWrites, settings);
    }

    private static final String ENABLE = "ALTER DATABASE sales ENABLE REPLICATION TO ACCOUNTS "
        + ReplicaTestAccount.ORGANIZATION + ".SEC";
    private static final String REPLICA = "CREATE DATABASE sales_r AS REPLICA OF "
        + ReplicaTestAccount.ORGANIZATION + ".PRIM.sales";
    private static final String REFRESH = "ALTER DATABASE sales_r REFRESH";

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void everyKindOfValueArrives(final boolean parallelWrites) throws IOException {
        serve(parallelWrites, "none", "CREATE DATABASE sales", "USE SCHEMA sales.public",
            "CREATE TABLE numbers (id INT PRIMARY KEY, n NUMBER(12, 2) DEFAULT 1.5, w NUMBER(38, 0), f FLOAT, "
                + "d DECFLOAT)",
            "INSERT INTO numbers SELECT 1, 12.34, 99999999999999999999999999999999999999, 0.1::FLOAT, 1.25::DECFLOAT",
            "INSERT INTO numbers VALUES (2, NULL, NULL, NULL, NULL)",
            "CREATE TABLE texts (id INT, v VARCHAR, b BINARY, u UUID, t BOOLEAN)",
            "INSERT INTO texts SELECT 1, 'a \u017c\u00f3\u0142w', TO_BINARY('00FF', 'HEX'), "
                + "'6ba7b810-9dad-11d1-80b4-00c04fd430c8'::UUID, TRUE",
            "CREATE TABLE times (id INT, d DATE, t TIME, n TIMESTAMP_NTZ, l TIMESTAMP_LTZ, z TIMESTAMP_TZ, "
                + "m INTERVAL YEAR TO MONTH, s INTERVAL DAY TO SECOND)",
            "INSERT INTO times SELECT 1, '2024-02-29'::DATE, '12:34:56.789123456'::TIME, "
                + "'2024-02-29 01:02:03.123456789'::TIMESTAMP_NTZ, '2024-07-01 10:00:00 +00:00'::TIMESTAMP_LTZ, "
                + "'2024-07-01 10:00:00 +05:30'::TIMESTAMP_TZ, INTERVAL '1-2' YEAR TO MONTH, "
                + "INTERVAL '3 04:05:06.7' DAY TO SECOND",
            "CREATE TABLE documents (id INT, v VARIANT, o OBJECT, a ARRAY)",
            "INSERT INTO documents SELECT 1, PARSE_JSON('{\"a\": [1, 2.50, null, \"x\"], \"b\": {\"c\": true}}'), "
                + "OBJECT_CONSTRUCT('k', 1, 'd', '2024-01-02'::DATE), ARRAY_CONSTRUCT(1, 'two', 3.5, NULL)",
            "INSERT INTO documents SELECT 2, TO_VARIANT('2024-01-02'::DATE), NULL, ARRAY_CONSTRUCT()",
            "CREATE TABLE shaped (id INT, a ARRAY(NUMBER(10, 0)), o OBJECT(x INT, y VARCHAR), m MAP(VARCHAR, INT), "
                + "f VECTOR(FLOAT, 3))",
            "INSERT INTO shaped SELECT 1, [1, 2]::ARRAY(NUMBER(10, 0)), {'x': 1, 'y': 'z'}::OBJECT(x INT, y VARCHAR), "
                + "{'k': 5}::MAP(VARCHAR, INT), [1.5, -2, 0]::VECTOR(FLOAT, 3)",
            "CREATE TABLE many (i INT, v VARCHAR)",
            "INSERT INTO many SELECT SEQ4(), 'row ' || SEQ4() FROM TABLE(GENERATOR(ROWCOUNT => 5000))",
            "CREATE VIEW small AS SELECT i FROM many WHERE i < 3",
            "CREATE MATERIALIZED VIEW summed AS SELECT COUNT(*) AS c FROM many",
            "CREATE STREAM changes ON TABLE numbers", "INSERT INTO numbers (id) VALUES (3)",
            "CREATE DYNAMIC TABLE fresh TARGET_LAG = '1 hour' WAREHOUSE = compute_wh AS SELECT COUNT(*) AS c FROM many",
            "CREATE SEQUENCE counter START = 10", "CREATE TAG kind ALLOWED_VALUES 'a', 'b'",
            "ALTER TABLE texts SET TAG kind = 'a'",
            "CREATE MASKING POLICY hidden AS (v VARCHAR) RETURNS VARCHAR -> v",
            "ALTER TABLE many MODIFY COLUMN v SET MASKING POLICY hidden",
            "CREATE FILE FORMAT bars TYPE = CSV FIELD_DELIMITER = '|'",
            "CREATE FUNCTION twice(x INT) RETURNS INT AS 'x * 2'",
            "CREATE PROCEDURE one() RETURNS INT LANGUAGE SQL AS 'BEGIN RETURN 1; END'",
            "CREATE TASK hourly SCHEDULE = '60 MINUTE' AS SELECT 1", ENABLE);
        ask(parallelWrites, url(), null, null);
        assertEquals("Database SALES_R successfully created.", secondary.say(REPLICA));
        assertEquals(DONE, secondary.say(REFRESH));
        final SessionContext there = server.getEngine().getOrCreateSession("setup");
        for (final String table : new String[] {"numbers", "texts", "times", "documents", "shaped", "many", "small",
            "summed", "fresh"}) {
            final List<List<Object>> sent = new ArrayList<>();
            final List<List<Object>> held = new ArrayList<>();
            for (final Row row : server.getEngine().executeQuery(
                    "SELECT * FROM sales.public." + table + " ORDER BY 1", there).getRows()) {
                sent.add(row.getValues());
            }
            for (final Row row : secondary.engine().executeQuery(
                    "SELECT * FROM sales_r.public." + table + " ORDER BY 1").getRows()) {
                held.add(row.getValues());
            }
            assertFalse(sent.isEmpty(), table);
            assertEquals(sent.toString(), held.toString(), table);
        }
        assertEquals("3", secondary.say("SELECT id FROM sales_r.public.changes"));
        assertEquals("14|1", secondary.say("SELECT sales_r.public.twice(7), 1"));
        assertTrue(secondary.say("INSERT INTO sales_r.public.many VALUES (1, 'x')")
            .contains("Database 'SALES_R' is read-only"));

        onPrimary("DROP VIEW sales.public.small", "DELETE FROM sales.public.many WHERE i > 0");
        assertEquals("5000", secondary.say("SELECT COUNT(*) FROM sales_r.public.many"));
        assertEquals(DONE, secondary.say(REFRESH));
        assertEquals("1", secondary.say("SELECT COUNT(*) FROM sales_r.public.many"));
        assertEquals("", secondary.say("SHOW VIEWS LIKE 'SMALL' IN SCHEMA sales_r.public"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aStreamOverATableSentAgainFindsTheRowsThatChangedAlone(final boolean parallelWrites)
            throws IOException {
        serve(parallelWrites, "none", "CREATE DATABASE sales", "USE SCHEMA sales.public",
            "CREATE TABLE t (id INT, f FLOAT, d DECFLOAT, b BINARY, u UUID, z TIMESTAMP_TZ, v VARIANT, o OBJECT, "
                + "a ARRAY, s ARRAY(NUMBER(10, 0)), e VECTOR(FLOAT, 3), m INTERVAL YEAR TO MONTH)",
            "INSERT INTO t SELECT SEQ4(), 0.1::FLOAT, 1.25::DECFLOAT, TO_BINARY('00FF', 'HEX'), "
                + "'6ba7b810-9dad-11d1-80b4-00c04fd430c8'::UUID, '2024-07-01 10:00:00 +05:30'::TIMESTAMP_TZ, "
                + "PARSE_JSON('{\"a\": [1, 2.50, null]}'), OBJECT_CONSTRUCT('d', '2024-01-02'::DATE), "
                + "ARRAY_CONSTRUCT(1, 'two', NULL), [1, 2]::ARRAY(NUMBER(10, 0)), [1.5, -2, 0]::VECTOR(FLOAT, 3), "
                + "INTERVAL '1-2' YEAR TO MONTH FROM TABLE(GENERATOR(ROWCOUNT => 5))", ENABLE);
        ask(parallelWrites, url(), null, null);
        secondary.run(REPLICA, REFRESH, "CREATE DATABASE loc", "CREATE VIEW loc.public.w AS SELECT * FROM"
            + " sales_r.public.t", "CREATE STREAM loc.public.st ON VIEW loc.public.w");
        onPrimary("UPDATE sales.public.t SET f = 0.2 WHERE id = 1", "INSERT INTO sales.public.t (id) VALUES (9)");
        assertEquals(DONE, secondary.say(REFRESH));
        assertEquals("1|0.1|DELETE ;; 1|0.2|INSERT ;; 9|null|INSERT",
            secondary.say("SELECT id, f, METADATA$ACTION FROM loc.public.st ORDER BY id, METADATA$ACTION"));
    }

    private void assertSent(final long sent, final long kept) {
        assertEquals(DONE, secondary.say(REFRESH));
        assertEquals(sent + " sent, " + kept + " kept", secondary.refreshed("SALES_R").rowsCopied() + " sent, "
            + secondary.refreshed("SALES_R").rowsShared() + " kept");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void aRefreshIsSentTheTablesThatChanged(final boolean parallelWrites) throws IOException {
        serve(parallelWrites, "none", "CREATE DATABASE sales", "CREATE TABLE sales.public.a AS SELECT SEQ4() AS i"
            + " FROM TABLE(GENERATOR(ROWCOUNT => 1000))", "CREATE TABLE sales.public.b AS SELECT 1 AS i", ENABLE);
        ask(parallelWrites, url(), null, null);
        secondary.run(REPLICA);
        assertSent(1001, 0);
        // Nothing changed: the content in place stays, tables and all.
        final Object standing = secondary.engine().getStorageEngine().getSharedTableStorage("SALES_R.PUBLIC.A");
        assertSent(0, 0);
        assertSame(standing, secondary.engine().getStorageEngine().getSharedTableStorage("SALES_R.PUBLIC.A"));

        onPrimary("INSERT INTO sales.public.b VALUES (2)");
        assertSent(2, 1000);
        assertEquals("1 ;; 2", secondary.say("SELECT i FROM sales_r.public.b ORDER BY 1"));
        // An object that holds no rows, and a table's name, move no rows.
        onPrimary("CREATE VIEW sales.public.v AS SELECT 7 AS s", "ALTER TABLE sales.public.a RENAME TO sales.public.c");
        assertSent(0, 1002);
        assertEquals("7", secondary.say("SELECT s FROM sales_r.public.v"));
        assertEquals("1000", secondary.say("SELECT COUNT(*) FROM sales_r.public.c"));
        onPrimary("ALTER TABLE sales.public.b SWAP WITH sales.public.c");
        assertSent(0, 1002);
        assertEquals("1000|2", secondary.say("SELECT (SELECT COUNT(*) FROM sales_r.public.b),"
            + " (SELECT COUNT(*) FROM sales_r.public.c)"));

        // What a refresh brings belongs to the database's owner, so a new owner's is applied.
        secondary.run("CREATE ROLE keeper", "GRANT OWNERSHIP ON DATABASE sales_r TO ROLE keeper COPY CURRENT GRANTS",
            "GRANT ROLE keeper TO ROLE accountadmin", "USE ROLE accountadmin");
        assertSent(0, 1002);
        assertEquals("KEEPER", secondary.say("SELECT table_owner FROM sales_r.information_schema.tables"
            + " WHERE table_name = 'B'"));
        // One made anew by the name holds nothing yet.
        secondary.run("DROP DATABASE sales_r", REPLICA);
        assertSent(1002, 0);
    }

    @Test
    public void marksOfAnotherRunOfThePrimaryAreNotTaken() throws IOException {
        serve(false, "none", "CREATE DATABASE sales", "CREATE TABLE sales.public.t AS SELECT 1 AS i", ENABLE);
        final int port = server.getPort();
        ask(false, url(), null, null);
        secondary.run(REPLICA);
        assertSent(1, 0);
        server.stop();
        final EngineConfig config = ReplicationAccounts.config(ReplicaTestAccount.ORGANIZATION, "PRIM", "LOCPRIM");
        config.setProperty(EngineConfig.PROP_HTTP_PORT, String.valueOf(port));
        config.setProperty(EngineConfig.PROP_REPLICATION_REGISTER, "false");
        server = new DatabaseHttpServer(config);
        server.start();
        onPrimary("CREATE DATABASE sales", "CREATE TABLE sales.public.t AS SELECT 2 AS i", ENABLE);
        assertSent(1, 0);
        assertEquals("2", secondary.say("SELECT i FROM sales_r.public.t"));
    }

    @Test
    public void whatTheAccountRefusesIsRefusedInItsWords() throws IOException {
        serve(false, "none", "CREATE DATABASE sales", "CREATE DATABASE private");
        ask(false, url(), null, null);
        assertEquals("REFUSED Primary database 'REPORG.PRIM.NONE' does not exist or not authorized.",
            secondary.say("CREATE DATABASE r AS REPLICA OF reporg.prim.none"));
        assertEquals("REFUSED Replication of database 'REPORG.PRIM.SALES' is not enabled to account 'REPORG.SEC'.",
            secondary.say(REPLICA));
        assertEquals("", secondary.say("SHOW DATABASES LIKE 'SALES_R'"));
        onPrimary(ENABLE, "CREATE TABLE sales.public.t AS SELECT 1 AS i");
        secondary.run(REPLICA, REFRESH);
        onPrimary("ALTER DATABASE sales DISABLE REPLICATION");
        assertEquals("REFUSED Replication of database 'REPORG.PRIM.SALES' is not enabled to account 'REPORG.SEC'.",
            secondary.say(REFRESH));
        assertEquals("1", secondary.say("SELECT i FROM sales_r.public.t"));
    }

    @Test
    public void aServerThatIsAnotherAccountIsNotTakenForTheOneNamed() throws IOException {
        serve(false, "none", "CREATE DATABASE sales", ENABLE);
        final Properties settings = new Properties();
        settings.setProperty(EngineConfig.PROP_REPLICATION_PEER_PREFIX + "REPORG.OTHER", url() + "/");
        settings.setProperty(EngineConfig.PROP_REPLICATION_REGISTER, "false");
        secondary = ReplicaTestAccount.open("SEC", false, settings);
        assertEquals("REFUSED The server is account 'REPORG.PRIM', not 'REPORG.OTHER'.",
            secondary.say("CREATE DATABASE sales_r AS REPLICA OF reporg.other.sales"));
    }

    @Test
    public void aServerThatAsksForASignInAnswersItsAdministratorsOnly() throws IOException {
        serve(false, "password", "CREATE DATABASE sales", ENABLE, "CREATE TABLE sales.public.t AS SELECT 1 AS i",
            "CREATE USER repl PASSWORD = '" + PASSWORD + "'", "GRANT ROLE ACCOUNTADMIN TO USER repl",
            "CREATE USER reader PASSWORD = '" + PASSWORD + "'", "GRANT ROLE SYSADMIN TO USER reader");
        final String unreached = "REFUSED Account 'REPORG.PRIM' could not be asked at " + url() + ": ";
        ask(false, url(), null, null);
        assertEquals(unreached + "it refused the sign-in, and no user is configured for it", secondary.say(REPLICA));
        ask(false, url(), "repl", "wrong");
        assertEquals(unreached + "it refused the sign-in of user 'repl'", secondary.say(REPLICA));
        ask(false, url(), "reader", PASSWORD);
        assertEquals(unreached + "it answered with status 403: The user is not granted the role ACCOUNTADMIN,"
            + " which replication asks for.",
            secondary.say(REPLICA));
        ask(false, url(), "repl", PASSWORD);
        secondary.run(REPLICA, REFRESH);
        assertEquals("1", secondary.say("SELECT i FROM sales_r.public.t"));
        assertEquals(1, server.getEngine().getActiveSessionCount(), "a request leaves no session behind");
    }

    @Test
    public void anAccountThatIsNotThereRefusesTheStatement() throws IOException {
        final int free;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            free = socket.getLocalPort();
        }
        ask(false, "http://localhost:" + free, null, null);
        assertTrue(secondary.say(REPLICA).startsWith("REFUSED Account 'REPORG.PRIM' could not be asked at"
            + " http://localhost:" + free + ": Connection refused"), secondary.say(REPLICA));
        ask(false, "file:///tmp/", null, null);
        assertEquals("REFUSED Account 'REPORG.PRIM' could not be asked at file:///tmp/: it is no http or https URL",
            secondary.say(REPLICA));
    }

    /** A server that takes every check and answers a copy as a handler does. */
    private String fake(final HttpHandler copy) throws IOException {
        fake = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        fakeThreads = Executors.newCachedThreadPool();
        fake.setExecutor(fakeThreads);
        fake.createContext(ReplicationProtocol.CHECK, new HttpHandler() {
            @Override
            public void handle(final HttpExchange exchange) throws IOException {
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(200, 2);
                exchange.getResponseBody().write(new byte[] {'{', '}'});
                exchange.close();
            }
        });
        fake.createContext(ReplicationProtocol.COPY, copy);
        fake.start();
        return "http://localhost:" + fake.getAddress().getPort();
    }

    /** The bytes a copy of a database of one table is sent as. */
    private static byte[] copy() throws IOException {
        final ReplicaTestAccount account = ReplicaTestAccount.open("COPIED", false);
        try {
            account.run("CREATE DATABASE sales", "CREATE TABLE sales.public.t AS SELECT SEQ4() AS i"
                + " FROM TABLE(GENERATOR(ROWCOUNT => 3000))");
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            account.engine().copyOfDatabase("SALES").writeTo(out);
            return out.toByteArray();
        } finally {
            account.close();
        }
    }

    /** Answers a request for a copy with the first bytes of it, whole the first time. */
    private static HttpHandler sending(final byte[] whole, final byte[] then) {
        return new HttpHandler() {
            private boolean sent;

            @Override
            public synchronized void handle(final HttpExchange exchange) throws IOException {
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write(sent ? then : whole);
                exchange.close();
                sent = true;
            }
        };
    }

    @Test
    public void anAnswerThatBreaksOffLeavesTheSecondaryAsItWas() throws IOException {
        final byte[] copy = copy();
        for (final int length : new int[] {0, 3, 40, copy.length / 2, copy.length - 100}) {
            ask(false, fake(sending(copy, Arrays.copyOf(copy, length))), null, null);
            secondary.run(REPLICA, REFRESH);
            final String refused = secondary.say(REFRESH);
            assertTrue(refused.startsWith("REFUSED Account 'REPORG.PRIM' could not be asked at"), length + refused);
            assertEquals("3000", secondary.say("SELECT COUNT(*) FROM sales_r.public.t"));
            fake.stop(0);
            fakeThreads.shutdownNow();
        }
    }

    /** A copy's length says nothing: one that ends anywhere in the buffers it is read through is whole. */
    @Test
    public void aCopyOfAnyLengthIsTaken() throws IOException {
        serve(false, "none", "CREATE DATABASE sales", "CREATE TABLE sales.public.t (v VARCHAR)", ENABLE);
        final int buffer = 8192;
        ask(false, url(), null, null);
        secondary.run(REPLICA);
        onPrimary("INSERT INTO sales.public.t VALUES ('')");
        final ByteArrayOutputStream small = new ByteArrayOutputStream();
        server.getEngine().getEngine().copyOfDatabase("SALES").writeTo(small, Collections.<Long>emptySet());
        final int upTo = buffer - small.size() % buffer;
        for (int length = Math.max(1, upTo - 12); length < upTo + 12; length++) {
            onPrimary("INSERT OVERWRITE INTO sales.public.t SELECT REPEAT('x', " + length + ")");
            assertEquals(DONE, secondary.say(REFRESH), "a text of " + length);
            assertEquals(String.valueOf(length), secondary.say("SELECT LENGTH(v) FROM sales_r.public.t"));
        }
    }

    @Test
    public void anAnswerThatHoldsAnotherClassIsRefusedBeforeItIsMade() throws IOException {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        final DataOutputStream out = new DataOutputStream(bytes);
        out.writeInt(0x464C4443);
        out.writeInt(1);
        for (final String text : new String[] {"REPORG", "PRIM", "SALES", "run"}) {
            out.writeUTF(text);
        }
        out.writeLong(1);
        out.writeLong(1);
        out.writeInt(0);
        out.writeInt(0);
        final ObjectOutputStream objects = new ObjectOutputStream(out);
        objects.writeObject(new URL("http://localhost/"));
        objects.flush();
        ask(false, fake(sending(copy(), bytes.toByteArray())), null, null);
        secondary.run(REPLICA, REFRESH);
        final String refused = secondary.say(REFRESH);
        assertTrue(refused.contains("filter status: REJECTED"), refused);
        assertEquals("3000", secondary.say("SELECT COUNT(*) FROM sales_r.public.t"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void otherSessionsRunWhileACopyIsWaitedFor(final boolean parallelWrites) throws Exception {
        final byte[] copy = copy();
        final CountDownLatch asked = new CountDownLatch(1);
        final CountDownLatch answer = new CountDownLatch(1);
        ask(parallelWrites, fake(new HttpHandler() {
            @Override
            public void handle(final HttpExchange exchange) throws IOException {
                exchange.getRequestBody().readAllBytes();
                asked.countDown();
                try {
                    answer.await(60, TimeUnit.SECONDS);
                } catch (final InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                }
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write(copy);
                exchange.close();
            }
        }), null, null);
        secondary.run(REPLICA, "CREATE DATABASE own", "CREATE TABLE own.public.t (i INT)");
        final SessionContext refreshing = secondary.newSession();
        final String[] answered = new String[1];
        final Thread refresh = new Thread(new Runnable() {
            @Override
            public void run() {
                answered[0] = secondary.say(refreshing, REFRESH);
            }
        });
        refresh.start();
        assertTrue(asked.await(60, TimeUnit.SECONDS));
        secondary.run("INSERT INTO own.public.t VALUES (1)", "CREATE TABLE own.public.u (i INT)");
        assertEquals("1", secondary.say("SELECT i FROM own.public.t"));
        answer.countDown();
        refresh.join(60_000);
        assertEquals(DONE, answered[0]);
        assertEquals("3000", secondary.say("SELECT COUNT(*) FROM sales_r.public.t"));
    }

    @Test
    public void aServerThatStaysSilentIsWaitedForNoLongerThanConfigured() throws IOException {
        ask(false, fake(new HttpHandler() {
            @Override
            public void handle(final HttpExchange exchange) throws IOException {
                exchange.getRequestBody().readAllBytes();
                try {
                    Thread.sleep(60_000);
                } catch (final InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                }
                exchange.close();
            }
        }), null, null);
        secondary.run(REPLICA);
        assertTrue(secondary.say(REFRESH).endsWith(": Read timed out"));
    }

    @Test
    public void aStatementTimeoutEndsACopyOnItsWay() throws IOException {
        ask(false, fake(new HttpHandler() {
            @Override
            public void handle(final HttpExchange exchange) throws IOException {
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(200, 0);
                final OutputStream out = exchange.getResponseBody();
                final byte[] copy = copy();
                try {
                    for (final byte one : copy) {
                        out.write(one);
                        out.flush();
                        Thread.sleep(20);
                    }
                } catch (final InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                }
                exchange.close();
            }
        }), null, null);
        secondary.run(REPLICA, "ALTER SESSION SET STATEMENT_TIMEOUT_IN_SECONDS = 1");
        assertTrue(secondary.say(REFRESH).contains("Statement reached its statement or warehouse timeout of 1"
            + " second(s) and was canceled."), secondary.say(REFRESH));
    }
}
