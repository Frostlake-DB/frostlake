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

package dev.frostlake.jdbc;

import dev.frostlake.http.DatabaseHttpServer;
import java.io.IOException;
import java.net.MalformedURLException;
import java.net.ServerSocket;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The driver's rarely made calls over the HTTP driver; see {@link UncommonJdbcCalls}. */
public class UncommonJdbcCallsHttpTest {

    private static DatabaseHttpServer server;
    private static String jdbcUrl;

    private Connection connection;

    @BeforeAll
    public static void startServer() throws IOException {
        final int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        server = new DatabaseHttpServer(port);
        server.start();
        jdbcUrl = "jdbc:frostlake://localhost:" + port;
    }

    @AfterAll
    public static void stopServer() {
        if (server != null) {
            server.stop();
        }
    }

    @BeforeEach
    public void connect() throws SQLException {
        connection = DriverManager.getConnection(jdbcUrl);
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE IF NOT EXISTS uncommon_calls_db");
            statement.execute("USE SCHEMA uncommon_calls_db.public");
        }
    }

    @AfterEach
    public void disconnect() throws SQLException {
        connection.close();
    }

    @Test
    public void outGettersReadTheFirstRow() throws SQLException {
        UncommonJdbcCalls.outGettersReadTheFirstRow(connection);
    }

    @Test
    public void namedParametersBindAndReadTheirPosition() throws SQLException {
        UncommonJdbcCalls.namedParametersBindAndReadTheirPosition(connection);
    }

    @Test
    public void everyNamedSetterBindsItsValue() throws SQLException, MalformedURLException {
        UncommonJdbcCalls.everyNamedSetterBindsItsValue(connection);
    }

    @Test
    public void theRareSettersBindTheirValue() throws SQLException, MalformedURLException {
        UncommonJdbcCalls.theRareSettersBindTheirValue(connection);
    }

    @Test
    public void aResultSetAnswersWhatItIsAndRefusesTheRest() throws SQLException {
        UncommonJdbcCalls.aResultSetAnswersWhatItIsAndRefusesTheRest(connection);
    }

    @Test
    public void theMetadataAnswersItsFixedFacts() throws SQLException {
        UncommonJdbcCalls.theMetadataAnswersItsFixedFacts(connection);
    }

    @Test
    public void aStreamBindsTheLengthItIsGiven() throws SQLException {
        UncommonJdbcCalls.aStreamBindsTheLengthItIsGiven(connection);
    }

    @Test
    public void aSetterRefusesAPositionTheStatementHasNot() throws SQLException {
        UncommonJdbcCalls.aSetterRefusesAPositionTheStatementHasNot(connection);
    }

    @Test
    public void aClosedStatementRefusesItsBindsAndRuns() throws SQLException {
        UncommonJdbcCalls.aClosedStatementRefusesItsBindsAndRuns(connection);
    }

    @Test
    public void aColumnsTextReadsAsAStreamAndAsAClob() throws SQLException, IOException {
        UncommonJdbcCalls.aColumnsTextReadsAsAStreamAndAsAClob(connection);
    }

    @Test
    public void theVersionsAreTheBuilds() throws SQLException {
        UncommonJdbcCalls.theVersionsAreTheBuilds(connection);
    }

    @Test
    public void thePrivilegeListingsAnswer() throws SQLException {
        UncommonJdbcCalls.thePrivilegeListingsAnswer(connection);
    }

    @Test
    public void aNonFiniteNumberIsBareInALaidOutAnswer() throws SQLException {
        UncommonJdbcCalls.aNonFiniteNumberIsBareInALaidOutAnswer(connection);
    }

    @Test
    public void theAccountsCreationIsAMomentInTheSessionsZone() throws SQLException {
        UncommonJdbcCalls.theAccountsCreationIsAMomentInTheSessionsZone(connection);
    }
}
