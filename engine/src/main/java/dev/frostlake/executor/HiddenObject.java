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

package dev.frostlake.executor;

import dev.frostlake.metastore.GrantNames;
import dev.frostlake.security.SecurityManager;

import java.util.Locale;

/**
 * An object of a schema the session holds no privilege on at all, which it does not know to be there: a statement that
 * names it is refused in its own words for a missing object, {@code Table 'D.S.T' does not exist or not authorized.
 * Your primary role R must have at least one privilege granted on TABLE D.S.T.} (live-verified). A tag, a network rule,
 * a schema and a database are known to whoever reaches them, and so are the objects of the account (live-verified).
 */
public final class HiddenObject {

    private HiddenObject() {
    }

    /**
     * Whether an object is hidden from the session.
     *
     * @param security the session's rights, or null where none are checked
     * @param kind     the object's kind as privileges record it
     * @param recorded the object's name as privileges record it
     * @param owner    the role that owns it, or null when none is recorded
     * @return whether the session does not know it to be there
     */
    public static boolean hides(final SecurityManager security, final String kind, final String recorded,
                                final String owner) {
        return security != null && GrantNames.isSchemaLevel(kind) && !"TAG".equals(kind) && !"NETWORK_RULE".equals(kind)
            && !security.knowsObject(kind, recorded, owner);
    }

    /**
     * The refusal of a hidden object, by its kind and its name in full.
     *
     * @param kind     the object's kind as privileges record it
     * @param fullName the object's name in full
     * @return the refusal
     */
    public static PrivilegeRefusal refusal(final String kind, final String fullName) {
        return PrivilegeRefusal.hidden(SqlCompilationError.doesNotExist(noun(kind), fullName));
    }

    /**
     * The refusal of a hidden object found as a grant finds it. A routine is named without its argument types.
     *
     * @param object the object
     * @return the refusal
     */
    static PrivilegeRefusal refusal(final GrantedObject object) {
        final String kind = object.getKind();
        if ("FUNCTION".equals(kind) || "PROCEDURE".equals(kind)) {
            return PrivilegeRefusal.hidden(SqlCompilationError.doesNotExistAsSpelled(noun(kind),
                object.getName().substring(0, object.getName().lastIndexOf('('))));
        }
        return refusal(kind, object.getName());
    }

    /**
     * The noun a refusal of a missing object opens with: {@code File format} for FILE_FORMAT, and {@code Semantic
     * View} for a semantic view, as a statement over a missing one spells it.
     */
    private static String noun(final String kind) {
        if ("SEMANTIC_VIEW".equals(kind)) {
            return "Semantic View";
        }
        return kind.charAt(0) + kind.substring(1).toLowerCase(Locale.ROOT).replace('_', ' ');
    }
}
