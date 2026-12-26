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
import dev.frostlake.metastore.model.Privilege;
import dev.frostlake.parser.FrostlakeParser;

import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.tree.ParseTree;
import org.antlr.v4.runtime.tree.TerminalNode;

import java.util.Locale;

/**
 * The words a GRANT or a REVOKE names its privileges in. The parser reads any words after the first of one; words that
 * are no privilege's are a syntax error where they stop being one's, as an unknown first word is: {@code GRANT SELECT
 * TABLE ON …} at TABLE, {@code GRANT CREATE MASKING ON …} at ON.
 */
final class PrivilegeWords {

    private PrivilegeWords() {
    }

    /**
     * Refuses words that name no privilege, ahead of everything else the statement names.
     *
     * @param list the privileges, or null where the statement names none
     */
    static void require(final FrostlakeParser.PrivilegeListContext list) {
        if (list == null) {
            return;
        }
        for (final FrostlakeParser.PrivilegeContext privilege : list.privilege()) {
            if (privilege.privilegeLead() != null) {
                require(privilege);
            }
        }
    }

    private static void require(final FrostlakeParser.PrivilegeContext privilege) {
        final StringBuilder read = new StringBuilder();
        for (int i = 0; i < privilege.getChildCount(); i++) {
            read.append(i == 0 ? "" : "_").append(privilege.getChild(i).getText().toUpperCase(Locale.ROOT));
            if (!begins(read.toString())) {
                throw unexpected(firstTokenOf(privilege.getChild(i)));
            }
        }
        if (!isPrivilege(read.toString())) {
            throw unexpected(tokenAfter(privilege));
        }
    }

    private static boolean isPrivilege(final String name) {
        for (final Privilege privilege : Privilege.values()) {
            if (privilege.name().equals(name)) {
                return true;
            }
        }
        return false;
    }

    private static boolean begins(final String words) {
        for (final Privilege privilege : Privilege.values()) {
            if (privilege.name().equals(words) || privilege.name().startsWith(words + "_")) {
                return true;
            }
        }
        return false;
    }

    private static RuntimeException unexpected(final Token token) {
        return new RuntimeException(SqlCompilationError.of(ShowScopeRefusal.syntaxErrorAt(token, token.getText())));
    }

    private static Token firstTokenOf(final ParseTree tree) {
        return tree instanceof TerminalNode ? ((TerminalNode) tree).getSymbol() : ((ParserRuleContext) tree).getStart();
    }

    /** The token the statement goes on with after a part of it. */
    private static Token tokenAfter(final ParserRuleContext part) {
        ParserRuleContext within = part;
        while (within.getParent().getStop() == within.getStop()) {
            within = within.getParent();
        }
        final ParserRuleContext parent = within.getParent();
        return firstTokenOf(parent.getChild(parent.children.indexOf(within) + 1));
    }
}
