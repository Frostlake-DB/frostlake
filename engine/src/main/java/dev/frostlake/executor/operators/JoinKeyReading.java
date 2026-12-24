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

package dev.frostlake.executor.operators;

/**
 * How the hash path reads one side's value of a join key into the bucket it falls in. Two columns of one kind bucket
 * as they are carried; an equality between two columns of different kinds is converted by the comparison, and each
 * side is then read into the value the comparison compares, so that two keys share a bucket whenever {@code =} finds
 * them equal (see {@link MixedJoinKeys}).
 */
public enum JoinKeyReading {

    /** The value as carried: the other side is of the same kind. */
    AS_CARRIED,

    /** A text beside a VARIANT, which compares as its text: the text itself, every character of it. */
    TEXT_BESIDE_VARIANT,

    /** A VARIANT beside a text: the text the VARIANT compares as. */
    VARIANT_BESIDE_TEXT,

    /** A number beside a VARIANT, which is compared as the VARIANT it would be: its value. */
    NUMBER_BESIDE_VARIANT,

    /** A VARIANT beside a number: the value of the number it holds, and apart from every number when it holds none. */
    VARIANT_BESIDE_NUMBER,

    /** A text beside a number, which reads it as a number: the value its digits spell. */
    TEXT_BESIDE_NUMBER,

    /** A number beside a text: its value. */
    NUMBER_BESIDE_TEXT
}
