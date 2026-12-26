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

package dev.frostlake.executor.commands;

import dev.frostlake.executor.SqlCompilationError;
import dev.frostlake.parser.FrostlakeParser;
import org.antlr.v4.runtime.ParserRuleContext;

import java.util.List;
import java.util.Locale;

/**
 * The values of a kind none of a stage's properties takes, at CREATE STAGE and ALTER STAGE … SET alike: NULL, and a
 * list of constants for a property written by its plain name (live-verified, but for a list given to a property other
 * than USE_PRIVATELINK_ENDPOINT).
 *
 * <pre>
 *   COMMENT = NULL, COPY_OPTIONS = NULL          taken, setting none
 *   FILE_FORMAT = NULL                           File format 'NULL' does not exist or not authorized.
 *   DIRECTORY = NULL                             Parameter for directory requires property list. …
 *   CREDENTIALS = NULL, ENCRYPTION = NULL        invalid value [Not a property list: NULL] for parameter '{1}'
 *   USE_PRIVATELINK_ENDPOINT = NULL              invalid value 'null' for property 'USE_PRIVATELINK_ENDPOINT'
 *   URL = NULL                                   invalid value [NULL] for parameter 'URL'
 *   FOO = NULL                                   invalid property 'FOO' for 'STAGE'
 * </pre>
 *
 * <p>ENDPOINT and STORAGE_INTEGRATION refuse it in URL's words, which is the engine's own answer.
 */
final class StageValueShapes {

    private StageValueShapes() {
    }

    /**
     * Refuses the first property given a value of such a kind.
     *
     * @param properties the statement's properties, each a name, an equals sign and its value
     */
    static void require(final List<? extends ParserRuleContext> properties) {
        for (final ParserRuleContext property : properties) {
            if (property.getToken(FrostlakeParser.NULL, 0) != null) {
                refuse(property.getStart().getText(), property.getToken(FrostlakeParser.NULL, 0).getText(), false);
            } else if (property.getRuleContext(FrostlakeParser.IdentifierContext.class, 0) != null
                    && property.getRuleContext(FrostlakeParser.ConstantListContext.class, 0) != null) {
                refuse(property.getStart().getText(), ListValues.CONSTANT_LIST, true);
            }
        }
    }

    /**
     * Refuses a property's value, or returns where the property takes it.
     *
     * @param written the property's name as written
     * @param value   the value as a refusal names it
     * @param list    whether it is a list, which a property not judged here refuses where it is read
     */
    private static void refuse(final String written, final String value, final boolean list) {
        final String name = written.toUpperCase(Locale.ROOT);
        switch (name) {
            case "COMMENT":
            case "COPY_OPTIONS":
                return;
            case "FILE_FORMAT":
                throw new RuntimeException(SqlCompilationError.doesNotExist("File format", value));
            case "DIRECTORY":
                StageDirectoryOptions.read(null, true);
                return;
            case "CREDENTIALS":
            case "ENCRYPTION":
                throw new RuntimeException(SqlCompilationError.invalidValueForParameter("Not a property list: " + value,
                    "{1}"));
            case CreateInfrastructureHandler.PRIVATE_LINK:
                if (list) {
                    return;
                }
                throw new RuntimeException(SqlCompilationError.invalidValueForProperty("null", name));
            case "URL":
            case StageEndpoint.PROPERTY:
            case "STORAGE_INTEGRATION":
                throw new RuntimeException(SqlCompilationError.invalidValueForParameter(value, name));
            default:
                throw ParameterRegistry.invalidProperty(written, "STAGE");
        }
    }
}
