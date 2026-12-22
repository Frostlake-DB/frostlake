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

import dev.frostlake.BaseJdbcTest;
import java.net.MalformedURLException;
import java.sql.SQLException;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The driver's rarely made calls over the in-process driver; see {@link UncommonJdbcCalls}. */
public class UncommonJdbcCallsTest extends BaseJdbcTest {

    @BeforeEach
    public void theEnginesOwnDriverOnly() {
        // The account's driver answers these calls its own way: no OUT parameters, its own refusals.
        Assumptions.assumeFalse(isSnowflakeDriver());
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
}
