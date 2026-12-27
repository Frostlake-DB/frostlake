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

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.http.SessionContext;
import dev.frostlake.persistence.ReplicaRefreshOutcome;
import dev.frostlake.storage.ResultSet;

import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * One account of a replication test: an engine with an identity of its own, served through sessions under the
 * engine's locks, as a server's clients reach it.
 */
final class ReplicaTestAccount {

    /** The organization every test account is in. */
    static final String ORGANIZATION = "REPORG";

    private final String name;
    private final ConcurrentDatabaseEngine concurrent;
    private final SessionContext session;

    private ReplicaTestAccount(final String name, final ConcurrentDatabaseEngine concurrent) {
        this.name = name;
        this.concurrent = concurrent;
        this.session = concurrent.createSession();
    }

    /**
     * Starts an account.
     *
     * @param account        its name
     * @param parallelWrites whether its sessions apply their changes beside each other
     * @return the account
     */
    static ReplicaTestAccount open(final String account, final boolean parallelWrites) {
        return open(account, parallelWrites, new Properties());
    }

    /**
     * Starts an account with settings of its own.
     *
     * @param account        its name
     * @param parallelWrites whether its sessions apply their changes beside each other
     * @param settings       more settings
     * @return the account
     */
    static ReplicaTestAccount open(final String account, final boolean parallelWrites, final Properties settings) {
        final Properties properties = new Properties();
        for (final String key : settings.stringPropertyNames()) {
            properties.setProperty(key, settings.getProperty(key));
        }
        properties.setProperty(EngineConfig.PROP_ORGANIZATION_NAME, ORGANIZATION);
        properties.setProperty(EngineConfig.PROP_ACCOUNT_NAME, account);
        properties.setProperty(EngineConfig.PROP_ACCOUNT_ID, "LOC" + account);
        properties.setProperty(EngineConfig.PROP_CONCURRENCY_PARALLEL_WRITES, String.valueOf(parallelWrites));
        return new ReplicaTestAccount(account, new ConcurrentDatabaseEngine(new EngineConfig(properties)));
    }

    /** The account's engine. */
    DatabaseEngine engine() {
        return concurrent.getEngine();
    }

    /** Another session of the account. */
    SessionContext newSession() {
        return concurrent.createSession();
    }

    /** A statement's rows in the account's first session, as {@code a|b ;; c|d}, or {@code REFUSED} and the refusal. */
    String say(final String sql) {
        return say(session, sql);
    }

    /** A statement's rows in a session, as {@code a|b ;; c|d}, or {@code REFUSED} and the refusal. */
    String say(final SessionContext in, final String sql) {
        try {
            final ResultSet rows = concurrent.executeQuery(sql, in);
            final StringBuilder out = new StringBuilder();
            while (rows.next()) {
                out.append(out.length() == 0 ? "" : " ;; ");
                for (int i = 0; i < rows.getColumnCount(); i++) {
                    out.append(i == 0 ? "" : "|").append(rows.getValue(i));
                }
            }
            return out.toString();
        } catch (final RuntimeException refused) {
            return "REFUSED " + refused.getMessage();
        }
    }

    /** Runs statements that must not be refused. */
    void run(final String... statements) {
        for (final String statement : statements) {
            final String answered = say(statement);
            if (answered.startsWith("REFUSED")) {
                throw new AssertionError(statement + " -> " + answered);
            }
        }
    }

    /**
     * Asserts a statement's answer where only the documentation tells what the account answers: a rule to measure.
     *
     * @param expected the answer the engine gives
     * @param sql      the statement
     */
    void assertEngineAnswer(final String expected, final String sql) {
        assertEquals(expected, say(sql), sql);
    }

    /**
     * Asserts a statement's answer as {@link #assertEngineAnswer} does, once what every run draws anew is masked: an
     * instant reads {@code <TIME>} and a generated identity {@code <ID>}.
     *
     * @param expected the masked answer the engine gives
     * @param sql      the statement
     */
    void assertEngineListing(final String expected, final String sql) {
        assertEquals(expected, say(sql)
            .replaceAll("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}(:\\d{2}(\\.\\d+)?)?Z", "<TIME>")
            .replaceAll("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", "<ID>"), sql);
    }

    /**
     * Makes a secondary database in this account of a primary database of another, which is told to allow it.
     *
     * @param replica  the secondary database's name
     * @param primary  the primary's account
     * @param database the primary database's name
     */
    void replicate(final String replica, final ReplicaTestAccount primary, final String database) {
        primary.run("ALTER DATABASE " + database + " ENABLE REPLICATION TO ACCOUNTS " + ORGANIZATION + "." + name);
        run("CREATE DATABASE " + replica + " AS REPLICA OF " + ORGANIZATION + "." + primary.name + "." + database);
    }

    /**
     * Refreshes a secondary database of this account by the statement, from the primary it was made of.
     *
     * @param replica  the secondary database's stored name
     * @param primary  the primary's account, which the statement finds by itself
     * @param database the primary database's stored name
     * @return what the refresh did
     * @throws IllegalStateException with the refusal, where the statement is refused
     */
    ReplicaRefreshOutcome refresh(final String replica, final ReplicaTestAccount primary, final String database) {
        final String answered = say("ALTER DATABASE " + replica + " REFRESH");
        if (answered.startsWith("REFUSED ")) {
            throw new IllegalStateException(answered.substring("REFUSED ".length()));
        }
        return engine().lastReplicaRefresh(replica);
    }

    /** What the last refresh of a secondary database did. */
    ReplicaRefreshOutcome refreshed(final String replica) {
        return engine().lastReplicaRefresh(replica);
    }

    /** Stops the account. */
    void close() {
        concurrent.shutdown();
    }
}
