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

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import dev.frostlake.config.AccountIdentity;
import dev.frostlake.http.BasicCredentials;
import dev.frostlake.metastore.DatabaseReader;
import dev.frostlake.metastore.DatabaseReads;
import dev.frostlake.metastore.model.Database;
import dev.frostlake.persistence.DatabaseCopy;
import dev.frostlake.persistence.HeldReplica;
import dev.frostlake.transaction.EngineLockRelease;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLConnection;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPInputStream;

/**
 * An account that is a server at a URL ({@code replication.peer.<ORG>.<ACCOUNT>}), asked over HTTP with the user
 * and the password configured for it (see {@link ReplicationProtocol}). What the account refuses is refused here in
 * its own words; one that cannot be reached, that does not answer in time or whose answer breaks off refuses the
 * statement, which has changed nothing by then.
 *
 * <p>While a copy is fetched and read the asking statement lets its own engine go where it may (see
 * {@link EngineAside}), so the other sessions of its account run on.
 */
public final class ConfiguredReplicationPeer implements ReplicationPeer {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int CONNECT_MILLIS = 10_000;
    /** How long a check waits for its answer, which the account gives without waiting for anything. */
    private static final int CHECK_MILLIS = 10_000;

    /** The most bytes of a copy that reading it leaves: they hold nothing. */
    private static final int MOST_LEFT = 8;

    private final AccountName account;
    private final String url;
    private final String user;
    private final String password;
    private final int copyMillis;

    /**
     * @param account    the account the configuration names
     * @param url        the server's URL
     * @param user       the user to log in as, or null
     * @param password   the user's password, or null
     * @param copyMillis the longest the server may stay silent while a copy is asked for and sent, in milliseconds
     */
    public ConfiguredReplicationPeer(final AccountName account, final String url, final String user,
                                     final String password, final int copyMillis) {
        this.account = account;
        this.url = url;
        this.user = user;
        this.password = password;
        this.copyMillis = copyMillis;
    }

    /** @return the server's URL */
    public String url() {
        return url;
    }

    /** @return the user to log in as, or null where none is configured */
    public String user() {
        return user;
    }

    /** @return the user's password, or null where none is configured */
    public String password() {
        return password;
    }

    @Override
    public AccountIdentity identity() {
        return new AccountIdentity(account.organization(), account.account(), null, null);
    }

    @Override
    public void requirePrimary(final String databaseName, final AccountIdentity asking) {
        try {
            ask(ReplicationProtocol.CHECK, databaseName, asking, null, CHECK_MILLIS).disconnect();
        } catch (final IOException unreachable) {
            throw ReplicationRefusals.unreachable(account, url, unreachable);
        }
    }

    @Override
    public DatabaseCopy copyOf(final String databaseName, final AccountIdentity asking, final HeldReplica held) {
        final EngineLockRelease aside = EngineAside.ofStatement();
        if (aside == null) {
            return fetched(databaseName, asking, held);
        }
        aside.release();
        final DatabaseReader displaced = DatabaseReads.bind(null);
        try {
            return fetched(databaseName, asking, held);
        } finally {
            DatabaseReads.restore(displaced);
            aside.reacquire();
        }
    }

    private DatabaseCopy fetched(final String databaseName, final AccountIdentity asking, final HeldReplica held) {
        try {
            final HttpURLConnection answered = ask(ReplicationProtocol.COPY, databaseName, asking, held,
                copyMillis);
            if (answered.getResponseCode() == HttpURLConnection.HTTP_NO_CONTENT) {
                answered.disconnect();
                if (held == null || held.state() == null) {
                    throw new IOException("it sent no copy");
                }
                return null;
            }
            try (InputStream sent = new CancelableAnswer(answered.getInputStream())) {
                final InputStream unpacked = "gzip".equalsIgnoreCase(answered.getContentEncoding())
                    ? new GZIPInputStream(sent, 1 << 16) : sent;
                final DatabaseCopy copy = DatabaseCopy.readFrom(unpacked, ReplicationProtocol.classes(), held);
                copy.noteState(answered.getHeaderField(ReplicationProtocol.STATE_HEADER));
                // Read to its end, where a packed answer's checksum stands and one that broke off shows. Behind the
                // last table stands the mark that ends its rows, which reading the copy may leave.
                if (unpacked.readNBytes(MOST_LEFT + 1).length > MOST_LEFT) {
                    throw new IOException("its answer goes on after the copy");
                }
                return copy;
            } finally {
                answered.disconnect();
            }
        } catch (final IOException unreachable) {
            throw ReplicationRefusals.unreachable(account, url, unreachable);
        }
    }

    /** Sends a request and answers the connection once the server took it; its refusal is thrown. */
    private HttpURLConnection ask(final String path, final String databaseName, final AccountIdentity asking,
                                  final HeldReplica held, final int silentMillis) throws IOException {
        final ObjectNode asked = MAPPER.createObjectNode();
        asked.put(ReplicationProtocol.ACCOUNT, account.spelled());
        asked.put(ReplicationProtocol.DATABASE, databaseName);
        asked.put(ReplicationProtocol.ASKING_ORGANIZATION, asking.getOrganization());
        asked.put(ReplicationProtocol.ASKING_ACCOUNT, asking.getAccountName());
        asked.put(ReplicationProtocol.ASKING_LOCATOR, asking.getAccountLocator());
        if (held != null) {
            asked.put(ReplicationProtocol.HELD_RUN, held.run());
            asked.put(ReplicationProtocol.HELD_STATE, held.state());
            final ArrayNode marks = asked.putArray(ReplicationProtocol.HELD_MARKS);
            for (final Long mark : held.marks()) {
                marks.add(mark);
            }
        }
        final byte[] body = MAPPER.writeValueAsBytes(asked);
        final URLConnection opened = new URL((url.endsWith("/") ? url.substring(0, url.length() - 1) : url) + path)
            .openConnection();
        if (!(opened instanceof HttpURLConnection)) {
            throw new IOException("it is no http or https URL");
        }
        final HttpURLConnection connection = (HttpURLConnection) opened;
        connection.setConnectTimeout(CONNECT_MILLIS);
        connection.setReadTimeout(silentMillis);
        // The password goes to the server the configuration names and to no other one.
        connection.setInstanceFollowRedirects(false);
        connection.setRequestMethod("POST");
        connection.setRequestProperty("Content-Type", "application/json");
        connection.setRequestProperty("Accept-Encoding", "gzip");
        if (user != null) {
            connection.setRequestProperty("Authorization",
                BasicCredentials.header(user, password == null ? "" : password));
        }
        connection.setDoOutput(true);
        connection.setFixedLengthStreamingMode(body.length);
        try (OutputStream out = connection.getOutputStream()) {
            out.write(body);
        }
        final int status = connection.getResponseCode();
        if (status == HttpURLConnection.HTTP_OK || status == HttpURLConnection.HTTP_NO_CONTENT) {
            return connection;
        }
        if (status == HttpURLConnection.HTTP_UNAUTHORIZED) {
            connection.disconnect();
            throw new IOException("it refused the sign-in" + (user == null ? ", and no user is configured for it"
                : " of user '" + user + "'"));
        }
        final String said = refusal(connection);
        connection.disconnect();
        if (status == ReplicationProtocol.REFUSED && said != null) {
            throw new RuntimeException(said);
        }
        throw new IOException("it answered with status " + status + (said == null ? "" : ": " + said));
    }

    /** The sentence of an answer that refuses, or null where it holds none. */
    private static String refusal(final HttpURLConnection connection) {
        try (InputStream sent = connection.getErrorStream()) {
            if (sent == null) {
                return null;
            }
            final JsonNode said = MAPPER.readTree(sent.readNBytes(1 << 16)).path(ReplicationProtocol.MESSAGE);
            return said.isString() ? said.asString() : null;
        } catch (final IOException | JacksonException unreadable) {
            return null;
        }
    }

    @Override
    public List<Database> replicationDatabases() {
        return new ArrayList<>();
    }
}
