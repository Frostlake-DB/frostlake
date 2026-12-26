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

package dev.frostlake.functions.scalar.semistructured;

import dev.frostlake.functions.BuiltInFunction;
import dev.frostlake.functions.SemiStructuredRejection;
import dev.frostlake.functions.aggregate.HllSketch;
import dev.frostlake.functions.scalar.ArrayFunctionHelper;
import dev.frostlake.types.BinaryType;

import java.util.List;

import tools.jackson.databind.JsonNode;

/**
 * {@code HLL_IMPORT(object)} — the BINARY state an exported OBJECT stands for, the other half of
 * {@code HLL_EXPORT}. The object carries its own precision, so a state exported ANYWHERE reads back here
 * and estimates from the registers it declares, at that precision. An object that is no exported state - no
 * precision a state is counted at, neither its dense registers nor its sparse ones, registers that do not fit the
 * precision, indices without a count each - is refused on the row.
 */
public class HllImport extends BuiltInFunction {

    private static final String NOT_A_STATE =
        "Invalid parameter value: HyperLogLog state. Reason: the object is no exported state";

    /** Registers the function as {@code HLL_IMPORT} returning BINARY. */
    public HllImport() {
        super("HLL_IMPORT", BinaryType.UNSIZED);
    }

    @Override
    public Object evaluate(final List<Object> args) {
        final Object exported = args.get(0);
        if (exported == null) {
            return null;
        }
        final JsonNode node = ArrayFunctionHelper.parseNode(exported);
        if (node == null || node.isNull()) {
            return null;
        }
        final JsonNode declared = node.get("precision");
        if (!node.isObject() || declared == null || !declared.isIntegralNumber()
                || !HllSketch.isPrecision(declared.asInt())) {
            throw new RuntimeException(NOT_A_STATE);
        }
        final int precision = declared.asInt();
        final byte[] registers = new byte[1 << precision];
        final JsonNode dense = node.get("dense");
        final JsonNode sparse = node.get("sparse");
        if (dense != null && dense.isArray() && sparse == null) {
            if (dense.size() != registers.length) {
                throw new RuntimeException(NOT_A_STATE);
            }
            for (int i = 0; i < registers.length; i++) {
                registers[i] = count(dense.get(i), precision);
            }
            return new HllSketch(precision, registers).toBinary();
        }
        final JsonNode indices = sparse != null && dense == null ? sparse.get("indices") : null;
        final JsonNode counts = indices != null ? sparse.get("maxLzCounts") : null;
        if (indices == null || !indices.isArray() || counts == null || !counts.isArray()
                || indices.size() != counts.size()) {
            throw new RuntimeException(NOT_A_STATE);
        }
        for (int i = 0; i < indices.size(); i++) {
            final JsonNode index = indices.get(i);
            if (!index.isIntegralNumber() || index.asLong() < 0 || index.asLong() >= registers.length) {
                throw new RuntimeException(NOT_A_STATE);
            }
            registers[index.asInt()] = count(counts.get(i), precision);
        }
        return new HllSketch(precision, registers).toBinary();
    }

    /** One register's count: a whole number no larger than a hash has bits left after the index. */
    private static byte count(final JsonNode count, final int precision) {
        if (!count.isIntegralNumber() || count.asLong() < 0 || count.asLong() > Long.SIZE - precision + 1) {
            throw new RuntimeException(NOT_A_STATE);
        }
        return (byte) count.asInt();
    }

    /**
     * A TEXT argument is no exported state and is refused by its type, where the account refuses it:
     * "Invalid argument types for function 'HLL_IMPORT': (VARCHAR(8))", positioned at the call.
     */
    @Override
    public SemiStructuredRejection textRejection(final int position) {
        return SemiStructuredRejection.ARGUMENT_TYPES;
    }

    @Override
    public int getMinArgCount() {
        return 1;
    }

    @Override
    public int getMaxArgCount() {
        return 1;
    }
}
