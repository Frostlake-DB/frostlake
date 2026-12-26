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

package dev.frostlake.features;

import dev.frostlake.DatabaseEngine;
import dev.frostlake.config.EngineConfig;
import dev.frostlake.functions.scalar.JsonTypeHelper;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.Row;
import dev.frostlake.values.LearnedShapes;
import dev.frostlake.values.SharedObjects;
import dev.frostlake.values.VariantValue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Documents that share what they hold alike answer what documents that share nothing answer. Generated documents -
 * nested objects and arrays, nulls, holes, keys named twice, every spelling of a number, short and long texts,
 * parts repeated from document to document - are read by PARSE_JSON and loaded from a staged file with the sharing
 * switched off and on, and every statement run over them answers the same cell for cell, value classes included:
 * texts, paths, casts, FLATTEN, comparisons, groupings, the functions that build a value from one, updates, and
 * the same again after a restart from the write-ahead log and from a snapshot.
 */
public class SharedDocumentPartsAnswerTheSameTest {

    private static final Logger LOG = LoggerFactory.getLogger(SharedDocumentPartsAnswerTheSameTest.class);

    private static final String[] NUMBERS = {"0", "-0", "1", "-1", "42", "1.0", "1.50", "-2.75", "1e2", "1E-2",
        "1.5e300", "12345678901234567890", "123456789012345678901234567890123456789", "0.000001", "3000000000",
        "0x10", ".5", "5.", "1.25e0", "0.0", "-0.0", "9007199254740993", "2.5"};
    private static final String[] WORDS = {"ACTIVE", "FIXED", "a vendor of probes", "", "null", "acme", "x",
        "2026-06-01T00:00:03.384Z", "0e020c1e-b459-5b61-93ac-ce6c6e091448", "it's", "a \\\"quoted\\\" word", "ü\\u00e9"};
    private static final String[] KEYS = {"a", "b", "c", "id", "state", "origin", "scan", "B", "a b"};

    private static final String[] QUERIES = {
        "SELECT id, TO_JSON(v), v::VARCHAR, TYPEOF(v), v FROM docs ORDER BY id",
        "SELECT id, v:a, v:a.b, v:origin.a, v:scan[0], v:scan[1].id, GET_PATH(v, 'origin.state'), v['id'], v:B, "
            + "v:\"a b\", GET(v, 'c'), GET_IGNORE_CASE(v, 'ID') FROM docs ORDER BY id",
        "SELECT id, TYPEOF(v:a), TYPEOF(v:b), TYPEOF(v:c), TYPEOF(v:id), TYPEOF(v:origin), TYPEOF(v:scan), "
            + "TYPEOF(v:scan[0]) FROM docs ORDER BY id",
        "SELECT id, v:a IS NULL, IS_NULL_VALUE(v:a), v:missing IS NULL, IS_NULL_VALUE(v:b), IS_OBJECT(v:origin), "
            + "IS_ARRAY(v:scan), ARRAY_SIZE(v:scan) FROM docs ORDER BY id",
        "SELECT id, OBJECT_KEYS(v), ARRAY_SIZE(OBJECT_KEYS(v)) FROM docs WHERE IS_OBJECT(v) ORDER BY id",
        "SELECT id, TRY_TO_NUMBER(v:a::VARCHAR), TRY_TO_DOUBLE(v:b::VARCHAR), v:state::VARCHAR, "
            + "TRY_TO_TIMESTAMP_NTZ(v:c::VARCHAR), TRY_TO_BOOLEAN(v:id::VARCHAR), TRY_CAST(v:a::VARCHAR AS NUMBER(38, 4)) "
            + "FROM docs ORDER BY id",
        "SELECT id, v:a::NUMBER(38, 6) FROM docs WHERE TYPEOF(v:a) IN ('INTEGER', 'DECIMAL') "
            + "AND LENGTH(v:a::VARCHAR) < 20 ORDER BY id",
        "SELECT id, v:a::FLOAT, v:a::VARCHAR FROM docs WHERE TYPEOF(v:a) IN ('INTEGER', 'DECIMAL', 'DOUBLE') ORDER BY id",
        "SELECT d.id, f.seq, f.key, f.path, f.index, TYPEOF(f.value), TO_JSON(f.value), TO_JSON(f.this) "
            + "FROM docs d, LATERAL FLATTEN(input => d.v, recursive => TRUE) f ORDER BY d.id, f.seq, f.path, f.index",
        "SELECT d.id, f.key, f.index, f.value FROM docs d, LATERAL FLATTEN(input => d.v:scan, outer => TRUE) f "
            + "ORDER BY d.id, f.index",
        "SELECT d.id, f.key, f.value FROM docs d, LATERAL FLATTEN(input => d.v:origin) f ORDER BY d.id, f.key",
        "SELECT a.id, b.id FROM docs a JOIN docs b ON a.v = b.v AND a.id < b.id ORDER BY 1, 2",
        "SELECT a.id, b.id FROM docs a JOIN docs b ON a.v:origin = b.v:origin AND a.id < b.id ORDER BY 1, 2",
        "SELECT a.id, b.id FROM docs a JOIN docs b ON a.v:scan = b.v:scan AND a.id + 1 = b.id ORDER BY 1, 2",
        "SELECT MIN(id), MAX(id), COUNT(*) FROM docs GROUP BY v ORDER BY 1",
        "SELECT MIN(id), COUNT(*), TO_JSON(ANY_VALUE(v:origin)) FROM docs GROUP BY v:origin ORDER BY 1",
        "SELECT MIN(id), COUNT(*) FROM docs GROUP BY v:scan, v:a ORDER BY 1",
        "SELECT COUNT(DISTINCT v), COUNT(DISTINCT v:origin), COUNT(DISTINCT v:scan), COUNT(DISTINCT v:a), "
            + "COUNT(DISTINCT v:state) FROM docs",
        "SELECT TO_JSON(o) FROM (SELECT DISTINCT v:origin AS o FROM docs) ORDER BY 1",
        "SELECT id, HASH(v), HASH(v:origin), MD5(TO_JSON(v)) FROM docs ORDER BY id",
        "SELECT id FROM docs ORDER BY v, id",
        "SELECT id FROM docs ORDER BY v:origin DESC NULLS LAST, v:a, id",
        "SELECT id, TO_JSON(v:a) = TO_JSON(v:b), HASH(v:a) = HASH(v:b), v:origin = v:origin, v:a::VARCHAR = v:b::VARCHAR, "
            + "EQUAL_NULL(TO_JSON(v:a), TO_JSON(v:b)), v:origin IS NOT DISTINCT FROM v:origin FROM docs ORDER BY id",
        "SELECT a.id, b.id, TO_JSON(a.v:a) = TO_JSON(b.v:a), a.v:origin = b.v:origin, a.v:scan = b.v:scan "
            + "FROM docs a JOIN docs b ON b.id = a.id + 1 ORDER BY a.id",
        "SELECT id, OBJECT_INSERT(v, 'zz', 1), OBJECT_INSERT(v, 'a', 'replaced', TRUE), OBJECT_DELETE(v, 'a', 'origin'), "
            + "OBJECT_PICK(v, 'origin', 'scan') FROM docs WHERE IS_OBJECT(v) ORDER BY id",
        "SELECT id, OBJECT_INSERT(v:origin, 'zz', v:scan), OBJECT_DELETE(v:origin, 'a'), OBJECT_KEYS(v:origin) "
            + "FROM docs WHERE IS_OBJECT(v:origin) ORDER BY id",
        "SELECT id, ARRAY_APPEND(v:scan, 1), ARRAY_PREPEND(v:scan, v:origin), ARRAY_INSERT(v:scan, 1, 'in'), "
            + "ARRAY_CAT(v:scan, v:scan), ARRAY_COMPACT(v:scan), ARRAY_SLICE(v:scan, 0, 2), ARRAY_REMOVE_AT(v:scan, 0) "
            + "FROM docs WHERE IS_ARRAY(v:scan) ORDER BY id",
        "SELECT id, ARRAY_DISTINCT(v:scan), ARRAY_SIZE(ARRAY_INTERSECTION(v:scan, v:scan)), "
            + "ARRAY_CONTAINS(v:origin, v:scan), ARRAY_POSITION(v:origin, v:scan), ARRAYS_OVERLAP(v:scan, v:scan) "
            + "FROM docs WHERE IS_ARRAY(v:scan) ORDER BY id",
        "SELECT id, STRIP_NULL_VALUE(v:a), OBJECT_CONSTRUCT('o', v:origin, 's', v:scan), "
            + "OBJECT_CONSTRUCT_KEEP_NULL('o', v:origin, 'a', v:a), ARRAY_CONSTRUCT(v:origin, v:scan, v:a), "
            + "ARRAY_CONSTRUCT_COMPACT(v:origin, v:a) FROM docs ORDER BY id",
        "SELECT id, TRANSFORM(v:scan, x -> TYPEOF(x)), FILTER(v:scan, x -> IS_OBJECT(x)) FROM docs "
            + "WHERE IS_ARRAY(v:scan) ORDER BY id",
        "SELECT MOD(id, 4), ARRAY_AGG(v:origin) WITHIN GROUP (ORDER BY id), COUNT(v:scan) FROM docs GROUP BY 1 ORDER BY 1",
        "SELECT MOD(id, 5), OBJECT_AGG(id::VARCHAR, v:origin) FROM docs GROUP BY 1 ORDER BY 1",
        "SELECT id, PARSE_JSON(TO_JSON(v)) = v, TO_JSON(PARSE_JSON(TO_JSON(v))) = TO_JSON(v), "
            + "TO_JSON(TO_VARIANT(v:origin)), v:origin::OBJECT, TRY_CAST(TO_JSON(v:scan) AS VARCHAR), "
            + "AS_ARRAY(v:scan), AS_OBJECT(v:origin) FROM docs WHERE IS_OBJECT(v:origin) OR v:origin IS NULL ORDER BY id",
        "SELECT id, TO_XML(v:origin), CHECK_JSON(TO_JSON(v)), JSON_EXTRACT_PATH_TEXT(TO_JSON(v), 'origin.state') "
            + "FROM docs ORDER BY id",
        "SELECT id, v FROM docs WHERE v:state::VARCHAR = 'ACTIVE' OR v:origin.state::VARCHAR = 'FIXED' "
            + "OR TYPEOF(v:a) = 'INTEGER' ORDER BY id",
        "SELECT id, TO_JSON(v), TYPEOF(v:a) FROM loaded ORDER BY id",
        "SELECT a.id, b.id FROM loaded a JOIN docs b ON a.v = b.v ORDER BY 1, 2",
        "SELECT l.id, f.path, TO_JSON(f.value) FROM loaded l, LATERAL FLATTEN(input => l.v, recursive => TRUE) f "
            + "ORDER BY l.id, f.seq, f.path, f.index",
        "SELECT id, TO_JSON(part), TO_JSON(whole) FROM derived ORDER BY id",
        "SELECT id, TO_JSON(v), TYPEOF(v:a), v:origin FROM updated ORDER BY id",
        "SELECT COUNT(*), COUNT(DISTINCT v), COUNT(DISTINCT v:origin) FROM updated",
        "SELECT id, TO_JSON(latest_v), TO_JSON(origin) FROM latest ORDER BY id",
    };

    private Path dir;

    @BeforeEach
    public void setUp() throws IOException {
        dir = Files.createTempDirectory("shared_parts_");
        Files.createDirectories(dir.resolve("stages"));
        Files.createDirectories(dir.resolve("wal").resolve("stages"));
    }

    @AfterEach
    public void tearDown() {
        deleteRecursively(dir.toFile());
    }

    private static void deleteRecursively(final File file) {
        final File[] children = file.listFiles();
        if (children != null) {
            for (final File child : children) {
                deleteRecursively(child);
            }
        }
        file.delete();
    }

    /** A document's text: the same for the same seed, with parts drawn from a few that repeat. */
    private static List<String> documents(final long seed, final boolean strict, final int count) {
        final Random random = new Random(seed);
        final List<String> parts = new ArrayList<>();
        for (int part = 0; part < 12; part++) {
            parts.add(container(random, strict, 2, parts));
        }
        final List<String> documents = new ArrayList<>();
        for (int document = 0; document < count; document++) {
            final StringBuilder text = new StringBuilder("{");
            text.append("\"id\":\"doc-").append(document).append('"');
            text.append(",\"state\":").append(value(random, strict, 0, parts));
            text.append(",\"a\":").append(value(random, strict, 0, parts));
            text.append(",\"b\":").append(value(random, strict, 0, parts));
            text.append(",\"c\":").append(value(random, strict, 1, parts));
            text.append(",\"origin\":").append(random.nextInt(4) == 0 ? value(random, strict, 2, parts)
                : parts.get(random.nextInt(parts.size())));
            text.append(",\"scan\":").append(random.nextInt(3) == 0 ? container(random, strict, 2, parts)
                : "[" + parts.get(random.nextInt(4)) + "," + parts.get(random.nextInt(parts.size())) + "]");
            if (random.nextInt(5) == 0) {
                text.append(",\"B\":").append(value(random, strict, 1, parts));
            }
            if (random.nextInt(6) == 0) {
                text.append(",\"a b\":").append(value(random, strict, 1, parts));
            }
            documents.add(text.append('}').toString());
        }
        // Whole documents read twice, and a few that are no objects.
        documents.add(documents.get(0));
        documents.add(documents.get(3));
        documents.add(parts.get(0));
        documents.add("[" + parts.get(1) + "," + parts.get(1) + "]");
        documents.add("\"a text\"");
        documents.add("12.50");
        documents.add("{}");
        documents.add("[]");
        documents.add("null");
        return documents;
    }

    private static String container(final Random random, final boolean strict, final int depth,
                                    final List<String> parts) {
        final StringBuilder text = new StringBuilder();
        if (random.nextBoolean()) {
            text.append('{');
            final int members = random.nextInt(5);
            final List<String> named = new ArrayList<>();
            for (int member = 0; member < members; member++) {
                final String key = KEYS[random.nextInt(KEYS.length)];
                if (named.contains(key)) {
                    continue;
                }
                named.add(key);
                text.append(named.size() > 1 ? "," : "").append('"').append(key).append("\":")
                    .append(value(random, strict, depth - 1, parts));
            }
            return text.append('}').toString();
        }
        text.append('[');
        final int elements = random.nextInt(5);
        for (int element = 0; element < elements; element++) {
            text.append(element > 0 ? "," : "");
            if (!strict && random.nextInt(9) == 0) {
                // A hole: an element left out.
                continue;
            }
            text.append(!strict && random.nextInt(11) == 0 ? "undefined" : value(random, strict, depth - 1, parts));
        }
        return text.append(']').toString();
    }

    private static String value(final Random random, final boolean strict, final int depth,
                                final List<String> parts) {
        final int kind = random.nextInt(depth > 0 ? 12 : 8);
        if (kind < 2) {
            String number = NUMBERS[random.nextInt(NUMBERS.length)];
            while (strict && (number.startsWith("0x") || number.startsWith(".") || number.endsWith("."))) {
                number = NUMBERS[random.nextInt(NUMBERS.length)];
            }
            return number;
        }
        if (kind < 4) {
            return '"' + WORDS[random.nextInt(WORDS.length)] + '"';
        }
        if (kind == 4) {
            return "null";
        }
        if (kind == 5) {
            return random.nextBoolean() ? "true" : "false";
        }
        if (kind == 6) {
            final StringBuilder longText = new StringBuilder("\"");
            final int length = 50 + random.nextInt(120);
            for (int i = 0; i < length; i++) {
                longText.append((char) ('a' + (i * 7 + length) % 26));
            }
            return longText.append('"').toString();
        }
        if (kind == 7) {
            return String.valueOf(random.nextInt(4));
        }
        if (kind < 10 && !parts.isEmpty()) {
            return parts.get(random.nextInt(parts.size()));
        }
        return container(random, strict, depth, parts);
    }

    private static String literal(final String text) {
        return "'" + text.replace("\\", "\\\\").replace("'", "''") + "'";
    }

    /** A statement's answer: every cell with its class, or its refusal. */
    private static String answer(final DatabaseEngine engine, final String sql) {
        try {
            final ResultSet result = engine.executeQuery(sql);
            final StringBuilder out = new StringBuilder();
            for (final Row row : result.getRows()) {
                for (final Object value : row.getValues()) {
                    out.append(value == null ? "NULL" : value.getClass().getSimpleName() + ":" + value).append(" | ");
                }
                out.append('\n');
            }
            return out.toString();
        } catch (final RuntimeException refused) {
            return "REFUSED " + refused.getMessage();
        }
    }

    /** Loads the documents every way a document is kept, and changes some. Answers each load's outcome. */
    private List<String> load(final DatabaseEngine engine, final long seed) throws IOException {
        final List<String> outcomes = new ArrayList<>();
        engine.execute("CREATE DATABASE IF NOT EXISTS d");
        engine.execute("USE SCHEMA d.PUBLIC");
        engine.execute("CREATE WAREHOUSE IF NOT EXISTS parts_wh");
        engine.execute("CREATE OR REPLACE TABLE docs (id INT, v VARIANT)");
        final List<String> documents = documents(seed, false, 70);
        for (int id = 0; id < documents.size(); id++) {
            // Every third with keys named twice let through, which keeps the last of them.
            final String call = id % 3 == 0 ? "PARSE_JSON(" + literal(documents.get(id)) + ", 'd')"
                : "PARSE_JSON(" + literal(documents.get(id)) + ")";
            outcomes.add(answer(engine, "INSERT INTO docs SELECT " + id + ", " + call));
        }
        outcomes.add(answer(engine, "INSERT INTO docs SELECT 900, PARSE_JSON('{\"k\":1,\"k\":{\"x\":null},\"z\":[1,2]}', 'd')"));
        outcomes.add(answer(engine, "INSERT INTO docs SELECT 901, PARSE_JSON('{\"k\":2,\"k\":{\"x\":null},\"z\":[1,2]}', 'd')"));
        outcomes.add(answer(engine, "INSERT INTO docs SELECT 902, PARSE_JSON('{\"k\":1,\"k\":2}')"));
        final StringBuilder file = new StringBuilder();
        final List<String> strict = documents(seed + 1000, true, 40);
        for (final String document : strict) {
            file.append(document).append('\n');
        }
        final Path staged = dir.resolve("staged-" + seed + ".json");
        Files.write(staged, file.toString().getBytes(StandardCharsets.UTF_8));
        engine.execute("CREATE OR REPLACE STAGE parts_stage");
        engine.execute("CREATE OR REPLACE FILE FORMAT parts_json TYPE = JSON");
        outcomes.add(answer(engine, "PUT 'file://" + staged + "' @parts_stage AUTO_COMPRESS = FALSE OVERWRITE = TRUE"));
        engine.execute("CREATE OR REPLACE TABLE loaded (id INT, v VARIANT)");
        outcomes.add(answer(engine, """
            COPY INTO loaded (id, v) FROM (SELECT METADATA$FILE_ROW_NUMBER, $1 FROM @parts_stage)
            FILE_FORMAT = (FORMAT_NAME = parts_json)
            """));
        engine.execute("CREATE OR REPLACE TABLE whole (v VARIANT)");
        outcomes.add(answer(engine, "COPY INTO whole FROM @parts_stage FILE_FORMAT = (FORMAT_NAME = parts_json)"));
        outcomes.add(answer(engine, "SELECT TO_JSON($1), TYPEOF($1:a) FROM @parts_stage (FILE_FORMAT => 'parts_json')"));
        outcomes.add(answer(engine, "SELECT TO_JSON(v) FROM whole"));
        engine.execute("CREATE OR REPLACE TABLE derived AS SELECT id, v:origin AS part, v AS whole FROM docs");
        engine.execute("CREATE OR REPLACE TABLE updated AS SELECT * FROM docs");
        outcomes.add(answer(engine, "UPDATE updated SET v = OBJECT_INSERT(v, 'added', id) WHERE MOD(id, 7) = 0 AND IS_OBJECT(v)"));
        outcomes.add(answer(engine, """
            UPDATE updated SET v = OBJECT_INSERT(v, 'origin', OBJECT_INSERT(v:origin, 'state', 'changed', TRUE), TRUE)
            WHERE MOD(id, 7) = 1 AND IS_OBJECT(v:origin)
            """));
        outcomes.add(answer(engine, """
            UPDATE updated SET v = OBJECT_INSERT(v, 'scan', ARRAY_APPEND(v:scan, 'appended'), TRUE)
            WHERE MOD(id, 7) = 2 AND IS_ARRAY(v:scan)
            """));
        outcomes.add(answer(engine, "UPDATE updated SET v = OBJECT_DELETE(v, 'origin') WHERE MOD(id, 7) = 3 AND IS_OBJECT(v)"));
        outcomes.add(answer(engine, "DELETE FROM updated WHERE MOD(id, 7) = 4"));
        outcomes.add(answer(engine, """
            MERGE INTO updated u USING (SELECT id, v FROM docs WHERE MOD(id, 7) = 5) s ON u.id = s.id
            WHEN MATCHED THEN UPDATE SET v = ARRAY_CONSTRUCT(s.v:origin, s.v:scan)
            """));
        engine.execute("""
            CREATE OR REPLACE DYNAMIC TABLE latest TARGET_LAG = '1 day' WAREHOUSE = parts_wh AS
            SELECT id, v AS latest_v, v:origin AS origin FROM updated
            QUALIFY 1 = ROW_NUMBER() OVER (PARTITION BY v:id ORDER BY id DESC)
            """);
        outcomes.add(answer(engine, "UPDATE updated SET v = OBJECT_INSERT(v, 'again', 1) WHERE MOD(id, 7) = 6 AND IS_OBJECT(v)"));
        engine.execute("ALTER DYNAMIC TABLE latest REFRESH");
        return outcomes;
    }

    private static List<String> answers(final DatabaseEngine engine) {
        final List<String> answers = new ArrayList<>();
        for (final String query : QUERIES) {
            answers.add(answer(engine, query));
        }
        return answers;
    }

    private static void assertSame(final List<String> expected, final List<String> actual, final String what) {
        assertEquals(expected.size(), actual.size(), what);
        for (int i = 0; i < expected.size(); i++) {
            assertEquals(expected.get(i), actual.get(i), what + ", statement " + i
                + (expected.size() == QUERIES.length ? ": " + QUERIES[i] : ""));
        }
    }

    private List<List<String>> run(final boolean sharing, final long seed, final EngineConfig config)
            throws IOException {
        final boolean before = SharedObjects.sharing(sharing);
        final DatabaseEngine engine = config == null ? new DatabaseEngine() : new DatabaseEngine(config);
        try {
            final List<List<String>> result = new ArrayList<>();
            result.add(load(engine, seed));
            result.add(answers(engine));
            if (sharing) {
                assertTrue(sharedParts(engine, "DOCS") > 40, "parts shared: " + sharedParts(engine, "DOCS"));
                assertTrue(sharedParts(engine, "LOADED") > 30, "parts shared: " + sharedParts(engine, "LOADED"));
            } else {
                assertEquals(0, sharedParts(engine, "DOCS"));
                assertEquals(0, sharedParts(engine, "LOADED"));
            }
            return result;
        } finally {
            engine.shutdown();
            SharedObjects.sharing(before);
        }
    }

    /** How many of a table's documents hold a shared part directly under their top. */
    private static int sharedParts(final DatabaseEngine engine, final String table) {
        int shared = 0;
        for (final Row row : engine.getStorageEngine().getTableStorage("D.PUBLIC." + table).scan()) {
            final Object value = row.getValue(1);
            if (value instanceof VariantValue && ((VariantValue) value).node() != null) {
                final JsonNode node = ((VariantValue) value).node();
                if (SharedObjects.isShared(node) || SharedObjects.isShared(node.get("origin"))
                        || SharedObjects.isShared(node.get("scan"))) {
                    shared++;
                }
            }
        }
        return shared;
    }

    /** The shapes other tests' documents taught the engine leave no room for these documents' own. */
    @BeforeEach
    public void beginWithNoShapeLearned() {
        LearnedShapes.forget();
    }

    /** Documents whose keys follow one another in too many ways share fewer parts until the shapes are let go. */
    @Test
    public void theShapesLearnedBeforeDecideWhatIsShared() throws IOException {
        for (final String key : KEYS) {
            for (int i = 0; i < 16; i++) {
                JsonTypeHelper.parseLenient("{\"" + key + "\":1,\"other" + i + "\":2}");
            }
        }
        final JsonNode crowded = SharedObjects.kept(JsonTypeHelper.parseLenient("{\"id\":1,\"state\":\"x\"}"));
        assertFalse(SharedObjects.isShared(crowded), "the shape has no room for another key");
        LearnedShapes.forget();
        final JsonNode afresh = SharedObjects.kept(JsonTypeHelper.parseLenient("{\"id\":1,\"state\":\"x\"}"));
        assertTrue(SharedObjects.isShared(afresh));
        run(true, 1, null);
    }

    @Test
    public void everyStatementAnswersTheSameWithPartsSharedAndWithout() throws IOException {
        final StringBuilder refused = new StringBuilder();
        int cells = 0;
        for (long seed = 1; seed <= 4; seed++) {
            final List<List<String>> apart = run(false, seed, null);
            final List<List<String>> shared = run(true, seed, null);
            assertSame(apart.get(0), shared.get(0), "seed " + seed + " loads");
            assertSame(apart.get(1), shared.get(1), "seed " + seed);
            for (int i = 0; i < shared.get(1).size(); i++) {
                final String answer = shared.get(1).get(i);
                if (answer.startsWith("REFUSED")) {
                    refused.append("seed ").append(seed).append(": ").append(QUERIES[i]).append(" => ")
                        .append(answer).append('\n');
                }
                cells += answer.length();
            }
            for (final String outcome : shared.get(0)) {
                if (outcome.startsWith("REFUSED")) {
                    LOG.debug("seed {} load refused: {}", seed, outcome);
                }
            }
        }
        // The statements are answers to compare, not refusals: what is compared is large.
        assertEquals("", refused.toString());
        assertTrue(cells > 1_000_000, String.valueOf(cells));
    }

    private EngineConfig walConfig() {
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, dir.resolve("wal").resolve("wal.log").toString());
        return config;
    }

    @Test
    public void aRestartThatRunsTheStatementsAgainSharesThePartsAgain() {
        final boolean before = SharedObjects.sharing(true);
        try {
            final String check = "SELECT COUNT(*), COUNT(DISTINCT v), COUNT(DISTINCT v:origin), MAX(TO_JSON(v)) FROM d.PUBLIC.docs";
            final String expected;
            final DatabaseEngine engine = new DatabaseEngine(walConfig());
            try {
                engine.execute("CREATE DATABASE d");
                engine.execute("CREATE TABLE d.PUBLIC.docs (id INT, v VARIANT)");
                engine.execute("""
                    INSERT INTO d.PUBLIC.docs
                    SELECT SEQ4(), PARSE_JSON('{"id": ' || SEQ4() || ', "origin": {"ports": [22, 443], "vendor": "x"}}')
                    FROM TABLE(GENERATOR(ROWCOUNT => 12))
                    """);
                engine.execute("UPDATE d.PUBLIC.docs SET v = OBJECT_INSERT(v, 'seen', TRUE) WHERE id = 3");
                expected = answer(engine, check);
                // The row written to since holds a document built anew: its parts are its own.
                assertEquals(11, sharedParts(engine, "DOCS"));
            } finally {
                engine.shutdown();
            }
            final DatabaseEngine recovered = new DatabaseEngine(walConfig());
            try {
                assertTrue(recovered.getWalReplayFailures().isEmpty(),
                    String.valueOf(recovered.getWalReplayFailures()));
                final List<Row> rows = recovered.getStorageEngine().getTableStorage("D.PUBLIC.DOCS").scan();
                final JsonNode first = ((VariantValue) rows.get(0).getValue(1)).node().get("origin");
                int sharing = 0;
                for (final Row row : rows) {
                    final VariantValue document = (VariantValue) row.getValue(1);
                    assertTrue(document.holdsTreeAlone());
                    sharing += first == document.node().get("origin") ? 1 : 0;
                }
                assertEquals(11, sharing);
                assertEquals(expected, answer(recovered, check));
            } finally {
                recovered.shutdown();
            }
        } finally {
            SharedObjects.sharing(before);
        }
    }

    /**
     * The answers of an engine that keeps a log before it stops, after it started again from the log, after a
     * start from a snapshot, and after a document of that engine was changed and the change taken back.
     */
    private List<List<String>> restarted(final boolean sharing) throws Exception {
        final boolean before = SharedObjects.sharing(sharing);
        final Path home = dir.resolve(sharing ? "shared" : "apart");
        Files.createDirectories(home.resolve("stages"));
        final EngineConfig config = new EngineConfig();
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_ENABLED, "true");
        config.setProperty(EngineConfig.PROP_DURABILITY_WAL_FILE, home.resolve("wal.log").toString());
        final List<List<String>> answered = new ArrayList<>();
        try {
            final DatabaseEngine engine = new DatabaseEngine(config);
            try {
                load(engine, 7);
                answered.add(answers(engine));
            } finally {
                engine.shutdown();
            }
            final DatabaseEngine recovered = new DatabaseEngine(config);
            try {
                assertTrue(recovered.getWalReplayFailures().isEmpty(),
                    String.valueOf(recovered.getWalReplayFailures()));
                recovered.execute("USE SCHEMA d.PUBLIC");
                answered.add(answers(recovered));
            } finally {
                recovered.shutdown();
            }
            final DatabaseEngine saved = new DatabaseEngine();
            try {
                load(saved, 7);
                saved.checkpointStateTo(home.resolve("snapshot"));
            } finally {
                saved.shutdown();
            }
            final DatabaseEngine restored = new DatabaseEngine();
            try {
                restored.restoreStateFrom(home.resolve("snapshot"));
                restored.execute("USE SCHEMA d.PUBLIC");
                answered.add(answers(restored));
                // A document written to after the restart is built anew, and the others are as they were.
                restored.execute("UPDATE docs SET v = OBJECT_INSERT(v, 'after', 1) WHERE id = 5");
                restored.execute("UPDATE docs SET v = OBJECT_DELETE(v, 'after') WHERE id = 5");
                answered.add(answers(restored));
            } finally {
                restored.shutdown();
            }
            return answered;
        } finally {
            SharedObjects.sharing(before);
        }
    }

    @Test
    public void aRestartFromTheLogAndFromASnapshotAnswersTheSameWithPartsSharedAndWithout() throws Exception {
        final List<List<String>> apart = restarted(false);
        final List<List<String>> shared = restarted(true);
        final String[] moments = {"before the restart", "after the start from the log", "from the snapshot",
            "after a change taken back"};
        for (int moment = 0; moment < moments.length; moment++) {
            assertSame(apart.get(moment), shared.get(moment), moments[moment]);
        }
        // What the engine answered before it stopped is what a fresh engine answers, shared or not.
        assertSame(run(false, 7, null).get(1), shared.get(0), "against an engine that keeps no log");
    }
}
