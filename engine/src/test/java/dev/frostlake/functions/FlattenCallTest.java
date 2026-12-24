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
package dev.frostlake.functions;

import dev.frostlake.functions.table.Flatten;
import dev.frostlake.functions.table.FlattenCall;
import dev.frostlake.functions.table.FlattenRows;
import dev.frostlake.functions.table.InputRecordSequence;
import dev.frostlake.storage.Row;
import dev.frostlake.values.VariantValue;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A FLATTEN call whose arguments beside the INPUT are read once answers each input as a call made for that input
 * alone does: over generated documents - arrays and objects, nested, empty, with NULLs and holes - under every
 * combination of PATH, OUTER, RECURSIVE and MODE, one call serving them all in turn. The count of PATH texts built
 * anew is none for the first elements of an array that is the input itself.
 */
public class FlattenCallTest {

    private static final String[] DOCUMENTS = {
        "[1,2,3]", "[]", "{}", "{\"a\":1,\"b\":{\"c\":[1,2]},\"x y\":null}", "[null,\"a\",{\"k\":1},[1,[2]],\"\",2.5,true]",
        "[1,,2]", "[,]", "5", "\"text\"", "null", "{\"a\":{\"b\":[10,20]},\"k\":[1,[2,3]]}", "{\"a\":[],\"k\":{}}",
        "[[],{}]", "{\"a\":{\"b\":{\"c\":1}},\"k\":\"s\"}", "[[1,2],[3]]", "{\"0\":1,\"\":2,\"it's\":3}",
    };

    private static final String[] PATHS = {null, "", "a", "k", "a.b", "[0]", "['x y']"};

    private static final String[] MODES = {null, "BOTH", "ARRAY", "OBJECT", "array"};

    private static List<List<Object>> collected(final List<Row> rows) {
        final List<List<Object>> values = new ArrayList<>();
        for (final Row row : rows) {
            values.add(new ArrayList<>(row.getValues()));
        }
        return values;
    }

    private static FlattenRows into(final List<List<Object>> rows) {
        return new FlattenRows() {
            @Override
            public void add(final Long sequence, final String key, final String path, final Long index,
                            final Object value, final VariantValue container) {
                rows.add(new ArrayList<>(Arrays.asList(sequence, key, path, index, value, container)));
            }
        };
    }

    @Test
    public void oneCallAnswersEachInputAsACallOfItsOwnDoes() {
        final Flatten flatten = new Flatten();
        final Random random = new Random(11L);
        int compared = 0;
        for (final String path : PATHS) {
            for (final String mode : MODES) {
                for (int flags = 0; flags < 4; flags++) {
                    final Map<String, Object> arguments = new HashMap<>();
                    if (path != null) {
                        arguments.put("PATH", path);
                    }
                    if (mode != null) {
                        arguments.put("MODE", mode);
                    }
                    if ((flags & 1) != 0) {
                        arguments.put("OUTER", Boolean.TRUE);
                    }
                    if ((flags & 2) != 0) {
                        arguments.put("RECURSIVE", "true");
                    }
                    final FlattenCall call = FlattenCall.of(arguments, "FLATTEN");
                    for (int i = 0; i < DOCUMENTS.length; i++) {
                        final String document = DOCUMENTS[random.nextInt(DOCUMENTS.length)];
                        // A text with a hole is read as the function reads a text; the others also as a VARIANT.
                        final Object input = document.contains(",,") || document.contains("[,") || random.nextBoolean()
                            ? document : VariantValue.of(document);
                        final Map<String, Object> alone = new HashMap<>(arguments);
                        alone.put("INPUT", input);
                        final List<List<Object>> served = new ArrayList<>();
                        call.rows(input, into(served));
                        assertEquals(String.valueOf(collected(flatten.execute(alone).getRows())), String.valueOf(served),
                            document + " under " + arguments);
                        compared++;
                    }
                }
            }
        }
        assertEquals(PATHS.length * MODES.length * 4 * DOCUMENTS.length, compared);
    }

    @Test
    public void theRowsCarryTheNumberOfTheInputRecord() {
        final FlattenCall call = FlattenCall.of(new HashMap<String, Object>(), "FLATTEN");
        final List<List<Object>> rows = new ArrayList<>();
        call.rows(VariantValue.of("[7,8]"), Long.valueOf(41L), into(rows));
        final Long displaced = InputRecordSequence.begin(9L);
        try {
            call.rows(VariantValue.of("[7]"), into(rows));
        } finally {
            InputRecordSequence.end(displaced);
        }
        assertEquals("[[41, null, [0], 0, 7, [7,8]], [41, null, [1], 1, 8, [7,8]], [9, null, [0], 0, 7, [7]]]",
            String.valueOf(rows));
    }

    @Test
    public void thePathsOfAnArraysFirstElementsAreNotBuiltAnew() {
        final FlattenCall call = FlattenCall.of(new HashMap<String, Object>(), "FLATTEN");
        final StringBuilder wide = new StringBuilder("[");
        for (int i = 0; i < 300; i++) {
            wide.append(i == 0 ? "" : ",").append(i);
        }
        final List<List<Object>> rows = new ArrayList<>();
        final long inputs = FlattenCall.inputsAnswered();
        final long answered = FlattenCall.rowsAnswered();
        final long built = FlattenCall.pathsBuilt();
        call.rows(VariantValue.of(wide.append("]").toString()), into(rows));
        assertEquals(1, FlattenCall.inputsAnswered() - inputs);
        assertEquals(300, FlattenCall.rowsAnswered() - answered);
        assertEquals(300 - 256, FlattenCall.pathsBuilt() - built);
        for (int i = 0; i < 300; i++) {
            assertEquals("[" + i + "]", rows.get(i).get(2));
            assertEquals(Long.valueOf(i), rows.get(i).get(3));
        }
        // An object's members and what stands below the input's own elements have paths of their own.
        final long nested = FlattenCall.pathsBuilt();
        final Map<String, Object> recursive = new HashMap<>();
        recursive.put("RECURSIVE", Boolean.TRUE);
        rows.clear();
        FlattenCall.of(recursive, "FLATTEN").rows(VariantValue.of("[[1,2],{\"a\":3}]"), into(rows));
        assertEquals("[[0], [0][0], [0][1], [1], [1].a]", String.valueOf(Arrays.asList(rows.get(0).get(2),
            rows.get(1).get(2), rows.get(2).get(2), rows.get(3).get(2), rows.get(4).get(2))));
        assertEquals(3, FlattenCall.pathsBuilt() - nested);
    }

    @Test
    public void aPathThatCannotBeReadIsRefusedWhenTheCallIsRead() {
        final Map<String, Object> arguments = new HashMap<>();
        arguments.put("PATH", "a[");
        String refused = null;
        try {
            FlattenCall.of(arguments, "FLATTEN");
        } catch (final RuntimeException malformed) {
            refused = malformed.getMessage();
        }
        assertEquals("Bad compound object's field path name 'a[' in FLATTEN", refused);
    }
}
