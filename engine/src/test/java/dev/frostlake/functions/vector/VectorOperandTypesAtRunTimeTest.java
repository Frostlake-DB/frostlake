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
package dev.frostlake.functions.vector;

import dev.frostlake.functions.scalar.vector.VectorFunctionHelper;
import dev.frostlake.types.VectorElementType;
import dev.frostlake.values.VectorValue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Two vectors whose types only their values tell: a pair function refuses a pair of different dimensions or element
 * types as the compilation error it is, as it does where the statement's compilation knew the types, naming no place.
 */
public class VectorOperandTypesAtRunTimeTest {

    private static VectorValue vector(final VectorElementType type, final double... elements) {
        return VectorValue.of(type, elements);
    }

    private static String refusal(final VectorValue left, final VectorValue right) {
        final List<Object> args = Arrays.<Object>asList(left, right);
        return assertThrows(RuntimeException.class, new Executable() {
            @Override
            public void execute() {
                VectorFunctionHelper.requireSameType("VECTOR_L2_DISTANCE", args, left, right);
            }
        }).getMessage();
    }

    @Test
    public void aPairOfDifferentTypesIsACompilationError() {
        assertEquals("SQL compilation error:\nInvalid argument types for function 'VECTOR_L2_DISTANCE': "
            + "(VECTOR(FLOAT, 3), VECTOR(FLOAT, 2))",
            refusal(vector(VectorElementType.FLOAT, 1, 2, 3), vector(VectorElementType.FLOAT, 1, 2)));
        assertEquals("SQL compilation error:\nInvalid argument types for function 'VECTOR_L2_DISTANCE': "
            + "(VECTOR(FLOAT, 3), VECTOR(INT, 3))",
            refusal(vector(VectorElementType.FLOAT, 1, 2, 3), vector(VectorElementType.INT, 1, 2, 3)));
    }

    @Test
    public void aPairOfOneTypePasses() {
        final VectorValue left = vector(VectorElementType.FLOAT, 1, 2, 3);
        final VectorValue right = vector(VectorElementType.FLOAT, 4, 5, 6);
        assertDoesNotThrow(new Executable() {
            @Override
            public void execute() {
                VectorFunctionHelper.requireSameType("VECTOR_L2_DISTANCE", Arrays.<Object>asList(left, right), left,
                    right);
            }
        });
    }
}
