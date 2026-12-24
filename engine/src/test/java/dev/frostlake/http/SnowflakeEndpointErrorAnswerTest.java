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

package dev.frostlake.http;

import com.sun.net.httpserver.HttpServer;
import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.ExecutionResult;
import dev.frostlake.LiveSnowflake;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * An Error that ends a request of Snowflake's driver outside the statement it ran - the heap running out as the answer
 * is put together - is answered as a failed statement. The driver sends a request again that is answered with a 500,
 * so the statement would run once more for every attempt; answered as failed it ran once, the driver raises the
 * failure at once, and the session runs its next statement. Engine only: the endpoint under test is local.
 */
public class SnowflakeEndpointErrorAnswerTest {

    /** The statement the engine under test cannot answer. */
    private static final String EXHAUSTING = "SELECT 'exhausting'";

    @Test
    public void anErrorOutsideTheStatementIsAnsweredOnceAsItsFailure() throws IOException, SQLException {
        assumeFalse(LiveSnowflake.enabled(), "the endpoint under test is local");
        final AtomicInteger runs = new AtomicInteger();
        final ConcurrentDatabaseEngine engine = new ConcurrentDatabaseEngine() {
            @Override
            public ExecutionResult execute(final String sql, final SessionContext session) {
                if (EXHAUSTING.equals(sql)) {
                    runs.incrementAndGet();
                    throw new OutOfMemoryError("Java heap space");
                }
                return super.execute(sql, session);
            }
        };
        final SnowflakeProtocolHandler handler = new SnowflakeProtocolHandler(engine, 0L);
        final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        for (final String context : SnowflakeProtocolHandler.CONTEXTS) {
            server.createContext(context, new ErrorAnsweringHandler(handler));
        }
        server.start();
        try {
            final Properties properties = new Properties();
            properties.put("user", "any_user");
            properties.put("password", "any_password");
            properties.put("disablePlatformDetection", "true");
            try (Connection connection = DriverManager.getConnection("jdbc:snowflake://127.0.0.1:"
                    + server.getAddress().getPort() + "/?account=frostlake&ssl=off", properties);
                 Statement statement = connection.createStatement()) {
                final SQLException failure = assertThrows(SQLException.class, new Executable() {
                    @Override
                    public void execute() throws SQLException {
                        statement.executeQuery(EXHAUSTING);
                    }
                });
                assertEquals(1, runs.get(), "the statement ran once");
                assertEquals("The server could not answer the request: java.lang.OutOfMemoryError: Java heap"
                    + " space", failure.getMessage());
                try (ResultSet rs = statement.executeQuery("SELECT 1 + 1")) {
                    assertTrue(rs.next());
                    assertEquals(2, rs.getInt(1));
                }
            }
        } finally {
            server.stop(0);
            engine.shutdown();
        }
    }
}
