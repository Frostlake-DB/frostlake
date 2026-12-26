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

import dev.frostlake.executor.QueryExecutor;
import dev.frostlake.executor.SqlCompilationError;
import dev.frostlake.executor.SqlIdentifiers;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.GrantNames;
import dev.frostlake.metastore.QualifiedName;
import dev.frostlake.metastore.model.DatabaseRole;
import dev.frostlake.metastore.model.Function;
import dev.frostlake.metastore.model.MaterializedView;
import dev.frostlake.metastore.model.Privilege;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Share;
import dev.frostlake.metastore.model.ShareGrantee;
import dev.frostlake.metastore.model.View;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * GRANT … TO SHARE and REVOKE … FROM SHARE: what a share may hold, as documented. A share holds USAGE on one
 * database and privileges on that database's objects, each kind by privileges of its own, and REFERENCE_USAGE on the
 * other databases its secure views read. A view or a function it takes is secure, unless the share was created with
 * SECURE_OBJECTS_ONLY = FALSE. Nothing of a database made from a share is shared again. The refusals' wording is the
 * engine's own.
 */
final class ShareGrants {

    /** The kinds a bulk GRANT to a share reaches, in one schema (documented). */
    private static final Set<String> BULK_KINDS = new HashSet<>(Arrays.asList("TABLE", "EXTERNAL_TABLE",
        "ICEBERG_TABLE", "DYNAMIC_TABLE", "VIEW"));

    private final Catalog catalog;
    private final QueryExecutor queryExecutor;

    /**
     * @param catalog       the catalog holding the account's shares
     * @param queryExecutor the executor, for the session's rights
     */
    ShareGrants(final Catalog catalog, final QueryExecutor queryExecutor) {
        this.catalog = catalog;
        this.queryExecutor = queryExecutor;
    }

    /**
     * The share a GRANT or a REVOKE names, which its owner alone changes; one that is not there is refused with the
     * account in its name (live-verified).
     *
     * @param name the share's canonical name
     * @return the share
     */
    Share owned(final String name) {
        final Share share = catalog.getShares().find(name);
        if (share == null) {
            throw missing(name);
        }
        AccountPrivileges.requireOwnership(queryExecutor, "SHARE", share);
        return share;
    }

    /**
     * The refusal of a share that is not there.
     *
     * @param name the share's canonical name
     * @return the refusal
     */
    RuntimeException missing(final String name) {
        return new RuntimeException(SqlCompilationError.doesNotExistAsSpelled("Share",
            DropCommandHandler.shareName(catalog.getAccountLocator(), name)));
    }

    /**
     * Grants privileges on one object to a share, each judged before any is recorded.
     *
     * @param share      the share
     * @param privileges the privileges, in their enumeration spelling
     * @param objectType the object's kind as privileges record it
     * @param recorded   the object's full name as privileges record it
     * @param grantor    the role the grant is recorded in the name of
     */
    void grant(final Share share, final List<String> privileges, final String objectType, final String recorded,
               final String grantor) {
        final String objectName = GrantNames.of(catalog, objectType, recorded);
        for (final String privilege : privileges) {
            requireShareable(share, privilege, objectType, objectName);
        }
        for (final String privilege : privileges) {
            if ("DATABASE".equals(objectType) && Privilege.USAGE.name().equals(privilege)) {
                forgetDroppedDatabase(share);
            }
            share.getGrantee().grantPrivilege(objectType, objectName, Privilege.valueOf(privilege), grantor);
        }
    }

    /** A dropped database's USAGE makes room for the next database's. */
    private void forgetDroppedDatabase(final Share share) {
        final String standing = share.getSharedDatabase();
        if (standing != null && !catalog.hasDatabaseExact(standing)) {
            share.getGrantee().revokePrivilege("DATABASE", standing, Privilege.USAGE);
        }
    }

    /**
     * Takes privileges on one object back from a share.
     *
     * @param share      the share
     * @param privileges the privileges, in their enumeration spelling
     * @param objectType the object's kind as privileges record it
     * @param recorded   the object's full name as privileges record it
     * @return how many were taken back
     */
    int revoke(final Share share, final List<String> privileges, final String objectType, final String recorded) {
        final String objectName = GrantNames.of(catalog, objectType, recorded);
        int taken = 0;
        for (final String privilege : privileges) {
            requireSharedPrivilege(privilege, objectType);
            final Privilege revoked = Privilege.valueOf(privilege);
            if (share.getGrantee().hasPrivilege(objectType, objectName, revoked)) {
                share.getGrantee().revokePrivilege(objectType, objectName, revoked);
                taken++;
            }
        }
        return taken;
    }

    /**
     * Refuses a bulk GRANT or REVOKE a share does not take: one of a whole database, of future objects, or of a kind
     * other than tables and - for a GRANT, where the share takes objects that are not secure - views.
     *
     * @param share      the share
     * @param objectKind the kind named, in the singular
     * @param schema     whether the scope is a schema
     * @param grants     whether the statement grants
     */
    static void requireBulk(final Share share, final String objectKind, final boolean schema, final boolean grants) {
        if (!schema) {
            throw refusal((grants ? "A share is granted" : "A share gives back")
                + " privileges on all objects of a kind in one schema, not in a database.");
        }
        if (!BULK_KINDS.contains(objectKind)) {
            throw refusal("Privileges on all " + words(objectKind) + " objects of a schema cannot be "
                + (grants ? "granted to" : "revoked from") + " a share.");
        }
        if ("VIEW".equals(objectKind) && share.isSecureObjectsOnly()) {
            throw refusal("Privileges on all views of a schema cannot be " + (grants ? "granted to" : "revoked from")
                + " share " + SqlIdentifiers.spellCanonical(share.getName())
                + ": it was not created with SECURE_OBJECTS_ONLY = FALSE.");
        }
    }

    /**
     * Grants a database role to a share: one of the database shared, or of any while the share holds none, that
     * holds no future grant (documented).
     *
     * @param share   the share
     * @param role    the database role
     * @param grantor the role that grants it
     */
    void grantDatabaseRole(final Share share, final DatabaseRole role, final String grantor) {
        if (!role.getFutureGrants().isEmpty()) {
            throw new RuntimeException(SqlCompilationError.of("Cannot share a database role with future grants to it."));
        }
        requireNotImported(role.getDatabase());
        final String shared = sharedDatabase(share);
        if (shared != null && !shared.equals(role.getDatabase())) {
            throw otherDatabase(share, shared);
        }
        share.getGrantee().grantDatabaseRole(role.getQualifiedName(), grantor);
    }

    /**
     * Refuses a future grant to a database role a share holds (documented).
     *
     * @param role the database role about to be granted a privilege on future objects
     */
    void requireNotShared(final DatabaseRole role) {
        for (final ShareGrantee grantee : catalog.shareGrantees()) {
            if (grantee.getDatabaseRoleGrants().containsKey(role.getQualifiedName())) {
                throw new RuntimeException(SqlCompilationError.of(
                    "Cannot grant future grants to a database role that is granted to a share."));
            }
        }
    }

    /**
     * The database a share shares, while it is there.
     *
     * @param share the share
     * @return its name, or null
     */
    String sharedDatabase(final Share share) {
        final String shared = share.getSharedDatabase();
        return shared != null && catalog.hasDatabaseExact(shared) ? shared : null;
    }

    private void requireShareable(final Share share, final String privilege, final String objectType,
                                  final String objectName) {
        requireSharedPrivilege(privilege, objectType);
        final String[] containers = GrantNames.containers(objectType, objectName);
        final String database = "DATABASE".equals(objectType) ? objectName : containers[0];
        requireNotImported(database);
        if (Privilege.REFERENCE_USAGE.name().equals(privilege)) {
            return;
        }
        final String shared = sharedDatabase(share);
        if ("DATABASE".equals(objectType)) {
            if (shared != null && !shared.equals(database)) {
                throw otherDatabase(share, shared);
            }
            return;
        }
        if (shared == null) {
            throw refusal("USAGE on database " + SqlIdentifiers.spellCanonical(database) + " is granted to share "
                + SqlIdentifiers.spellCanonical(share.getName()) + " before privileges on its objects.");
        }
        if (!shared.equals(database)) {
            throw otherDatabase(share, shared);
        }
        if (share.isSecureObjectsOnly() && !secure(objectType, objectName)) {
            throw refusal("Non-secure object can only be granted to shares with \"secure_objects_only\" property set to"
                + " false.");
        }
    }

    private static RuntimeException otherDatabase(final Share share, final String shared) {
        return refusal("Share " + SqlIdentifiers.spellCanonical(share.getName()) + " already shares database "
            + SqlIdentifiers.spellCanonical(shared) + ": a share holds USAGE on one database.");
    }

    /** Nothing of a database made from a share is shared again (documented). */
    private void requireNotImported(final String databaseName) {
        if (imported(catalog, "DATABASE", databaseName)) {
            throw refusal("Database " + SqlIdentifiers.spellCanonical(databaseName)
                + " was created from a share and cannot be shared.");
        }
    }

    /** Whether an object is secure, or of a kind that has no such distinction. */
    private boolean secure(final String objectType, final String objectName) {
        final boolean function = "FUNCTION".equals(objectType);
        if (!function && !"VIEW".equals(objectType) && !"MATERIALIZED_VIEW".equals(objectType)) {
            return true;
        }
        final Schema schema = catalog.resolveSchema(QualifiedName.join(GrantNames.containers(objectType, objectName)));
        if (function) {
            for (final Function overload : schema.getFunctions()) {
                if (objectName.equals(GrantNames.routine(schema, overload.getName(), overload.getParameters()))) {
                    return overload.isSecure();
                }
            }
            return true;
        }
        for (final View view : schema.getViews()) {
            if (objectName.equals(schema.qualifiedName(view.getName()))) {
                return view.isSecure();
            }
        }
        for (final MaterializedView view : schema.getMaterializedViews()) {
            if (objectName.equals(schema.qualifiedName(view.getName()))) {
                return view.isSecure();
            }
        }
        return true;
    }

    /** Refuses a privilege a share holds on no object of the kind (documented). */
    private static void requireSharedPrivilege(final String privilege, final String objectType) {
        if (!sharedPrivileges(objectType).contains(privilege)) {
            throw refusal("Privilege '" + words(privilege) + "' on an object of type '" + words(objectType)
                + "' cannot be granted to a share.");
        }
    }

    private static List<String> sharedPrivileges(final String objectType) {
        switch (objectType) {
            case "DATABASE":
                return Arrays.asList("USAGE", "REFERENCE_USAGE");
            case "SCHEMA":
            case "FUNCTION":
                return Arrays.asList("USAGE");
            case "SEMANTIC_VIEW":
                return Arrays.asList("REFERENCES", "SELECT");
            case "TABLE":
                return Arrays.asList("SELECT", "EVOLVE_SCHEMA");
            case "VIEW":
            case "MATERIALIZED_VIEW":
            case "DYNAMIC_TABLE":
                return Arrays.asList("SELECT");
            case "TAG":
                return Arrays.asList("READ");
            default:
                return new ArrayList<>();
        }
    }

    /**
     * Whether an object is a database made from a share, or in one.
     *
     * @param catalog    the catalog
     * @param objectType the object's kind as privileges record it
     * @param objectName the object's full name
     * @return whether it is
     */
    static boolean imported(final Catalog catalog, final String objectType, final String objectName) {
        final String[] containers = GrantNames.containers(objectType, objectName);
        final String name = "DATABASE".equals(objectType) ? objectName : containers.length == 0 ? null : containers[0];
        return name != null && catalog.hasDatabaseExact(name) && catalog.databaseExact(name).getSharedFrom() != null;
    }

    /**
     * Refuses every privilege but IMPORTED PRIVILEGES on a database made from a share, which stands for USAGE of it
     * (documented).
     *
     * @param objectType the object's kind as privileges record it
     * @param privileges the privileges written
     */
    static void requireImportedPrivileges(final String objectType, final List<String> privileges) {
        if (!"DATABASE".equals(objectType) || !privileges.equals(Arrays.asList("IMPORTED_PRIVILEGES"))) {
            throw refusal("Granting individual privileges on imported databases is not allowed. Use 'GRANT IMPORTED"
                + " PRIVILEGES' instead.");
        }
    }

    private static String words(final String joined) {
        return joined.replace('_', ' ');
    }

    private static RuntimeException refusal(final String sentence) {
        return new RuntimeException(SqlCompilationError.of(sentence));
    }
}
