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

import dev.frostlake.query.MeasuredCellsTestSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Semantic views in SHOW OBJECTS and in the INFORMATION_SCHEMA SEMANTIC_* views. */
public class SemanticViewListingsTest extends MeasuredCellsTestSupport {

    @BeforeEach
    public void createViews() {
        engine.execute("CREATE TABLE t1 (a INT, b VARCHAR(20), c NUMBER(10,2), u INT, v DATE)");
        engine.execute("CREATE TABLE t2 (x INT, a INT, y VARCHAR, z INT)");
        engine.execute("CREATE SEMANTIC VIEW sv1 TABLES (t AS t1 PRIMARY KEY (a)) DIMENSIONS (t.d AS t.b)");
        engine.execute("""
            CREATE SEMANTIC VIEW sv2 TABLES (t1 PRIMARY KEY (a) UNIQUE (u) UNIQUE (b, v)
            WITH SYNONYMS = ('first', 'one') COMMENT = 'tc', t2 PRIMARY KEY (x) UNIQUE (z))
            RELATIONSHIPS (rb AS t2 (z) REFERENCES t1 (a), ra AS t2 (a) REFERENCES t1)
            FACTS (PRIVATE t2.g AS x, t1.f2 AS  t1.f1 +  1, t1.f1 AS c*2 COMMENT = 'fc')
            DIMENSIONS (t2.d2 AS y, t1.d1 AS UPPER( b ) WITH SYNONYMS = ('dee'), PUBLIC t1.d0 AS a, t1.dv AS v)
            METRICS (t2.m2 AS COUNT(*), t1.m1 AS SUM(t1.f1), t1.m0 AS AVG(c), t1.mr AS t1.m1, m3 AS t1.m1 + t2.m2,
            PRIVATE t1.mp AS MAX(t1.f2)) COMMENT = 'it''s'""");
        engine.execute("CREATE SEMANTIC VIEW sv3 TABLES (t1) DIMENSIONS (t1.d AS b) METRICS (t1.m AS COUNT(a) "
            + "WITH SYNONYMS = ('cnt') COMMENT = 'mc')");
        engine.execute("CREATE VIEW vv AS SELECT 1 x");
    }

    @Test
    public void showObjectsListsSemanticViewsAsViews() {
        engine.execute("SHOW OBJECTS IN SCHEMA TEST_SCHEMA");
        assertAnswer("SV1|VIEW|TEST_SCHEMA|0|0||1 ;; SV2|VIEW|TEST_SCHEMA|0|0|it's|1 ;; SV3|VIEW|TEST_SCHEMA|0|0||1 ;; "
            + "T1|TABLE|TEST_SCHEMA|0|0||1 ;; T2|TABLE|TEST_SCHEMA|0|0||1 ;; VV|VIEW|TEST_SCHEMA|0|0||1",
            "SELECT \"name\", \"kind\", \"schema_name\", \"rows\", \"bytes\", \"comment\", \"retention_time\" "
            + "FROM TABLE(RESULT_SCAN(LAST_QUERY_ID())) ORDER BY 1");
        engine.execute("SHOW TERSE OBJECTS LIKE 'SV%' IN SCHEMA TEST_SCHEMA");
        assertAnswer("SV1|VIEW ;; SV2|VIEW ;; SV3|VIEW",
            "SELECT \"name\", \"kind\" FROM TABLE(RESULT_SCAN(LAST_QUERY_ID())) ORDER BY 1");
    }

    @Test
    public void semanticViewsView() {
        assertAnswer("TEST_DB|TEST_SCHEMA|SV1|null|null|null|null|true ;; "
            + "TEST_DB|TEST_SCHEMA|SV2|it's|null|null|null|true ;; TEST_DB|TEST_SCHEMA|SV3|null|null|null|null|true",
            "SELECT CATALOG, SCHEMA, NAME, COMMENT, MAX_STALENESS_SEC, AI_SQL_GENERATION, AI_QUESTION_CATEGORIZATION, "
            + "CREATED IS NOT NULL FROM TEST_DB.INFORMATION_SCHEMA.SEMANTIC_VIEWS ORDER BY NAME");
    }

    @Test
    public void semanticTablesView() {
        assertAnswer("SV1|T|TEST_DB|TEST_SCHEMA|T1|[\"A\"]|null|null|[]|null|null|null|null ;; "
            + "SV2|T1|TEST_DB|TEST_SCHEMA|T1|[\"A\"]|[\"first\",\"one\"]|[[\"U\"],[\"B\",\"V\"]]|[]|tc|null|null|null"
            + " ;; SV2|T2|TEST_DB|TEST_SCHEMA|T2|[\"X\"]|null|[[\"Z\"]]|[]|null|null|null|null ;; "
            + "SV3|T1|TEST_DB|TEST_SCHEMA|T1|null|null|null|[]|null|null|null|null",
            "SELECT SEMANTIC_VIEW_NAME, NAME, BASE_TABLE_CATALOG, BASE_TABLE_SCHEMA, BASE_TABLE_NAME, "
            + "PRIMARY_KEYS::VARCHAR, SYNONYMS::VARCHAR, UNIQUE_KEYS::VARCHAR, DISTINCT_RANGES::VARCHAR, COMMENT, "
            + "DEFINITION, SOURCE_IMPORT, SOURCE_SEMANTIC_VIEW_NAME FROM INFORMATION_SCHEMA.SEMANTIC_TABLES "
            + "ORDER BY SEMANTIC_VIEW_NAME, NAME");
    }

    @Test
    public void semanticDimensionsView() {
        assertAnswer("SV1|T|D|VARCHAR(20)|t.b|null|null|null|PUBLIC|null ;; "
            + "SV2|T1|D0|NUMBER(38,0)|a|null|null|null|PUBLIC|null ;; "
            + "SV2|T1|D1|VARCHAR(60)|UPPER( b )|[\"dee\"]|null|null|PUBLIC|null ;; "
            + "SV2|T1|DV|DATE|v|null|null|null|PUBLIC|null ;; "
            + "SV2|T2|D2|VARCHAR(16777216)|y|null|null|null|PUBLIC|null ;; "
            + "SV3|T1|D|VARCHAR(20)|b|null|null|null|PUBLIC|null",
            "SELECT SEMANTIC_VIEW_NAME, TABLE_NAME, NAME, DATA_TYPE, EXPRESSION, SYNONYMS::VARCHAR, COMMENT, "
            + "CORTEX_SEARCH_SERVICE_NAME, ACCESS_MODIFIER, SOURCE_IMPORT FROM INFORMATION_SCHEMA.SEMANTIC_DIMENSIONS "
            + "ORDER BY SEMANTIC_VIEW_NAME, TABLE_NAME, NAME");
    }

    @Test
    public void semanticFactsView() {
        assertAnswer("SV2|T1|F1|NUMBER(11,2)|c*2|null|fc|PUBLIC ;; SV2|T1|F2|NUMBER(12,2)|t1.f1 +  1|null|null|PUBLIC"
            + " ;; SV2|T2|G|NUMBER(38,0)|x|null|null|PRIVATE",
            "SELECT SEMANTIC_VIEW_NAME, TABLE_NAME, NAME, DATA_TYPE, EXPRESSION, SYNONYMS::VARCHAR, COMMENT, "
            + "ACCESS_MODIFIER FROM INFORMATION_SCHEMA.SEMANTIC_FACTS ORDER BY SEMANTIC_VIEW_NAME, TABLE_NAME, NAME");
    }

    @Test
    public void semanticMetricsViewGivesADerivedMetricNoTable() {
        assertAnswer("SV2||M3|NUMBER(24,2)|t1.m1 + t2.m2|null|null|PUBLIC ;; "
            + "SV2|T1|M0|NUMBER(28,8)|AVG(c)|null|null|PUBLIC ;; SV2|T1|M1|NUMBER(23,2)|SUM(t1.f1)|null|null|PUBLIC ;; "
            + "SV2|T1|MP|NUMBER(12,2)|MAX(t1.f2)|null|null|PRIVATE ;; SV2|T1|MR|NUMBER(23,2)|t1.m1|null|null|PUBLIC ;; "
            + "SV2|T2|M2|NUMBER(18,0)|COUNT(*)|null|null|PUBLIC ;; SV3|T1|M|NUMBER(18,0)|COUNT(a)|[\"cnt\"]|mc|PUBLIC",
            "SELECT SEMANTIC_VIEW_NAME, TABLE_NAME, NAME, DATA_TYPE, EXPRESSION, SYNONYMS::VARCHAR, COMMENT, "
            + "ACCESS_MODIFIER FROM INFORMATION_SCHEMA.SEMANTIC_METRICS ORDER BY SEMANTIC_VIEW_NAME, TABLE_NAME, NAME");
    }

    @Test
    public void semanticRelationshipsView() {
        assertAnswer("SV2|RA|T2|[\"A\"]|T1|[\"A\"]|null ;; SV2|RB|T2|[\"Z\"]|T1|[\"A\"]|null",
            "SELECT SEMANTIC_VIEW_NAME, NAME, TABLE_NAME, FOREIGN_KEYS::VARCHAR, REF_TABLE_NAME, REF_KEYS::VARCHAR, "
            + "SOURCE_IMPORT FROM INFORMATION_SCHEMA.SEMANTIC_RELATIONSHIPS ORDER BY SEMANTIC_VIEW_NAME, NAME");
    }

    @Test
    public void importColumnsAndView() {
        assertAnswer("SEMANTIC_DIMENSIONS|SOURCE_IMPORT|TEXT|YES ;; SEMANTIC_FACTS|SOURCE_IMPORT|TEXT|YES ;; "
            + "SEMANTIC_METRICS|SOURCE_IMPORT|TEXT|YES ;; SEMANTIC_RELATIONSHIPS|SOURCE_IMPORT|TEXT|YES ;; "
            + "SEMANTIC_TABLES|SOURCE_IMPORT|TEXT|YES ;; SEMANTIC_TABLES|SOURCE_SEMANTIC_VIEW_CATALOG|TEXT|YES ;; "
            + "SEMANTIC_TABLES|SOURCE_SEMANTIC_VIEW_SCHEMA|TEXT|YES ;; SEMANTIC_TABLES|SOURCE_SEMANTIC_VIEW_NAME|TEXT|YES",
            "SELECT TABLE_NAME, COLUMN_NAME, DATA_TYPE, IS_NULLABLE FROM INFORMATION_SCHEMA.COLUMNS "
            + "WHERE TABLE_SCHEMA = 'INFORMATION_SCHEMA' AND TABLE_NAME LIKE 'SEMANTIC%' AND COLUMN_NAME LIKE 'SOURCE%' "
            + "ORDER BY TABLE_NAME, ORDINAL_POSITION");
        assertAnswer("", "SELECT * FROM INFORMATION_SCHEMA.SEMANTIC_VIEW_IMPORTS");
        assertAnswer("11", "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_SCHEMA = 'INFORMATION_SCHEMA' "
            + "AND TABLE_NAME = 'SEMANTIC_VIEW_IMPORTS'");
    }
}
