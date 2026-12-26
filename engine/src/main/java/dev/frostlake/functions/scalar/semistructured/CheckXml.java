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

import dev.frostlake.functions.ArrayArgumentKind;
import dev.frostlake.functions.BuiltInFunction;
import dev.frostlake.functions.scalar.conversion.BooleanWords;
import dev.frostlake.types.StringType;

import java.util.List;

/**
 * CHECK_XML(text [, disable_auto_convert]) — NULL when the input is NULL, empty, or a valid XML
 * document; otherwise the parse-error message (without the {@code Error parsing XML:} prefix
 * PARSE_XML uses). The optional second argument is the flag PARSE_XML takes: it cannot affect validity, but it has
 * to be one - a text that names neither TRUE nor FALSE is "Boolean value 'x' is not recognized" on the row, and an
 * argument typed as an ARRAY, an OBJECT, a BINARY or a date is refused by the call's types as the statement compiles.
 */
public class CheckXml extends BuiltInFunction {

    public CheckXml() { super("CHECK_XML", StringType.VARCHAR); }

    @Override
    public Object evaluate(final List<Object> args) {
        if (args.size() > 1 && args.get(1) instanceof CharSequence
                && BooleanWords.read(args.get(1).toString()) == null) {
            throw new RuntimeException("Boolean value '" + args.get(1) + "' is not recognized");
        }
        if (args.get(0) == null) return null;
        try {
            ParseXml.parseDocument(args.get(0).toString(), true);
            return null;
        } catch (final IllegalArgumentException e) {
            return e.getMessage();
        }
    }

    /** The second argument is a flag. */
    @Override
    public ArrayArgumentKind arrayArgumentKind(final int position) {
        return position == 1 ? ArrayArgumentKind.FLAG : null;
    }

    @Override
    public int getMinArgCount() { return 1; }
    @Override
    public int getMaxArgCount() { return 2; }
}
