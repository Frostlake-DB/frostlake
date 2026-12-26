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

package dev.frostlake.security;

import dev.frostlake.metastore.model.Role;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The rights one listing of objects is judged by, worked out once for all the objects it lists: the roles that reach
 * an object, the roles a privilege is held through, which containers those use, and whether they manage grants. They are the rights of the
 * statement that asks for the listing as it stood when the listing began (see SecurityManager#beginListing), and
 * stand only while the statement runs with the same rights - outside a procedure that runs with its owner's rights,
 * a restricted caller's body or a view's own query that began after it.
 */
public final class ListingRights {

    private final String executableOwner;
    private final boolean restricted;
    private final String rightsOwner;
    private Set<String> roles;
    private List<Role> holders;
    private final Map<String, Map<String, Boolean>> containerUse = new HashMap<>();
    private Boolean managesGrants;

    ListingRights(final String executableOwner, final boolean restricted, final String rightsOwner) {
        this.executableOwner = executableOwner;
        this.restricted = restricted;
        this.rightsOwner = rightsOwner;
    }

    /** Whether these are the rights a statement runs with now, given what decides them. */
    boolean standFor(final String executableOwner, final boolean restricted, final String rightsOwner) {
        return this.restricted == restricted && Objects.equals(this.executableOwner, executableOwner)
            && Objects.equals(this.rightsOwner, rightsOwner);
    }

    /** The roles that reach an object, or null before they are worked out. */
    Set<String> roles() {
        return roles;
    }

    void keepRoles(final Set<String> reaching) {
        this.roles = reaching;
    }

    /** The roles a privilege is held through, or null before they are worked out. */
    List<Role> holders() {
        return holders;
    }

    void keepHolders(final List<Role> through) {
        this.holders = through;
    }

    /** Whether the roles hold MANAGE GRANTS, or null before that is worked out. */
    Boolean managesGrants() {
        return managesGrants;
    }

    void keepManagesGrants(final boolean held) {
        this.managesGrants = Boolean.valueOf(held);
    }

    /** Whether the roles use a container, or null before that is worked out. */
    Boolean containerUse(final String containerType, final String containerName) {
        final Map<String, Boolean> ofType = containerUse.get(containerType);
        return ofType == null ? null : ofType.get(containerName);
    }

    void keepContainerUse(final String containerType, final String containerName, final boolean used) {
        Map<String, Boolean> ofType = containerUse.get(containerType);
        if (ofType == null) {
            ofType = new HashMap<>();
            containerUse.put(containerType, ofType);
        }
        ofType.put(containerName, Boolean.valueOf(used));
    }
}
