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

import dev.frostlake.executor.PrivilegeRefusal;
import dev.frostlake.executor.QueryExecutor;
import dev.frostlake.executor.SqlAccessControlError;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.SqlObject;
import dev.frostlake.metastore.model.Privilege;
import dev.frostlake.metastore.model.User;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.security.SecurityManager;

import java.util.Locale;

/**
 * The privileges a statement on the account or on a user asks: MODIFY on the account for ALTER ACCOUNT SET and
 * UNSET, CREATE USER on the account for CREATE USER, and MODIFY on the user for ALTER USER, which users altering
 * themselves need only for what they may not change on themselves (documented). Each is asked once the statement's
 * names and values are judged: a name or a value it refuses is refused first (live-verified).
 */
final class AccountPrivileges {

    private AccountPrivileges() {
    }

    /**
     * Refuses a statement whose session holds no such privilege on the account:
     * {@code Insufficient privileges to operate on account '<ACCOUNT>'. Your primary role R must have MODIFY granted
     * on ACCOUNT <ACCOUNT>.} (live-verified).
     *
     * @param queryExecutor the executor, for the session's rights
     * @param catalog       the catalog, for the account's name
     * @param privilege     the privilege the statement needs
     */
    static void requireOnAccount(final QueryExecutor queryExecutor, final Catalog catalog,
                                 final Privilege privilege) {
        final SecurityManager security = queryExecutor.getSecurityManager();
        if (security == null || security.holdsAccountPrivilege(privilege)) {
            return;
        }
        final String account = catalog.getAccountLocator();
        throw new PrivilegeRefusal(SqlAccessControlError.privilegeRequired("ACCOUNT", account,
            security.getSessionContext().getCurrentRole(), security.getSessionContext().isSecondaryRolesInUse(),
            privilege.name().replace('_', ' '), account));
    }

    /**
     * Refuses a DROP, a change or a replacement of a role or a user the session does not own: {@code Insufficient privileges to
     * operate on role 'R'. Your primary role X must have OWNERSHIP granted on ROLE R.}, as the ownership refusals of
     * the other kinds read (documented: dropping either takes its OWNERSHIP).
     *
     * @param queryExecutor the executor, for the session's rights
     * @param kind          ROLE or USER
     * @param name          the role's or the user's name
     * @param owner         its owner role, or null when none is recorded
     */
    static void requirePrincipalOwnership(final QueryExecutor queryExecutor, final String kind, final String name,
                                          final String owner) {
        requirePrincipalOwnership(queryExecutor, kind, name, name, owner);
    }

    /** As {@link #requirePrincipalOwnership(QueryExecutor, String, String, String)}, the name in full beside its own. */
    static void requirePrincipalOwnership(final QueryExecutor queryExecutor, final String kind, final String name,
                                          final String fullName, final String owner) {
        final SecurityManager security = queryExecutor.getSecurityManager();
        if (security == null || security.mayActAsPrincipalOwner(owner)) {
            return;
        }
        throw new RuntimeException(SqlAccessControlError.ownershipRequired(kind, name,
            security.getSessionContext().getCurrentRole(), fullName));
    }

    /**
     * Refuses what the account's administrators alone may do, which no privilege passes on: {@code Insufficient
     * privileges to operate on account '<ACCOUNT>'.}, no privilege named, as there is none to grant.
     *
     * @param queryExecutor the executor, for the session's rights
     * @param catalog       the catalog, for the account's name
     */
    static void requireAdministrator(final QueryExecutor queryExecutor, final Catalog catalog) {
        final SecurityManager security = queryExecutor.getSecurityManager();
        if (security == null || security.mayAdministerAccount()) {
            return;
        }
        throw new PrivilegeRefusal(SqlAccessControlError.insufficientPrivileges("account",
            catalog.getAccountLocator()));
    }

    /**
     * Refuses a change to an object of the account the session does not own, as the ownership refusals of the kinds
     * a schema holds read (see {@link QueryExecutor#requireOwnership}).
     *
     * @param queryExecutor the executor, for the session's rights
     * @param kind          the object's kind, its words joined by underscores
     * @param object        the object
     */
    static void requireOwnership(final QueryExecutor queryExecutor, final String kind, final SqlObject object) {
        requireOwnership(queryExecutor, kind, object, object.getName());
    }

    /** As {@link #requireOwnership(QueryExecutor, String, SqlObject)}, for a schema's object and its name in full. */
    static void requireOwnership(final QueryExecutor queryExecutor, final String kind, final SqlObject object,
                                 final String fullName) {
        final SecurityManager security = queryExecutor.getSecurityManager();
        if (security == null || security.actsAsOwner(object.getOwner())) {
            return;
        }
        throw new RuntimeException(SqlAccessControlError.ownershipRequired(kind, object.getName(),
            security.getSessionContext().getCurrentRole(), fullName));
    }

    /**
     * Refuses a change to an object of the account that needs a privilege on it the session does not hold.
     *
     * @param queryExecutor the executor, for the session's rights
     * @param privilege     the privilege the change needs
     * @param kind          the object's kind, its words joined by underscores
     * @param name          the object's name
     * @param owner         the role that owns it, or null when none is recorded
     */
    static void requireOnObject(final QueryExecutor queryExecutor, final Privilege privilege, final String kind,
                                final String name, final String owner) {
        final SecurityManager security = queryExecutor.getSecurityManager();
        if (security == null
                || security.holdsPrivilege(privilege, kind, name, owner)) {
            return;
        }
        throw new PrivilegeRefusal(SqlAccessControlError.privilegeRequired(kind, name,
            security.getSessionContext().getCurrentRole(), security.getSessionContext().isSecondaryRolesInUse(),
            privilege.name().replace('_', ' '), name));
    }

    /**
     * Refuses a change to a user that needs MODIFY on it, whoever the user is.
     *
     * @param queryExecutor the executor, for the session's rights
     * @param user          the user changed
     */
    static void requireModifyOnUser(final QueryExecutor queryExecutor, final User user) {
        final SecurityManager security = queryExecutor.getSecurityManager();
        if (security == null || security.mayModifyUser(user.getName(), user.getOwner())) {
            return;
        }
        throw modifyRequired(security, user);
    }

    private static PrivilegeRefusal modifyRequired(final SecurityManager security, final User user) {
        return new PrivilegeRefusal(SqlAccessControlError.privilegeRequired("USER", user.getName(),
            security.getSessionContext().getCurrentRole(), security.getSessionContext().isSecondaryRolesInUse(),
            "MODIFY", user.getName()));
    }

    /**
     * Refuses an ALTER USER the session may not make: {@code Insufficient privileges to operate on user 'U'. Your
     * primary role R must have MODIFY granted on USER U.} (live-verified). Users may change their own
     * DEFAULT_WAREHOUSE, DEFAULT_NAMESPACE and DEFAULT_ROLE and their session parameters' defaults without it
     * (documented).
     *
     * @param queryExecutor the executor, for the session's rights
     * @param user          the user altered
     * @param action        what the statement does to it
     */
    static void requireOnUser(final QueryExecutor queryExecutor, final User user,
                              final FrostlakeParser.UserActionContext action) {
        final SecurityManager security = queryExecutor.getSecurityManager();
        if (security == null || security.mayModifyUser(user.getName(), user.getOwner())) {
            return;
        }
        final String executing = security.getSessionContext().getExecutingUser();
        if (executing != null && executing.equals(user.getName().toUpperCase(Locale.ROOT)) && ownChange(action)) {
            return;
        }
        throw modifyRequired(security, user);
    }

    /**
     * Whether an ALTER USER changes only what users may change on themselves: it sets or unsets DEFAULT_WAREHOUSE,
     * DEFAULT_NAMESPACE, DEFAULT_ROLE and session parameters, and nothing else.
     */
    private static boolean ownChange(final FrostlakeParser.UserActionContext action) {
        if (action.SET() == null && action.UNSET() == null || action.COMMENT() != null) {
            return false;
        }
        for (final FrostlakeParser.UserPropertyContext property : action.userProperty()) {
            if (property.DEFAULT_WAREHOUSE() == null && property.DEFAULT_NAMESPACE() == null
                    && property.DEFAULT_ROLE() == null) {
                return false;
            }
        }
        for (final FrostlakeParser.UserPropertyAssignmentContext assignment : action.userPropertyAssignment()) {
            final FrostlakeParser.UserPropertyNameContext name = assignment.userPropertyName();
            if (name.DEFAULT_WAREHOUSE() == null && name.DEFAULT_NAMESPACE() == null && name.DEFAULT_ROLE() == null) {
                return false;
            }
        }
        for (final FrostlakeParser.UserUnsetPropertyContext unset : action.userUnsetProperty()) {
            final boolean ownProperty = unset.DEFAULT_WAREHOUSE() != null || unset.DEFAULT_NAMESPACE() != null
                || unset.DEFAULT_ROLE() != null;
            final boolean sessionParameter = unset.identifier() != null
                && ParameterRegistry.isSessionParameter(unset.getText().toUpperCase(Locale.ROOT));
            if (!ownProperty && !sessionParameter) {
                return false;
            }
        }
        return true;
    }
}
