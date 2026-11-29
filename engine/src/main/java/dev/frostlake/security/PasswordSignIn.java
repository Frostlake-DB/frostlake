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

import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.QualifiedName;
import dev.frostlake.metastore.model.Database;
import dev.frostlake.metastore.model.Privilege;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.User;

import java.util.Collections;

/**
 * A sign-in by name and password: who the name and the password stand for, and the roles the session of that user
 * starts with.
 */
public final class PasswordSignIn {

    private PasswordSignIn() {
    }

    /**
     * The user a login name and a password stand for. A login name is read in any case; a user with no password, or
     * a disabled one, signs in with none.
     *
     * @param catalog   the catalog holding the users
     * @param loginName the name given
     * @param password  the password given
     * @return the user, or null where the two stand for nobody
     */
    public static User userFor(final Catalog catalog, final String loginName, final String password) {
        if (loginName == null || loginName.isEmpty() || password == null || password.isEmpty()) {
            return null;
        }
        User named = null;
        for (final User user : catalog.getAllUsers()) {
            final String login = user.getLoginName() != null ? user.getLoginName() : user.getName();
            if (login.equalsIgnoreCase(loginName)) {
                named = user;
                break;
            }
        }
        // The comparison runs for a name nobody has too, so that the time an answer takes names no user.
        final boolean matches = PasswordHash.matches(named != null ? named.getPassword() : null, password);
        return named != null && named.hasPassword() && named.isEnabled() && matches ? named : null;
    }

    /**
     * Starts the roles of a session its user has just signed in to: the user's default role where there is one the
     * user may use, PUBLIC otherwise, and the secondary roles the user's DEFAULT_SECONDARY_ROLES names. The
     * session's settings are bound to the thread, and name the user.
     *
     * @param catalog the catalog holding the roles
     * @param context the security context the session's settings are bound to
     * @param user    the user who signed in
     */
    public static void startRoles(final Catalog catalog, final SessionContext context, final User user) {
        context.clearActiveRoles();
        final String wanted = user.getDefaultRole() == null ? null : catalog.resolveRoleName(user.getDefaultRole());
        final boolean usable = wanted != null && catalog.roleExistsExact(wanted) && catalog.mayActivate(wanted);
        context.setCurrentRole(usable ? wanted : "PUBLIC");
        catalog.useSecondaryRoles(user.getDefaultSecondaryRoles().contains("\"ALL\"")
            ? null : Collections.singletonList("NONE"));
    }

    /**
     * Whether a login's name is that of a user who is disabled: such a login is refused in its own words, whatever
     * password it gives (live-verified).
     *
     * @param catalog   the catalog holding the users
     * @param loginName the name the login gives
     * @return whether a disabled user answers to it
     */
    public static boolean isDisabled(final Catalog catalog, final String loginName) {
        if (loginName == null || loginName.isEmpty()) {
            return false;
        }
        for (final User user : catalog.getAllUsers()) {
            final String login = user.getLoginName() != null ? user.getLoginName() : user.getName();
            if (login.equalsIgnoreCase(loginName)) {
                return !user.isEnabled();
            }
        }
        return false;
    }

    /**
     * The warehouse a session its user has just signed in to starts in: the user's DEFAULT_WAREHOUSE, where a
     * warehouse of exactly that name is there and the session's roles may use it; a default that names none, or
     * one the roles hold no USAGE on, leaves the session in no warehouse (live-verified). The session's settings
     * are bound to the thread, its roles started.
     *
     * @param catalog  the catalog holding the warehouses
     * @param security the security manager, which answers for the session's roles
     * @param user     the user who signed in
     * @return the warehouse's name, or null for none
     */
    public static String startWarehouse(final Catalog catalog, final SecurityManager security, final User user) {
        final String named = user.getDefaultWarehouse();
        if (named == null || named.isEmpty() || !catalog.hasWarehouseExact(named)) {
            return null;
        }
        return security.holdsPrivilege(Privilege.USAGE, "WAREHOUSE", named, catalog.getWarehouseExact(named).getOwner())
            ? named : null;
    }

    /**
     * The database and schema a session its user has just signed in to starts in: the user's DEFAULT_NAMESPACE, a
     * database or a database and a schema. The database is taken where it is there and the session's roles may
     * use it, and the schema beside it likewise: a schema that is not there, or that the roles may not use,
     * leaves the session in the database with no schema, and a database that is not there or not theirs leaves
     * it nowhere. A namespace naming a database alone starts in that database with no schema, whether or not the
     * roles may use its PUBLIC schema (live-verified). A secondary role in use counts as the primary one does.
     *
     * @param catalog  the catalog holding the databases
     * @param security the security manager, which answers for the session's roles
     * @param user     the user who signed in
     * @return the database's and the schema's names, the schema's null for none, or null for nowhere
     */
    public static String[] startNamespace(final Catalog catalog, final SecurityManager security, final User user) {
        final String named = user.getDefaultNamespace();
        if (named == null || named.isEmpty()) {
            return null;
        }
        final QualifiedName parts = QualifiedName.parse(named);
        if (parts.size() < 1 || parts.size() > 2 || !catalog.hasDatabaseExact(parts.part(0))) {
            return null;
        }
        final Database database = catalog.databaseExact(parts.part(0));
        if (!security.holdsPrivilege(Privilege.USAGE, "DATABASE", database.getName(), database.getOwner())) {
            return null;
        }
        String schema = null;
        if (parts.size() == 2 && database.hasSchemaExact(parts.part(1))) {
            final Schema found = database.schemaExact(parts.part(1));
            if (security.holdsPrivilege(Privilege.USAGE, "SCHEMA",
                    QualifiedName.join(database.getName(), found.getName()), found.getOwner())) {
                schema = found.getName();
            }
        }
        return new String[] {database.getName(), schema};
    }
}
