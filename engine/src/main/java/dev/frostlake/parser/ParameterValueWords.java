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

package dev.frostlake.parser;

import dev.frostlake.executor.ContainerParameterCatalog;
import org.antlr.v4.runtime.Token;

import java.util.Locale;

/**
 * The words a parameter's value is written as, bare, that no value rule reads as a word of its own.
 *
 * <p>Two of the values the parameters document are reserved words, which name nothing and so are no word a value
 * rule takes. Each is a value only after the name of a parameter that documents it and that name's {@code =}, where
 * the lexer hands it to the parser as a token of its own:
 *
 * <pre>
 *   ALL   METRIC_LEVEL, AUTO_EVENT_LOGGING, ALLOWED_SPCS_WORKLOAD_TYPES, DISALLOWED_SPCS_WORKLOAD_TYPES
 *   ON    SQL_TRACE_QUERY_TEXT
 * </pre>
 *
 * After any other name the word stays the reserved word it is, and the syntax error it is wherever a value is read.
 * Which statement may set the parameter is not judged here: {@code ALTER TABLE t SET METRIC_LEVEL = ALL} reads its
 * value, and the table then refuses the parameter as it refuses it with any other value.
 *
 * <p>A routine's own parameters - the levels, and the switch beside them - take a plain word too, as a session's do:
 * {@code ALTER FUNCTION f(INT) SET LOG_LEVEL = WARN}. A word after any other name of a routine's SET list is refused
 * at the word.
 */
public final class ParameterValueWords {

    private static final String[] TAKE_ALL = {"METRIC_LEVEL", "AUTO_EVENT_LOGGING", "ALLOWED_SPCS_WORKLOAD_TYPES",
        "DISALLOWED_SPCS_WORKLOAD_TYPES"};

    private static final String[] TAKE_ON = {"SQL_TRACE_QUERY_TEXT"};

    /** The length of the shortest of the names, METRIC_LEVEL. */
    private static final int SHORTEST_NAME = 12;

    private ParameterValueWords() {
    }

    /**
     * Whether a word is the name of a parameter that documents a reserved word as a value.
     *
     * @param name the word, as written
     * @return whether it is one of the names above
     */
    public static boolean documentsAWord(final String name) {
        // The lexer asks this of every plain word it reads, and most are shorter than any of these names.
        return name.length() >= SHORTEST_NAME && (takes(TAKE_ALL, name) || takes(TAKE_ON, name));
    }

    /**
     * Whether a parameter documents a reserved word as a value.
     *
     * @param name     the parameter's name, as written
     * @param wordType the type of the token written after its {@code =}
     * @return whether the token is ALL or ON and the parameter takes it
     */
    public static boolean documents(final String name, final int wordType) {
        return wordType == FrostlakeLexer.ALL && takes(TAKE_ALL, name)
            || wordType == FrostlakeLexer.ON && takes(TAKE_ON, name);
    }

    private static boolean takes(final String[] takers, final String name) {
        for (final String taker : takers) {
            if (taker.equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a name is a parameter a routine lists, a function's or a procedure's.
     *
     * @param name the token written before the {@code =}
     * @return whether the name is an unquoted parameter name of a routine
     */
    public static boolean namesRoutineParameter(final Token name) {
        if (name == null) {
            return false;
        }
        final String folded = name.getText().toUpperCase(Locale.ROOT);
        return ContainerParameterCatalog.isFunctionParameter(folded)
            || ContainerParameterCatalog.isProcedureParameter(folded);
    }
}
