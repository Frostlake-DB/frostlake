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

package dev.frostlake.ddl;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.frostlake.BaseDatabaseTest;
import dev.frostlake.SnowflakeJdbcFl;
import dev.frostlake.storage.ResultSet;
import java.util.TimeZone;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * DESCRIBE SECRET reads an OAuth refresh token's expiry, written as a date or a wall clock, in the session's time
 * zone, whatever zone the host keeps.
 */
public class SecretExpiryZoneTest extends BaseDatabaseTest {

    private TimeZone hostZone;

    @BeforeEach
    public void keepTheHostsZone() {
        hostZone = TimeZone.getDefault();
        // Snowflake's own driver reads the JVM's zone too, and describes a TIMESTAMP_LTZ column by it once the zone
        // moves under it; this test is about the engine's reading.
        Assumptions.assumeFalse(SnowflakeJdbcFl.enabled());
        engine.execute("CREATE OR REPLACE SECURITY INTEGRATION expiry_zone_int TYPE = API_AUTHENTICATION"
            + " AUTH_TYPE = OAUTH2 OAUTH_CLIENT_ID = 'cid' OAUTH_CLIENT_SECRET = 'cs' OAUTH_ALLOWED_SCOPES = ('a')"
            + " ENABLED = TRUE");
    }

    @AfterEach
    public void giveTheHostsZoneBack() {
        TimeZone.setDefault(hostZone);
        if (SnowflakeJdbcFl.enabled()) {
            return;
        }
        engine.execute("DROP SECRET IF EXISTS expiry_zone_secret");
        engine.execute("DROP SECURITY INTEGRATION IF EXISTS expiry_zone_int");
    }

    /** The expiry DESCRIBE SECRET shows for one written this way, read as text in the session's zone. */
    private String expiry(final String written) {
        engine.execute("CREATE OR REPLACE SECRET expiry_zone_secret TYPE = OAUTH2 API_AUTHENTICATION = expiry_zone_int"
            + " OAUTH_REFRESH_TOKEN = 'rt' OAUTH_REFRESH_TOKEN_EXPIRY_TIME = '" + written + "'");
        final ResultSet described = engine.executeQuery("DESCRIBE SECRET expiry_zone_secret");
        int column = -1;
        for (int i = 0; i < described.getColumns().size(); i++) {
            if ("oauth_refresh_token_expiry_time".equals(described.getColumns().get(i).getName())) {
                column = i;
            }
        }
        return String.valueOf(described.getRows().get(0).getValue(column));
    }

    @Test
    public void theExpiryIsReadInTheSessionsZoneUnderAnyHostZone() {
        for (final String host : new String[] {"Asia/Kolkata", "America/St_Johns", "UTC", "Pacific/Kiritimati"}) {
            TimeZone.setDefault(TimeZone.getTimeZone(host));
            engine.execute("ALTER SESSION SET TIMEZONE = 'America/New_York'");
            assertEquals("2030-01-01T00:00-05:00", expiry("2030-01-01"), host);
            assertEquals("2030-07-01T12:30:15-04:00", expiry("2030-07-01 12:30:15"), host);
            engine.execute("ALTER SESSION SET TIMEZONE = 'Asia/Tokyo'");
            assertEquals("2030-01-01T00:00+09:00", expiry("2030-01-01"), host);
        }
    }
}
