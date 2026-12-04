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
package dev.frostlake.query;

import org.junit.jupiter.api.Test;

/**
 * A string literal that spells a number of more than 38 digits after its point, in a multi-row VALUES column or a
 * set operation's column beside an exact or approximate number, is refused while the statement compiles: the rows
 * meet at an intermediate NUMBER no NUMBER takes (live-verified).
 */
public class ValuesOverScaledTextTest extends MeasuredCellsTestSupport {

    private static final String NUMBER_401_400 =
        "REFUSED SQL compilation error:  | Invalid intermediate datatype: NUMBER(401,400).";

    @Test
    public void valuesRefuseOverScaledTextBesideNumber() {
        engine.execute("CREATE OR REPLACE TABLE t (f FLOAT, s VARCHAR)");
        assertCells(new String[][] {
            {"INSERT INTO t (f, s) VALUES ('1e-400','a1'), ('-inf','a2'), ('2e308'::FLOAT,'a6'), "
                + "(TO_DOUBLE('-1e400'),'a7')", NUMBER_401_400},
            {"INSERT INTO t (f, s) VALUES ('1e-400','a1'), (1.5::FLOAT,'a2')", NUMBER_401_400},
            {"INSERT INTO t (f, s) VALUES (1.5::FLOAT,'a1'), ('1e-400','a2')", NUMBER_401_400},
            {"INSERT INTO t (f, s) VALUES ('1e-400','a1'), (1.5,'a2')", NUMBER_401_400},
            {"INSERT INTO t (f, s) VALUES ('1e-399','a1'), (1.5::FLOAT,'a2')",
                "REFUSED SQL compilation error:  | Invalid intermediate datatype: NUMBER(400,399)."},
            {"INSERT INTO t (f, s) VALUES ('123.45e-40','a1'), (1.5::FLOAT,'a2')",
                "REFUSED SQL compilation error:  | Invalid intermediate datatype: NUMBER(43,42)."},
            {"SELECT column1 FROM VALUES ('100e-41'), (1.5::FLOAT)",
                "REFUSED SQL compilation error:  | Invalid intermediate datatype: NUMBER(40,39)."},
            {"SELECT column1 FROM VALUES ('0.12345678901234567890123456789012345678901'), (1.5::FLOAT)",
                "REFUSED SQL compilation error:  | Invalid intermediate datatype: NUMBER(42,41)."},
            {"SELECT column1 FROM VALUES ('1e-400'), (1.5::FLOAT), ('1e-500')", NUMBER_401_400},
            {"SELECT column1 FROM VALUES ('-1e-400', 'a'), (1.5::FLOAT, 2)", NUMBER_401_400},
            {"SELECT column1 FROM VALUES ('1e-400'), (1)", NUMBER_401_400},
            {"SELECT '1e-400' UNION ALL SELECT 1.5::FLOAT", NUMBER_401_400},
            {"SELECT 1.5::FLOAT UNION ALL SELECT '1e-400'", NUMBER_401_400},
            {"SELECT '1e-39' UNION ALL SELECT 1",
                "REFUSED SQL compilation error:  | Invalid intermediate datatype: NUMBER(40,39)."},
            {"SELECT 1 INTERSECT SELECT '1e-39'",
                "REFUSED SQL compilation error:  | Invalid intermediate datatype: NUMBER(40,39)."},
        });
    }

    @Test
    public void valuesReadOtherTextBesideNumber() {
        engine.execute("CREATE OR REPLACE TABLE t (f FLOAT, s VARCHAR)");
        engine.execute("INSERT INTO t (f, s) VALUES ('1e-400','a1')");
        engine.execute("INSERT INTO t (f, s) VALUES ('1e-400','a1'), ('-inf','a2')");
        engine.execute("INSERT INTO t (f, s) VALUES ('1e-38','a1'), (1.5::FLOAT,'a2')");
        engine.execute("INSERT INTO t (f, s) VALUES ('0.1e-36','a1'), (1.5::FLOAT,'a2')");
        engine.execute("INSERT INTO t (f, s) VALUES ('1e40','a1'), (1.5::FLOAT,'a2')");
        assertCells(new String[][] {
            {"SELECT COUNT(*) FROM t", "9"},
            {"SELECT column1 FROM VALUES (' 1e-400 '), (1.5::FLOAT)", "0.0 ;; 1.5"},
            {"SELECT column1 FROM VALUES ('0e-400'), (1.5::FLOAT)", "0.0 ;; 1.5"},
            {"SELECT column1 FROM VALUES ('1e-400'), ('x')", "1e-400 ;; x"},
            {"SELECT column1 FROM VALUES ('1e-400'), (NULL)", "1e-400 ;; null"},
            {"SELECT column1 FROM VALUES ('1e-39'), (TRUE)", "1e-39 ;; TRUE"},
            {"SELECT column1 FROM VALUES ('abc'), (1.5::FLOAT)",
                "REFUSED Numeric value 'abc' is not recognized"},
            {"SELECT '1e-400' UNION ALL SELECT 'x'", "1e-400 ;; x"},
        });
    }
}
