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

import dev.frostlake.executor.GrantedObject;
import dev.frostlake.executor.InformationSchemaGuard;
import dev.frostlake.executor.QueryExecutor;
import dev.frostlake.executor.SQLCommandVisitor;
import dev.frostlake.executor.SqlAccessControlError;
import dev.frostlake.executor.SqlCompilationError;
import dev.frostlake.executor.SqlIdentifiers;
import dev.frostlake.executor.StatementErrors;
import dev.frostlake.executor.UserLookup;
import dev.frostlake.executor.procedural.ProceduralException;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.GrantNames;
import dev.frostlake.metastore.QualifiedName;
import dev.frostlake.metastore.model.DatabaseRole;
import dev.frostlake.metastore.model.Function;
import dev.frostlake.metastore.model.Privilege;
import dev.frostlake.metastore.model.Procedure;
import dev.frostlake.metastore.model.Role;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Share;
import dev.frostlake.metastore.model.User;
import dev.frostlake.parser.FrostlakeLexer;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.security.GrantRefusal;
import dev.frostlake.security.SecurityManager;
import dev.frostlake.security.SessionContext;
import dev.frostlake.storage.ResultSet;

import org.antlr.v4.runtime.ParserRuleContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Handles {@code GRANT …} and {@code REVOKE …} statements, extracted verbatim from
 * {@link SQLCommandVisitor#visitGrantStatement} and {@link SQLCommandVisitor#visitRevokeStatement}.
 * The {@code visitSecurityStatement} router stays on the visitor and dispatches into
 * {@link #handleGrant} / {@link #handleRevoke}. Catalog mutations run against the injected
 * {@link Catalog}; grant-authority checks go through {@code queryExecutor.getSecurityManager()};
 * parse-text extraction ({@code getText}) is reached through the {@code visitor} back-reference so
 * its exact original behavior is preserved. The private {@link #privilegeName} helper moved along
 * with the two statement bodies (it was used only by them).
 */
public class GrantRevokeHandler implements CommandHandler {

    private static final Logger logger = LoggerFactory.getLogger(GrantRevokeHandler.class);

    /** The privileges ON ACCOUNT that create its shares, volumes, pools and groups (documented). */
    private static final List<String> ACCOUNT_CREATIONS = List.of("CREATE_COMPUTE_POOL", "CREATE_EXTERNAL_VOLUME",
        "CREATE_FAILOVER_GROUP", "CREATE_REPLICATION_GROUP", "CREATE_SHARE");

    private static final String OWNERSHIP_TO_USER = "SQL execution error: Cannot grant OWNERSHIP to users.";

    private final Catalog catalog;
    private final QueryExecutor queryExecutor;
    private final SQLCommandVisitor visitor;

    public GrantRevokeHandler(final Catalog catalog, final QueryExecutor queryExecutor,
                              final SQLCommandVisitor visitor) {
        this.catalog = catalog;
        this.queryExecutor = queryExecutor;
        this.visitor = visitor;
    }

    @Override
    public Catalog getCatalog() {
        return catalog;
    }

    @Override
    public QueryExecutor getQueryExecutor() {
        return queryExecutor;
    }

    private String principal(final FrostlakeParser.PrincipalNameContext name) {
        return PrincipalNames.of(name, queryExecutor);
    }

    /** The canonical parts of the object a statement names, an IDENTIFIER() reference resolved. */
    private String[] objectParts(final FrostlakeParser.GrantedObjectNameContext name) {
        if (name.wholeObjectName() == null) {
            // The word IDENTIFIER standing as the object's own name.
            return new String[] {name.getText().toUpperCase(Locale.ROOT)};
        }
        return queryExecutor.resolveWholeObjectNameParts(name.wholeObjectName());
    }

    /**
     * A database and a warehouse are named by one part: an IDENTIFIER() reference spelling a path names neither,
     * and is answered by the sentence that names nothing (live-verified).
     */
    private static void requireReferencedPath(final String objectType,
                                              final FrostlakeParser.GrantedObjectNameContext name,
                                              final String[] parts) {
        final boolean reference = name.wholeObjectName() != null
            && name.wholeObjectName().identifierArgument() != null;
        if (reference && parts.length > 1 && ("DATABASE".equals(objectType) || "WAREHOUSE".equals(objectType))) {
            throw new RuntimeException(SqlCompilationError.objectDoesNotExist());
        }
    }

    /** {@link #objectParts}, as one name. */
    private String objectText(final FrostlakeParser.GrantedObjectNameContext name) {
        if (name.wholeObjectName() == null) {
            return name.getText().toUpperCase(Locale.ROOT);
        }
        return queryExecutor.resolveWholeObjectName(name.wholeObjectName());
    }

    /** No privilege is granted on, or revoked from, INFORMATION_SCHEMA or one of its views (live-verified). */
    private void refuseSystemObject(final String writtenType, final String[] parts) {
        if ("TABLE".equals(writtenType) || "VIEW".equals(writtenType)) {
            InformationSchemaGuard.refuseWrite(catalog, parts);
        } else if ("SCHEMA".equals(writtenType)) {
            InformationSchemaGuard.refuseSchemaGrant(parts);
        }
    }

    public Object handleGrant(final FrostlakeParser.GrantStatementContext ctx) {
        try {
            PrivilegeWords.require(ctx.privilegeList());
            if (ctx.grantCaller() != null) {
                return new CallerGrantHandler(catalog, queryExecutor).grant(ctx.grantCaller());
            }
            if (ctx.ownedPrincipal() != null) {
                grantPrincipalOwnership(ctx);
                return null;
            }
            if (ctx.grantedUser() != null) {
                grantOnUser(ctx);
                return null;
            }
            final DatabaseRole databaseGrantee = ctx.databaseRoleGrantee() == null ? null
                : AccessControlHandler.databaseRole(catalog,
                    PrincipalNames.parts(ctx.databaseRoleGrantee().referencedName(), queryExecutor));
            final boolean grantOption = ctx.withGrantOption() != null;
            if (ctx.bulkObjectType() != null) {
                // GRANT privs ON ALL/FUTURE <types> IN DATABASE/SCHEMA/ACCOUNT <name> TO USER/ROLE/DATABASE ROLE target
                final boolean isFuture = ctx.FUTURE() != null;
                final String objectType = bulkWords(ctx.bulkObjectType());
                final String objectKind = singularKind(objectType);
                final FrostlakeParser.BulkScopeContext scope = ctx.bulkScope();
                final String scopeType = scope.DATABASE() != null ? "DATABASE"
                    : "SCHEMA";
                // The scope must exist before anything is granted in it (live-verified).
                final String[] scopeParts = PrincipalNames.parts(scope.referencedName(), queryExecutor);
                final String scopeName = AccessControlHandler.scopeName(catalog, scope.SCHEMA() != null, scopeParts);
                if (ctx.SHARE() != null) {
                    refuseGrantOption(grantOption);
                    return shareInBulk(principal(ctx.principalName(0)), ctx.privilegeList(), objectKind, scopeType,
                        scopeName, true);
                }
                if (scope.SCHEMA() != null) {
                    InformationSchemaGuard.refuseSchemaGrant(scopeParts);
                }
                if (!isFuture && "PIPE".equals(objectKind)) {
                    throw new RuntimeException(SqlCompilationError.of("Bulk grant on objects of type PIPE to "
                        + bulkGranteeKind(ctx.USER() != null, ctx.databaseRoleGrantee() != null) + " is restricted."));
                }
                final List<String> privileges = bulkPrivileges(ctx.privilegeList(), objectKind);
                final List<FrostlakeParser.PrincipalNameContext> ids = ctx.principalName();
                final String targetName = databaseGrantee != null ? databaseGrantee.getQualifiedName()
                    : ids != null && !ids.isEmpty() ? principal(ids.get(ids.size() - 1)) : "";
                final boolean isUser = ctx.USER() != null;
                if (databaseGrantee == null) {
                    requireGrantee(isUser, targetName);
                }
                final boolean ownership = rejectMisplacedOwnership(ctx.privilegeList(), ctx.currentGrants());
                if (ownership && isUser) {
                    throw new RuntimeException(OWNERSHIP_TO_USER);
                }
                if (isFuture && "ICEBERG_TABLE".equals(objectKind)) {
                    throw new RuntimeException(SqlCompilationError.of(
                        "Future grants on objects of type ICEBERG TABLE are not supported."));
                }
                if (isFuture && isUser) {
                    throw new RuntimeException(SqlCompilationError.of("Future grants to users are not supported."));
                }
                requireBulkAuthority(isFuture, objectKind, scopeType, scopeName,
                    ownership ? Collections.<String>emptyList() : privileges);
                if (ownership) {
                    requireManagedOwnershipGrantees(isFuture, objectType, objectKind, scopeType, scopeName,
                        databaseGrantee != null ? databaseGrantee : catalog.getRoleExact(targetName));
                }
                if (ownership && !isFuture && databaseGrantee == null) {
                    // The objects are counted before they change hands, as the privileges of a bulk grant are.
                    final int inScope = AccessControlHandler.objectsInScope(catalog, objectKind, scopeType, scopeName)
                        .size();
                    if (new OwnershipTransfer(catalog, queryExecutor)
                            .transferAll(objectType, scope.SCHEMA() != null, scopeParts, targetName,
                                ctx.currentGrants())) {
                        logger.trace("Transferred ownership of all {} in {} {} to {}", objectType, scopeType,
                            scopeName, targetName);
                        return objectsAffected(inScope);
                    }
                }
                if (isFuture) {
                    if (databaseGrantee != null) {
                        // A future grant is a grant on each object the scope will hold, so it is scoped as one: a
                        // database role takes none on another database's objects (see requireOwnDatabase).
                        requireOwnDatabase(databaseGrantee, scopeType, scopeName);
                    }
                    if (databaseGrantee != null) {
                        new ShareGrants(catalog, queryExecutor).requireNotShared(databaseGrantee);
                    }
                    final Role holder = databaseGrantee != null ? databaseGrantee : catalog.getRoleExact(targetName);
                    for (final String privilege : privileges) {
                        holder.addFutureGrant(objectKind, scopeType, scopeName, privilege, grantOption);
                    }
                } else {
                    // A bulk grant is a grant on each object it reaches (documented), each recorded in its owner's
                    // name as a grant naming the object is. A privilege the session may not grant on an object is
                    // passed over without a word, and the count is of the objects something was granted on: a
                    // role holding the grant option on one table of two grants on that one (live-verified).
                    final SecurityManager security = queryExecutor.getSecurityManager();
                    int affected = 0;
                    for (final Map.Entry<String, String> object : ownersInScope(objectKind, scopeType, scopeName)
                            .entrySet()) {
                        boolean granted = false;
                        for (final String privilege : privileges) {
                            if (security != null && !security.mayGrant(recordedKind(objectKind), object.getKey(),
                                    object.getValue(), privilege)) {
                                continue;
                            }
                            grantTo(databaseGrantee, isUser, targetName, privilege, recordedKind(objectKind),
                                object.getKey(), grantorFor(recordedKind(objectKind), object.getKey(),
                                object.getValue(), privilege), grantOption);
                            granted = true;
                        }
                        affected += granted ? 1 : 0;
                    }
                    logger.trace("Granted {} on ALL {} in {} {} to {}", privileges, objectType, scopeType, scopeName,
                        targetName);
                    return objectsAffected(affected);
                }
                logger.trace("Granted {} on {}{} in {} {} to {}", privileges,
                    isFuture ? "FUTURE " : "ALL ", objectType, scopeType, scopeName, targetName);

            } else if (ctx.privilegeList() == null && ctx.objectType() == null && ctx.globalPrivilegeList() == null
                    && databaseGrantee == null) {
                // GRANT ROLE role_name TO USER/ROLE target_name
                // identifiers: 0=role_name, 1=target_name
                final String roleName = principal(ctx.principalName(0));
                final String targetName2 = principal(ctx.principalName(1));

                if ("PUBLIC".equals(roleName)) {
                    // Every user and role holds PUBLIC already: the grant changes nothing, and says so once the
                    // grantee is found.
                    if (ctx.USER() != null) {
                        grantee(targetName2);
                    } else {
                        catalog.getRoleExact(targetName2);
                    }
                    return StatusResults.of("Granting role PUBLIC has no effect.  Every user and role has role PUBLIC"
                        + " implicitly granted.");
                }
                requireRoleAuthority(true, ctx.USER() != null, roleName, targetName2);
                if (ctx.USER() != null) {
                    catalog.grantRoleToUser(roleName, targetName2);
                    logger.trace("Granted role {} to user {}", roleName, targetName2);
                } else {
                    // Target is ROLE
                    catalog.grantRoleToRole(roleName, targetName2);
                    logger.trace("Granted role {} to role {}", roleName, targetName2);
                }

            } else if (ctx.globalPrivilegeList() != null) {
                // GRANT global_privileges TO ROLE role_name
                // identifiers: 0=role_name
                final String roleName = principal(ctx.principalName(0));
                final boolean isUser = ctx.USER() != null;
                if (isUser) {
                    // The user is looked up first, then a privilege that creates objects refused (live-verified).
                    requireGrantee(true, roleName);
                    final List<String> named = new ArrayList<>();
                    for (final FrostlakeParser.GlobalPrivilegeContext privCtx
                            : ctx.globalPrivilegeList().globalPrivilege()) {
                        named.add(privilegeName(privCtx));
                    }
                    refuseCreationToUser(named);
                }
                if (!managesGrants()) {
                    throw GrantRefusal.notGranted();
                }

                for (final FrostlakeParser.GlobalPrivilegeContext privCtx : ctx.globalPrivilegeList().globalPrivilege()) {
                    final String privilege = privilegeName(privCtx);
                    grantTo(null, isUser, roleName, privilege, "ACCOUNT", "ACCOUNT", null, grantOption);
                    logger.trace("Granted global privilege {} to {}", privilege, roleName);
                }

            } else if (ctx.ACCOUNT() != null) {
                // GRANT privileges ON ACCOUNT TO USER/ROLE target_name
                // identifiers: 0=target_name
                final String targetName = principal(ctx.principalName(0));
                final boolean isUser = ctx.USER() != null;
                // A privilege the list names that is none of the account's is refused before anything else; the
                // account's own privileges are read by the alternative before this one (live-verified).
                if (ctx.privilegeList().ALL() == null) {
                    final List<String> named = new ArrayList<>();
                    for (final FrostlakeParser.PrivilegeContext privCtx : ctx.privilegeList().privilege()) {
                        final String privilege = privilegeName(privCtx);
                        if (!ACCOUNT_CREATIONS.contains(privilege)) {
                            refuseNoAccountPrivilege(privilege);
                        }
                        named.add(privilege);
                    }
                    if (isUser) {
                        requireGrantee(true, targetName);
                        refuseCreationToUser(named);
                    }
                }
                if (!managesGrants()) {
                    throw GrantRefusal.notGranted();
                }

                if (ctx.privilegeList().ALL() != null) {
                    grantTo(null, isUser, targetName, "ALL", "ACCOUNT", "ACCOUNT", null, grantOption);
                } else {
                    for (final FrostlakeParser.PrivilegeContext privCtx : ctx.privilegeList().privilege()) {
                        grantTo(null, isUser, targetName, privilegeName(privCtx), "ACCOUNT", "ACCOUNT", null,
                            grantOption);
                    }
                }
                logger.trace("Granted privileges on ACCOUNT to {}", targetName);

            } else if (ctx.privilegeList() != null || ctx.OWNERSHIP() != null) {
                // GRANT privileges/OWNERSHIP ON object TO USER/ROLE/DATABASE ROLE target_name
                // identifiers: 0=target_name
                // An object named without its kind is a table or a view (live-verified).
                final String writtenType = ctx.objectType() == null ? "TABLE" : SecurableKinds.of(ctx.objectType());
                // A table or a view the current schema does not hold is looked for along the session's
                // SEARCH_PATH, and the grant is recorded on the one found there (live-verified).
                final boolean relation = "TABLE".equals(writtenType) || "VIEW".equals(writtenType)
                    || "MATERIALIZED_VIEW".equals(writtenType) || "DYNAMIC_TABLE".equals(writtenType)
                    || "EVENT_TABLE".equals(writtenType);
                // A grantee written as a reference is read before the object's own reference (live-verified).
                final String targetName = databaseGrantee != null ? databaseGrantee.getQualifiedName()
                    : granteeName(ctx);
                final String writtenName = objectText(ctx.grantedObjectName());
                final String objectName = relation ? queryExecutor.searchPathQualified(writtenName) : writtenName;
                final boolean isUser = ctx.USER() != null;
                final String[] parts = objectName.equals(writtenName)
                    ? objectParts(ctx.grantedObjectName()) : QualifiedName.parse(objectName).parts();
                requireReferencedPath(writtenType, ctx.grantedObjectName(), parts);
                final Integer arity = ctx.LPAREN() == null ? null
                    : Integer.valueOf(ctx.identifierList() == null ? 0 : ctx.identifierList().identifier().size());
                requireArgumentTypes(writtenType, parts, ctx.LPAREN() != null);
                requireTypeWords(writtenType, ctx.identifierList());
                // The object is found first, then the grantee, and only then is the grant itself judged
                // (live-verified).
                queryExecutor.requireSecurable(writtenType, parts, arity);
                refuseSystemObject(writtenType, parts);
                final String objectType = grantedKind(writtenType, parts);
                final List<String> writtenTypes = writtenArgumentTypes(ctx.LPAREN() != null, ctx.identifierList());
                queryExecutor.refuseHiddenSecurable(writtenType, objectType, parts, arity, writtenTypes);
                // A routine's privileges are each overload's own, under its signature (GrantNames.routine).
                final List<String> recordedNames = isRoutine(objectType)
                    ? queryExecutor.routineGrantNames(objectType, parts, writtenTypes)
                    : Collections.singletonList(recordedName(objectType, parts, arity, objectName));
                if (ctx.SHARE() != null) {
                    refuseGrantOption(grantOption);
                    shareOne(targetName, ctx.privilegeList(), objectType, recordedNames, objectName,
                        ownerOf(objectType, parts, arity, writtenTypes, objectName));
                    return null;
                }
                if (databaseGrantee == null) {
                    refuseUnmodelledGrantee(ctx);
                    requireGrantee(isUser, targetName);
                }
                final boolean ownership = ctx.OWNERSHIP() != null
                    || rejectMisplacedOwnership(ctx.privilegeList(), ctx.currentGrants());
                if (!ownership && ShareGrants.imported(catalog, objectType, recordedNames.get(0))) {
                    ShareGrants.requireImportedPrivileges(objectType, writtenPrivileges(ctx.privilegeList()));
                    grantTo(databaseGrantee, isUser, targetName, "USAGE", objectType, recordedNames.get(0),
                        ownerOf(objectType, parts, arity, writtenTypes, objectName), false);
                    return null;
                }

                // Only an owner / administrative role may grant privileges on an object.
                if (queryExecutor.getSecurityManager() != null) {
                    final String owner = ownerOf(objectType, parts, arity, writtenTypes, objectName);
                    final List<String> passedOn = ownership ? Collections.<String>emptyList()
                        : grantedPrivileges(ctx.privilegeList(), objectType);
                    for (final String recorded : recordedNames) {
                        queryExecutor.getSecurityManager().checkGrantAuthority(objectType,
                            isRoutine(objectType) ? recorded : objectName, owner, passedOn);
                    }
                }

                if (ownership && !isUser && queryExecutor.getSecurityManager() != null) {
                    queryExecutor.getSecurityManager().checkManagedOwnershipGrantee(
                        GrantNames.managedSchema(catalog, objectType, objectName),
                        objectType + " '" + recordedNames.get(0) + "'",
                        databaseGrantee != null ? databaseGrantee : catalog.getRoleExact(targetName));
                }
                if (ownership && databaseGrantee == null) {
                    // Ownership belongs to ROLES only. Live-verified on a real account:
                    // GRANT OWNERSHIP ON TABLE t TO USER u fails "SQL execution error: Cannot grant
                    // OWNERSHIP to users." while the same statement TO ROLE succeeds.
                    if (isUser) {
                        throw new RuntimeException(OWNERSHIP_TO_USER);
                    }
                    if (!new OwnershipTransfer(catalog, queryExecutor)
                            .transfer(objectType, parts, arity, objectName, targetName, ctx.currentGrants())) {
                        for (final String recorded : recordedNames) {
                            catalog.grantPrivilegeToRole("OWNERSHIP", objectType,
                                GrantNames.of(catalog, objectType, recorded), targetName);
                        }
                    }
                    logger.trace("Granted OWNERSHIP on {} {} to role {}", objectType, objectName, targetName);
                } else if (ownership && new OwnershipTransfer(catalog, queryExecutor)
                        .transfer(objectType, parts, arity, objectName, databaseGrantee, ctx.currentGrants())) {
                    // A database role owns what it is granted the ownership of, as an account role does.
                    logger.trace("Granted OWNERSHIP on {} {} to database role {}", objectType, objectName, targetName);
                } else {
                    // A grant on an object is recorded in its owner's name, whichever role runs it (live-verified),
                    // unless the session passes the privilege on through a grant option (see grantorFor).
                    final GrantedObject granted = queryExecutor.grantedObject(objectType, parts, arity, writtenTypes);
                    final String owner = granted != null && granted.getOwner() != null
                        && !granted.getOwner().isEmpty() ? granted.getOwner() : null;
                    for (final String recorded : recordedNames) {
                        if (ctx.privilegeList().ALL() != null) {
                            // GRANT ALL stores the EXPANSION, never an ALL marker — live-verified:
                            // SHOW GRANTS lists the individual privileges, revoking one leaves the
                            // rest, and OWNERSHIP is never part of the set. A type without a modeled
                            // vocabulary keeps the legacy ALL row.
                            for (final String privilege : allPrivilegesFor(objectType)) {
                                grantTo(databaseGrantee, isUser, targetName, privilege, objectType, recorded,
                                    grantorFor(objectType, recorded, owner, privilege), grantOption);
                            }
                        } else {
                            for (final FrostlakeParser.PrivilegeContext privCtx : ctx.privilegeList().privilege()) {
                                final String privilege = privilegeName(privCtx);
                                rejectInvalidPrivilegeForObjectType(privilege, objectType);
                                grantTo(databaseGrantee, isUser, targetName, privilege, objectType, recorded,
                                    grantorFor(objectType, recorded, owner, privilege), grantOption);
                            }
                        }
                    }
                    logger.trace("Granted privileges on {} {} to {}", objectType, objectName, targetName);
                }
            }

            return null;

        } catch (final Exception e) {
            if (e instanceof SecurityException) throw (SecurityException) e;
            if (e instanceof ProceduralException) throw (ProceduralException) e;
            throw StatementErrors.propagate(e);
        }
    }

    public Object handleRevoke(final FrostlakeParser.RevokeStatementContext ctx) {
        try {
            PrivilegeWords.require(ctx.privilegeList());
            if (ctx.revokeCaller() != null) {
                return new CallerGrantHandler(catalog, queryExecutor).revoke(ctx.revokeCaller());
            }
            if (ctx.ownedPrincipal() != null) {
                // A principal always has an owner too: its ownership is only transferred, once both are found.
                ownedPrincipalOf(ctx.ownedPrincipal());
                requireGrantee(ctx.USER() != null, principal(ctx.principalName(0)));
                throw new RuntimeException("SQL execution error: OWNERSHIP can only be transferred.");
            }
            if (ctx.grantedUser() != null) {
                return revokeOnUser(ctx);
            }
            final DatabaseRole databaseGrantee = ctx.databaseRoleGrantee() == null ? null
                : AccessControlHandler.databaseRole(catalog,
                    PrincipalNames.parts(ctx.databaseRoleGrantee().referencedName(), queryExecutor));
            final boolean optionOnly = ctx.grantOptionFor() != null;
            final boolean cascade = ctx.revokeMode() != null && ctx.revokeMode().CASCADE() != null;
            if (ctx.bulkObjectType() != null) {
                // REVOKE [GRANT OPTION FOR] privs ON ALL/FUTURE <types> IN <scope> FROM ROLE/DATABASE ROLE target
                final boolean isFuture = ctx.FUTURE() != null;
                final String objectKind = singularKind(bulkWords(ctx.bulkObjectType()));
                final FrostlakeParser.BulkScopeContext scope = ctx.bulkScope();
                final String scopeType = scope.DATABASE() != null ? "DATABASE"
                    : "SCHEMA";
                final String scopeName = AccessControlHandler.scopeName(catalog, scope.SCHEMA() != null,
                    PrincipalNames.parts(scope.referencedName(), queryExecutor));
                if (ctx.SHARE() != null) {
                    refuseGrantOption(optionOnly);
                    return shareInBulk(principal(ctx.principalName(0)), ctx.privilegeList(), objectKind, scopeType,
                        scopeName, false);
                }
                if (!isFuture && "PIPE".equals(objectKind)) {
                    throw new RuntimeException(SqlCompilationError.of("Bulk revoke on objects of type PIPE from "
                        + bulkGranteeKind(ctx.USER() != null, ctx.databaseRoleGrantee() != null) + " is restricted."));
                }
                final List<String> privileges = bulkPrivileges(ctx.privilegeList(), objectKind);
                final List<FrostlakeParser.PrincipalNameContext> ids = ctx.principalName();
                final String targetName = databaseGrantee != null ? databaseGrantee.getQualifiedName()
                    : ids != null && !ids.isEmpty() ? principal(ids.get(ids.size() - 1)) : "";
                final boolean isUser = ctx.USER() != null;
                if (databaseGrantee == null) {
                    requireGrantee(isUser, targetName);
                }
                if (isFuture) {
                    requireBulkAuthority(true, objectKind, scopeType, scopeName, Collections.<String>emptyList());
                    if (!isUser) {
                        final Role holder = databaseGrantee != null ? databaseGrantee
                            : catalog.getRoleExact(targetName);
                        for (final String privilege : privileges) {
                            holder.revokeFutureGrant(objectKind, scopeType, scopeName, privilege, optionOnly);
                        }
                    }
                } else {
                    final RevokeTally tally = new RevokeTally();
                    int affected = 0;
                    for (final String objectName : AccessControlHandler.objectsInScope(catalog, objectKind,
                            scopeType, scopeName)) {
                        boolean revoked = false;
                        for (final String privilege : privileges) {
                            revoked |= revokeFrom(databaseGrantee, isUser, targetName, privilege,
                                recordedKind(objectKind), objectName, optionOnly, cascade, tally) > 0;
                        }
                        affected += revoked ? 1 : 0;
                    }
                    tally.requireNoneSkipped();
                    return objectsAffected(affected);
                }

            } else if (ctx.privilegeList() == null && ctx.objectType() == null && ctx.globalPrivilegeList() == null
                    && databaseGrantee == null) {
                // REVOKE ROLE role_name FROM USER/ROLE target_name
                // identifiers: 0=role_name, 1=target_name
                final String roleName = principal(ctx.principalName(0));
                final String targetName = principal(ctx.principalName(1));
                requireRoleAuthority(false, ctx.USER() != null, roleName, targetName);

                if (ctx.USER() != null) {
                    catalog.revokeRoleFromUser(roleName, targetName);
                    logger.trace("Revoked role {} from user {}", roleName, targetName);
                } else {
                    // Target is ROLE
                    catalog.revokeRoleFromRole(roleName, targetName);
                    logger.trace("Revoked role {} from role {}", roleName, targetName);
                }

            } else if (ctx.globalPrivilegeList() != null) {
                // REVOKE global_privileges FROM ROLE role_name
                // identifiers: 0=role_name
                final String roleName = principal(ctx.principalName(0));
                final boolean isUser = ctx.USER() != null;
                if (isUser) {
                    requireGrantee(true, roleName);
                }
                if (!managesGrants()) {
                    throw GrantRefusal.notRevoked(isUser ? "USER" : "ROLE",
                        SqlIdentifiers.spellCanonical(roleName));
                }

                requireKnown(ctx.globalPrivilegeList().globalPrivilege());
                final RevokeTally tally = new RevokeTally();
                boolean revoked = false;
                for (final FrostlakeParser.GlobalPrivilegeContext privCtx
                        : ctx.globalPrivilegeList().globalPrivilege()) {
                    revoked |= revokeFrom(null, isUser, roleName, privilegeName(privCtx), "ACCOUNT", "ACCOUNT",
                        optionOnly, cascade, tally) > 0;
                }
                tally.requireNoneSkipped();
                return objectsAffected(revoked ? 1 : 0);

            } else if (ctx.ACCOUNT() != null) {
                // REVOKE privileges ON ACCOUNT FROM USER/ROLE target_name
                // identifiers: 0=target_name
                final String targetName = principal(ctx.principalName(0));
                final boolean isUser = ctx.USER() != null;
                if (!managesGrants()) {
                    throw GrantRefusal.notRevoked(isUser ? "USER" : "ROLE",
                        SqlIdentifiers.spellCanonical(targetName));
                }

                requireKnown(ctx.privilegeList().privilege());
                final RevokeTally tally = new RevokeTally();
                boolean revoked = false;
                if (ctx.privilegeList().ALL() != null) {
                    revoked = revokeFrom(null, isUser, targetName, "ALL", "ACCOUNT", "ACCOUNT", optionOnly, cascade,
                        tally) > 0;
                } else {
                    for (final FrostlakeParser.PrivilegeContext privCtx : ctx.privilegeList().privilege()) {
                        revoked |= revokeFrom(null, isUser, targetName, privilegeName(privCtx), "ACCOUNT", "ACCOUNT",
                            optionOnly, cascade, tally) > 0;
                    }
                }
                tally.requireNoneSkipped();
                return objectsAffected(revoked ? 1 : 0);

            } else if (ctx.privilegeList() != null || ctx.OWNERSHIP() != null) {
                // REVOKE privileges/OWNERSHIP ON object FROM USER/ROLE/DATABASE ROLE target_name
                // identifiers: 0=target_name
                // An object named without its kind is a table or a view (live-verified).
                final String writtenType = ctx.objectType() == null ? "TABLE" : SecurableKinds.of(ctx.objectType());
                final String targetName = databaseGrantee != null ? databaseGrantee.getQualifiedName()
                    : principal(ctx.principalName(0));
                final String objectName = objectText(ctx.grantedObjectName());
                final boolean isUser = ctx.USER() != null;
                final String[] parts = objectParts(ctx.grantedObjectName());
                requireReferencedPath(writtenType, ctx.grantedObjectName(), parts);
                final Integer arity = ctx.LPAREN() == null ? null
                    : Integer.valueOf(ctx.identifierList() == null ? 0 : ctx.identifierList().identifier().size());
                requireArgumentTypes(writtenType, parts, ctx.LPAREN() != null);
                requireTypeWords(writtenType, ctx.identifierList());
                // The object is found before the grantee or any authority is judged (live-verified).
                queryExecutor.requireSecurable(writtenType, parts, arity);
                refuseSystemObject(writtenType, parts);
                final String objectType = grantedKind(writtenType, parts);
                final List<String> writtenTypes = writtenArgumentTypes(ctx.LPAREN() != null, ctx.identifierList());
                queryExecutor.refuseHiddenSecurable(writtenType, objectType, parts, arity, writtenTypes);
                // A routine's privileges are each overload's own, under its signature (GrantNames.routine).
                final List<String> recordedNames = isRoutine(objectType)
                    ? queryExecutor.routineGrantNames(objectType, parts, writtenTypes)
                    : Collections.singletonList(recordedName(objectType, parts, arity, objectName));

                if (ctx.OWNERSHIP() != null || namesOwnership(ctx.privilegeList())) {
                    // An object always has an owner: live refuses to revoke it, once the grantee is found.
                    if (databaseGrantee == null) {
                        requireGrantee(isUser, targetName);
                    }
                    throw new RuntimeException("SQL execution error: OWNERSHIP can only be transferred.");
                }
                if (ctx.SHARE() != null) {
                    refuseGrantOption(optionOnly);
                    final ShareGrants shares = new ShareGrants(catalog, queryExecutor);
                    final Share share = shares.owned(targetName);
                    int unshared = 0;
                    for (final String recorded : recordedNames) {
                        unshared += shares.revoke(share, writtenPrivileges(ctx.privilegeList()), objectType, recorded);
                    }
                    return objectsAffected(unshared);
                }
                // A REVOKE naming its object counts every grant it took back: two for SELECT, INSERT, one for each
                // privilege ALL stands for that the grantee held, one for each grantor's instance of a privilege, and
                // one for each grant a CASCADE took with them (live-verified).
                requireKnown(ctx.privilegeList().privilege());
                final RevokeTally tally = new RevokeTally();
                if (ShareGrants.imported(catalog, objectType, recordedNames.get(0))) {
                    ShareGrants.requireImportedPrivileges(objectType, writtenPrivileges(ctx.privilegeList()));
                    return objectsAffected(revokeFrom(databaseGrantee, isUser, targetName, "USAGE", objectType,
                        recordedNames.get(0), optionOnly, cascade, tally));
                }
                int revoked = 0;
                for (final String recorded : recordedNames) {
                    if (ctx.privilegeList().ALL() != null) {
                        // REVOKE ALL removes the expanded set (and a legacy stored ALL marker),
                        // mirroring the grant-side expansion.
                        final List<String> allToRevoke = new ArrayList<>(allPrivilegesFor(objectType));
                        if (!allToRevoke.contains("ALL")) {
                            allToRevoke.add("ALL");
                        }
                        for (final String privilege : allToRevoke) {
                            revoked += revokeFrom(databaseGrantee, isUser, targetName, privilege, objectType,
                                recorded, optionOnly, cascade, tally);
                        }
                    } else {
                        for (final FrostlakeParser.PrivilegeContext privCtx : ctx.privilegeList().privilege()) {
                            revoked += revokeFrom(databaseGrantee, isUser, targetName, privilegeName(privCtx),
                                objectType, recorded, optionOnly, cascade, tally);
                        }
                    }
                }
                tally.requireNoneSkipped();
                logger.trace("Revoked privileges on {} {} from {}", objectType, objectName, targetName);
                return objectsAffected(revoked);
            }

            return null;

        } catch (final Exception e) {
            if (e instanceof SecurityException) throw (SecurityException) e;
            if (e instanceof ProceduralException) throw (ProceduralException) e;
            throw StatementErrors.propagate(e);
        }
    }

    /**
     * A routine is named with its argument types wherever a privilege on it is granted, revoked or listed:
     * routines overload, and the account refuses a bare name whether or not it has overloads, a procedure's in
     * the same words as a function's (live-verified).
     */
    static void requireArgumentTypes(final String objectType, final String[] parts, final boolean listWritten) {
        if (!listWritten && isRoutine(objectType)) {
            throw new RuntimeException("Argument types of function '" + parts[parts.length - 1]
                + "' must be specified.");
        }
    }

    /**
     * A routine's argument list names types. A plain word there is no type, and is refused as one before the
     * routine is looked for, the first such word in the order written: {@code GRANT USAGE ON FUNCTION f1(x)} is
     * {@code Unsupported data type 'X'.} (live-verified).
     */
    private static void requireTypeWords(final String objectType, final FrostlakeParser.IdentifierListContext types) {
        if (types == null || !isRoutine(objectType)) {
            return;
        }
        for (final FrostlakeParser.IdentifierContext type : types.identifier()) {
            final int token = type.getStart().getType();
            if (token == FrostlakeLexer.IDENTIFIER || token == FrostlakeLexer.QUOTED_IDENTIFIER) {
                throw new RuntimeException(SqlCompilationError.of(
                    "Unsupported data type '" + SqlIdentifiers.canonical(type) + "'."));
            }
        }
    }

    /**
     * The name a privilege on an object that is no routine is recorded under: the full name of the object the
     * statement's name reaches, as the catalog holds it, so that every spelling of one object keeps one set of
     * privileges. A kind with no object to look up keeps the name as written.
     */
    private String recordedName(final String objectType, final String[] parts, final Integer arity,
                                final String written) {
        try {
            final GrantedObject granted = queryExecutor.grantedObject(objectType, parts, arity, null);
            if (granted != null && granted.getName() != null) {
                return granted.getName();
            }
        } catch (final RuntimeException unresolved) {
            // The statement reports what it cannot find itself; the name stays as written until it does.
        }
        return written;
    }

    /** Whether privileges on this kind are an overload's own, recorded under its signature. */
    private static boolean isRoutine(final String objectType) {
        return "FUNCTION".equals(objectType) || "PROCEDURE".equals(objectType);
    }

    /**
     * The argument types a statement writes after a routine's name, as written, or null when it writes no argument
     * list at all.
     */
    private List<String> writtenArgumentTypes(final boolean listWritten,
                                              final FrostlakeParser.IdentifierListContext types) {
        if (!listWritten) {
            return null;
        }
        final List<String> written = new ArrayList<>();
        if (types != null) {
            for (final FrostlakeParser.IdentifierContext type : types.identifier()) {
                written.add(visitor.getText(type));
            }
        }
        return written;
    }

    /**
     * Grants one privilege on one object to a user, an account role or a database role, recording the grant
     * option when the grant carries one. A grantee already holding the privilege from another grantor takes this
     * grant as an instance of its own, listed and revoked apart from the other (documented, live-verified); the same
     * grantor's grant again changes nothing but the grant option it may add.
     *
     * @param databaseGrantee the database role granted to, or null for a user or an account role
     * @param grantor the role the grant is recorded in the name of, or null for the current role
     */
    private void grantTo(final DatabaseRole databaseGrantee, final boolean isUser, final String targetName,
                         final String privilege, final String objectType, final String written,
                         final String grantor, final boolean grantOption) {
        // Recorded under the object's resolved full name, never the spelling (GrantNames).
        final String objectName = GrantNames.of(catalog, objectType, written);
        if (databaseGrantee != null) {
            requireOwnDatabase(databaseGrantee, objectType, objectName);
        }
        final Privilege granted = Privilege.valueOf(privilege.toUpperCase(Locale.ROOT));
        final String recordedGrantor = grantor != null ? grantor : catalog.currentRoleForOwner();
        if (isUser) {
            final User user = catalog.getUserExact(targetName);
            catalog.grantPrivilegeToUser(privilege, objectType, objectName, targetName, recordedGrantor);
            // A user keeps the grant option as a role does (live-verified).
            if (grantOption) {
                user.setGrantOption(objectType, objectName, granted,
                    instanceGrantor(user.privilegeGrantors(objectType, objectName, granted), recordedGrantor), true);
            }
            return;
        }
        final Role holder = databaseGrantee != null ? databaseGrantee : catalog.getRoleExact(targetName);
        holder.grantPrivilege(objectType, objectName, granted, recordedGrantor);
        if (grantOption) {
            holder.setGrantOption(objectType, objectName, granted,
                instanceGrantor(holder.privilegeGrantors(objectType, objectName, granted), recordedGrantor), true);
        }
    }

    /**
     * The grantor an instance a grant just made is recorded under: the grant's own, or the one instance a grant
     * made with no grantor recorded stands as.
     */
    private static String instanceGrantor(final List<String> grantors, final String grantor) {
        return grantors.contains(grantor) || grantors.size() != 1 ? grantor : grantors.get(0);
    }

    /**
     * Refuses a privilege on an object outside a database role's own database: "Privileges on objects in one database
     * (such as tables or views) cannot be granted to database roles in another database", and they "must be scoped to
     * objects contained in the database where the role exists" (documented, "Access control considerations"). Such a
     * grant was recorded and honoured, so every role holding the database role read the other database. The refusal's
     * wording is the engine's own.
     *
     * @param role       the database role granted to
     * @param objectType the object's kind as privileges record it
     * @param objectName the object's full name as privileges record it
     */
    private static void requireOwnDatabase(final DatabaseRole role, final String objectType, final String objectName) {
        final String[] containers = GrantNames.containers(objectType, objectName);
        final String database = "DATABASE".equals(objectType) ? objectName
            : containers.length == 0 ? null : containers[0];
        if (database == null || !database.equals(role.getDatabase())) {
            throw new RuntimeException(SqlCompilationError.of("Privileges on objects of "
                + (database == null ? "the account" : "database " + database)
                + " cannot be granted to database role " + role.getQualifiedName() + "."));
        }
    }

    /**
     * The role a grant on an object is recorded in the name of: the object's owner, whichever role runs the GRANT
     * (live-verified), unless the session passes the privilege on through a grant option it holds - then its own
     * role's name, which the grant depends on (documented, see {@link DependentGrants}).
     */
    private String grantorFor(final String objectType, final String recorded, final String owner,
                              final String privilege) {
        final SecurityManager security = queryExecutor.getSecurityManager();
        final String passedOn = security == null ? null
            : security.grantOptionGrantor(objectType, recorded, owner, privilege);
        return passedOn != null ? passedOn : owner;
    }

    /**
     * A bulk statement is a GRANT or a REVOKE on each object it reaches, so each object asks the authority its own
     * statement would, every one before anything changes: a bulk OWNERSHIP grant, and a grant in a schema with managed
     * access. A bulk grant of other privileges passes over the objects it may not grant on instead. A future grant
     * asks MANAGE GRANTS, or the ownership of the schema when the schema has managed access.
     */
    private void requireBulkAuthority(final boolean future, final String objectKind, final String scopeType,
                                      final String scopeName, final List<String> privileges) {
        final SecurityManager security = queryExecutor.getSecurityManager();
        if (security == null) {
            return;
        }
        if (future) {
            final Schema schema = "SCHEMA".equals(scopeType)
                ? catalog.resolveSchema(QualifiedName.parse(scopeName)) : null;
            final boolean managed = schema != null && schema.isManagedAccess();
            if (!security.managesGrantsOf(managed ? "SCHEMA" : null, scopeName, managed ? schema.getOwner() : null)) {
                final SessionContext session = security.getSessionContext();
                throw new SecurityException(SqlAccessControlError.manageGrantsRequired(scopeType,
                    SqlIdentifiers.spellCanonical(QualifiedName.parse(scopeName).last()), session.getCurrentRole(),
                    session.isSecondaryRolesInUse(), catalog.getAccountLocator()));
            }
            return;
        }
        for (final Map.Entry<String, String> object : ownersInScope(objectKind, scopeType, scopeName).entrySet()) {
            // Privileges the session may not grant on an object are passed over when they are granted (see
            // handleGrant); OWNERSHIP and a schema with managed access are refused here.
            if (privileges.isEmpty() || GrantNames.managedSchema(catalog, objectKind, object.getKey()) != null) {
                security.checkGrantAuthority(objectKind, object.getKey(), object.getValue(), privileges);
            }
        }
    }

    /**
     * A bulk OWNERSHIP grant passes ownership only as a grant on each object would (see
     * {@link SecurityManager#checkManagedOwnershipGrantee}), every object asked before anything changes; a future one
     * in a schema WITH MANAGED ACCESS only to the schema's owner or a role granted to it (documented).
     */
    private void requireManagedOwnershipGrantees(final boolean future, final String objectType,
                                                 final String objectKind, final String scopeType,
                                                 final String scopeName, final Role grantee) {
        final SecurityManager security = queryExecutor.getSecurityManager();
        if (security == null) {
            return;
        }
        if (future) {
            if ("SCHEMA".equals(scopeType)) {
                security.checkManagedOwnershipGrantee(catalog.resolveSchema(QualifiedName.parse(scopeName)),
                    "future " + objectType + " in schema '" + scopeName + "'", grantee);
            }
            return;
        }
        for (final String name : ownersInScope(objectKind, scopeType, scopeName).keySet()) {
            security.checkManagedOwnershipGrantee(GrantNames.managedSchema(catalog, objectKind, name),
                objectKind + " '" + name + "'", grantee);
        }
    }

    /**
     * The role that owns each object a bulk statement reaches, by the name {@link AccessControlHandler#objectsInScope}
     * gives it: a routine's overloads each by their own signature.
     */
    private Map<String, String> ownersInScope(final String objectKind, final String scopeType,
                                              final String scopeName) {
        final Map<String, String> owners = new LinkedHashMap<>();
        if (!isRoutine(objectKind)) {
            for (final String name : AccessControlHandler.objectsInScope(catalog, objectKind, scopeType, scopeName)) {
                owners.put(name, ownerOf(recordedKind(objectKind), QualifiedName.parse(name).parts(), null, null, name));
            }
            return owners;
        }
        final List<Schema> schemas = new ArrayList<>();
        if ("DATABASE".equals(scopeType)) {
            schemas.addAll(catalog.databaseExact(scopeName).getAllSchemas());
        } else {
            schemas.add(catalog.resolveSchema(QualifiedName.parse(scopeName)));
        }
        for (final Schema schema : schemas) {
            if ("FUNCTION".equals(objectKind)) {
                for (final Function function : schema.getFunctions()) {
                    owners.put(GrantNames.routine(schema, function.getName(), function.getParameters()),
                        function.getOwner());
                }
            } else {
                for (final Procedure procedure : schema.getProcedures()) {
                    owners.put(GrantNames.routine(schema, procedure.getName(), procedure.getParameters()),
                        procedure.getOwner());
                }
            }
        }
        return owners;
    }

    /** The role that owns an object a statement names, found as its grants find it; null when none is recorded. */
    private String ownerOf(final String objectType, final String[] parts, final Integer arity,
                           final List<String> writtenTypes, final String objectName) {
        try {
            final GrantedObject granted = queryExecutor.grantedObject(objectType, parts, arity, writtenTypes);
            if (granted != null) {
                return granted.getOwner() == null || granted.getOwner().isEmpty() ? null : granted.getOwner();
            }
        } catch (final RuntimeException unresolved) {
            // A kind this cannot look up keeps the catalog's own answer below.
        }
        return catalog.getObjectOwnerRole(objectType.replace('_', ' '), objectName);
    }

    /** The privileges a GRANT naming its object passes on: ALL as the set it stands for on that kind. */
    private List<String> grantedPrivileges(final FrostlakeParser.PrivilegeListContext list, final String objectType) {
        final List<String> privileges = new ArrayList<>();
        if (list.ALL() != null) {
            privileges.addAll(allPrivilegesFor(objectType));
            return privileges;
        }
        for (final FrostlakeParser.PrivilegeContext privilege : list.privilege()) {
            privileges.add(privilegeName(privilege));
        }
        return privileges;
    }

    /**
     * GRANT ROLE and REVOKE ROLE are decided by the role's owner beside the roles that decide every grant; a system
     * role has no owner that decides it. The grantee is found first and the role then, as the statement finds them. A
     * GRANT and a REVOKE are refused each in its own words (see {@link GrantRefusal}).
     */
    private void requireRoleAuthority(final boolean grants, final boolean toUser, final String roleName,
                                      final String granteeName) {
        final SecurityManager security = queryExecutor.getSecurityManager();
        if (security == null) {
            return;
        }
        if (toUser) {
            grantee(granteeName);
        } else {
            catalog.getRoleExact(granteeName);
        }
        final Role role = catalog.getRoleExact(roleName);
        final String owner = catalog.isSystemRole(role.getName()) ? null : role.getOwner();
        if (!security.managesGrantsOf("ROLE", role.getName(), owner)) {
            throw grants ? GrantRefusal.notGranted()
                : GrantRefusal.notRevoked(toUser ? "USER" : "ROLE", SqlIdentifiers.spellCanonical(granteeName));
        }
    }

    /**
     * GRANT OWNERSHIP ON ROLE | USER | DATABASE ROLE: the principal passes to another role, which from then on decides
     * the principal's grants as its owner (documented). The principal is found first, then the role it passes to,
     * and only then is the move judged: the principal's owner may move it, and so may the roles that decide every
     * grant. Ownership never passes to a user. A role's own grants never block the move: COPY CURRENT GRANTS keeps
     * the roles granted to it, granted from then on by its new owner, REVOKE CURRENT GRANTS takes them back, and with
     * neither they stay as they are.
     */
    private void grantPrincipalOwnership(final FrostlakeParser.GrantStatementContext ctx) {
        final FrostlakeParser.OwnedPrincipalContext owned = ctx.ownedPrincipal();
        final Object principal = ownedPrincipalOf(owned);
        final User user = principal instanceof User ? (User) principal : null;
        final Role role = principal instanceof Role ? (Role) principal : null;
        final String kind = owned.USER() != null ? "USER" : owned.DATABASE() != null ? "DATABASE_ROLE" : "ROLE";
        final boolean toUser = ctx.USER() != null;
        final String targetName = principal(ctx.principalName(0));
        requireGrantee(toUser, targetName);
        final SecurityManager security = queryExecutor.getSecurityManager();
        if (security != null) {
            final String name = user != null ? user.getName() : role instanceof DatabaseRole
                ? ((DatabaseRole) role).getQualifiedName() : role.getName();
            final String owner = user != null ? user.getOwner()
                : catalog.isSystemRole(role.getName()) ? null : role.getOwner();
            if (!security.managesGrantsOf(kind, name, owner)) {
                throw GrantRefusal.notGranted();
            }
        }
        if (toUser) {
            throw new RuntimeException(OWNERSHIP_TO_USER);
        }
        final String newOwner = catalog.getRoleExact(targetName).getName();
        if (user != null) {
            user.setOwner(newOwner);
            return;
        }
        final FrostlakeParser.CurrentGrantsContext tail = ctx.currentGrants();
        if (tail != null) {
            for (final String child : new ArrayList<>(role.getGrantedRoles())) {
                if (tail.REVOKE_CURRENT_GRANTS() != null) {
                    role.revokeRole(child);
                } else {
                    role.grantRole(child, newOwner);
                }
            }
        }
        role.setOwner(newOwner);
    }

    /** The principal an OWNERSHIP grant or revoke names, found as a GRANT ROLE finds it: a User or a Role. */
    private Object ownedPrincipalOf(final FrostlakeParser.OwnedPrincipalContext owned) {
        if (owned.USER() != null) {
            return grantee(principal(owned.principalName()));
        }
        if (owned.DATABASE() != null) {
            return AccessControlHandler.databaseRole(catalog,
                PrincipalNames.parts(owned.referencedName(), queryExecutor));
        }
        return catalog.getRoleExact(principal(owned.principalName()));
    }

    /** A privilege on the account is granted and revoked by the roles that decide every grant alone. */
    private boolean managesGrants() {
        final SecurityManager security = queryExecutor.getSecurityManager();
        return security == null || security.managesGrantsOf(null, null, null);
    }

    /**
     * Revokes one privilege on one object from a user, an account role or a database role — or, with
     * {@code optionOnly}, only the grant option it carries. The grants the grantee passed on through an option it
     * loses depend on it (see {@link DependentGrants}). Each grantor's instance of the privilege is its own grant:
     * the session takes back the instances it may revoke - every one when it decides every grant, else those recorded
     * in the name of one of its roles (live-verified: an owner without MANAGE GRANTS revokes its own instance only).
     * Under RESTRICT an instance carrying the option the grantee's dependent grants stand on is skipped and counted in
     * the tally, the others revoked; under CASCADE the dependent grants go with it.
     *
     * @return how many grants were taken back, the dependent grants a CASCADE took included
     */
    private int revokeFrom(final DatabaseRole databaseGrantee, final boolean isUser, final String targetName,
                           final String privilege, final String objectType, final String written,
                           final boolean optionOnly, final boolean cascade, final RevokeTally tally) {
        final String objectName = GrantNames.of(catalog, objectType, written);
        final Privilege revoked = Privilege.valueOf(privilege.toUpperCase(Locale.ROOT));
        final SecurityManager security = queryExecutor.getSecurityManager();
        if (isUser) {
            final User user = catalog.getUserExact(targetName);
            int taken = 0;
            for (final String grantor : user.privilegeGrantors(objectType, objectName, revoked)) {
                if (security != null && !security.revokesGrant(objectType, objectName, grantor)) {
                    continue;
                }
                if (!optionOnly) {
                    user.revokePrivilegeGrantedBy(objectType, objectName, revoked, grantor);
                    taken++;
                } else if (user.hasGrantOption(objectType, objectName, revoked, grantor)) {
                    user.setGrantOption(objectType, objectName, revoked, grantor, false);
                    taken++;
                }
            }
            tally.revoked(taken);
            return taken;
        }
        final Role holder = databaseGrantee != null ? databaseGrantee : catalog.getRoleExact(targetName);
        final List<String> taken = new ArrayList<>();
        boolean keepsOption = false;
        for (final String grantor : holder.privilegeGrantors(objectType, objectName, revoked)) {
            final boolean option = holder.hasGrantOption(objectType, objectName, revoked, grantor);
            if ((security == null || security.revokesGrant(objectType, objectName, grantor))
                    && (!optionOnly || option)) {
                taken.add(grantor);
            } else if (option) {
                keepsOption = true;
            }
        }
        if (taken.isEmpty()) {
            return 0;
        }
        final DependentGrants dependents = new DependentGrants(catalog);
        final String owner = "ACCOUNT".equals(objectType) ? null : catalog.getObjectOwnerRole(objectType, objectName);
        final boolean losesOption = !keepsOption
            && dependents.losesOption(objectType, objectName, revoked, holder, owner);
        final boolean restricted = losesOption && !cascade && dependents.exist(objectType, objectName, revoked, holder);
        int count = 0;
        for (final String grantor : taken) {
            if (restricted && holder.hasGrantOption(objectType, objectName, revoked, grantor)) {
                tally.skip();
                continue;
            }
            if (optionOnly) {
                holder.setGrantOption(objectType, objectName, revoked, grantor, false);
            } else {
                holder.revokePrivilegeGrantedBy(objectType, objectName, revoked, grantor);
            }
            count++;
        }
        tally.revoked(count);
        if (losesOption && !restricted && !holder.hasGrantOption(objectType, objectName, revoked)) {
            count += dependents.revokeAll(objectType, objectName, revoked, holder);
        }
        return count;
    }

    /**
     * The sentence of a GRANT or REVOKE that reaches objects by the count: {@code Statement executed successfully.
     * N objects affected.} A bulk GRANT counts the objects in its scope, and a bulk REVOKE the objects it took a
     * privilege, or a grant option, back from; a REVOKE that names its object counts the privileges it took back.
     */
    private static ResultSet objectsAffected(final int count) {
        return StatusResults.of(StatusResults.EXECUTED + " " + count + " objects affected.");
    }

    /** A bulk grant's plural kind as one word: {@code DYNAMIC TABLES} is {@code DYNAMIC_TABLES}. */
    private static String bulkWords(final FrostlakeParser.BulkObjectTypeContext kind) {
        final StringBuilder words = new StringBuilder();
        for (int i = 0; i < kind.getChildCount(); i++) {
            if (i > 0) {
                words.append('_');
            }
            words.append(kind.getChild(i).getText().toUpperCase(Locale.ROOT));
        }
        return words.toString();
    }

    /** How a bulk statement's refusal names the kind of its grantee, in words: {@code DATABASE ROLE}. */
    private static String bulkGranteeKind(final boolean user, final boolean databaseRole) {
        return user ? "USER" : databaseRole ? "DATABASE ROLE" : "ROLE";
    }

    /** The singular kind a bulk grant's plural names: TABLES is TABLE, SCHEMAS is SCHEMA. */
    private static String singularKind(final String plural) {
        return plural.endsWith("S") ? plural.substring(0, plural.length() - 1) : plural;
    }

    /** The privileges a bulk grant names, ALL expanded to the kind's own set, each in its enumeration spelling. */
    private List<String> bulkPrivileges(final FrostlakeParser.PrivilegeListContext list, final String objectKind) {
        final List<String> privileges = new ArrayList<>();
        if (list.ALL() != null) {
            privileges.addAll(allPrivilegesFor(recordedKind(objectKind)));
            return privileges;
        }
        for (final FrostlakeParser.PrivilegeContext privilege : list.privilege()) {
            final String name = privilegeName(privilege);
            Privilege.valueOf(name);
            privileges.add(name);
        }
        return privileges;
    }

    /**
     * A grantee named without a principal name: ROLE written alone names a role called ROLE, and an application
     * role is named by its reference (live-verified).
     */
    private String granteeName(final FrostlakeParser.GrantStatementContext ctx) {
        if (!ctx.principalName().isEmpty()) {
            return principal(ctx.principalName(0));
        }
        if (ctx.APPLICATION() != null) {
            return applicationRoleName(ctx);
        }
        return "ROLE";
    }

    /** An application role's name, with the current database when its own is not written. */
    private String applicationRoleName(final FrostlakeParser.GrantStatementContext ctx) {
        final String[] parts = PrincipalNames.parts(ctx.referencedName(), queryExecutor);
        final String database = parts.length > 1 ? parts[0] : catalog.getCurrentDatabase();
        return QualifiedName.join(database, parts[parts.length - 1]);
    }

    /** The privileges a statement names, each in its enumeration spelling, ALL as itself. */
    private List<String> writtenPrivileges(final FrostlakeParser.PrivilegeListContext list) {
        final List<String> privileges = new ArrayList<>();
        if (list.ALL() != null) {
            privileges.add("ALL");
        }
        for (final FrostlakeParser.PrivilegeContext privilege : list.privilege()) {
            privileges.add(privilegeName(privilege));
        }
        return privileges;
    }

    /** A share passes no privilege on: neither its GRANT nor its REVOKE has a grant option (documented). */
    private static void refuseGrantOption(final boolean written) {
        if (written) {
            throw new RuntimeException(SqlCompilationError.of("A share takes no privilege with the grant option."));
        }
    }

    /**
     * GRANT … ON one object TO SHARE: the share is found, then the session's right to grant on the object and what a
     * share may hold are judged (see {@link ShareGrants}).
     */
    private void shareOne(final String shareName, final FrostlakeParser.PrivilegeListContext list,
                          final String objectType, final List<String> recordedNames, final String objectName,
                          final String owner) {
        final ShareGrants shares = new ShareGrants(catalog, queryExecutor);
        final Share share = shares.owned(shareName);
        final List<String> privileges = writtenPrivileges(list);
        for (final String recorded : recordedNames) {
            if (queryExecutor.getSecurityManager() != null) {
                queryExecutor.getSecurityManager().checkGrantAuthority(objectType,
                    isRoutine(objectType) ? recorded : objectName, owner, privileges);
            }
            shares.grant(share, privileges, objectType, recorded, owner != null ? owner
                : catalog.currentRoleForOwner());
        }
    }

    /** The kind a bulk grant's objects record their privileges under: an external or an Iceberg table's is TABLE. */
    private static String recordedKind(final String objectKind) {
        return "EXTERNAL_TABLE".equals(objectKind) || "ICEBERG_TABLE".equals(objectKind) ? "TABLE" : objectKind;
    }

    /**
     * GRANT and REVOKE … ON ALL objects of a kind IN SCHEMA, TO and FROM a share. As a bulk grant to a role does, it
     * passes over the objects the session may not grant on, and counts those it changed.
     */
    private ResultSet shareInBulk(final String shareName, final FrostlakeParser.PrivilegeListContext list,
                                  final String objectKind, final String scopeType, final String scopeName,
                                  final boolean grants) {
        final ShareGrants shares = new ShareGrants(catalog, queryExecutor);
        final Share share = shares.owned(shareName);
        ShareGrants.requireBulk(share, objectKind, "SCHEMA".equals(scopeType), grants);
        final String recordedKind = recordedKind(objectKind);
        final List<String> privileges = writtenPrivileges(list);
        final SecurityManager security = queryExecutor.getSecurityManager();
        int affected = 0;
        for (final String name : AccessControlHandler.objectsInScope(catalog, objectKind, scopeType, scopeName)) {
            if (!grants) {
                affected += shares.revoke(share, privileges, recordedKind, name) > 0 ? 1 : 0;
                continue;
            }
            final String owner = ownerOf(recordedKind, QualifiedName.parse(name).parts(), null, null, name);
            boolean may = true;
            for (final String privilege : privileges) {
                may &= security == null || security.mayGrant(recordedKind, name, owner, privilege);
            }
            if (may) {
                shares.grant(share, privileges, recordedKind, name, owner != null ? owner
                    : catalog.currentRoleForOwner());
                affected++;
            }
        }
        return objectsAffected(affected);
    }

    /**
     * An application role is a grantee no catalog object models, so a grant to one is refused as the account refuses
     * a grantee that is not there (live-verified).
     */
    private void refuseUnmodelledGrantee(final FrostlakeParser.GrantStatementContext ctx) {
        if (ctx.APPLICATION() != null) {
            throw new RuntimeException(SqlCompilationError.doesNotExist("Application role", applicationRoleName(ctx)));
        }
    }

    /** A grantee that does not exist is refused by its kind and name before anything about the grant. */
    private void requireGrantee(final boolean isUser, final String name) {
        if (isUser) {
            grantee(name);
        } else {
            catalog.getRoleExact(name);
        }
    }

    /** The user a grant or a revoke names, found as a statement over grants finds one (see {@link UserLookup}). */
    private User grantee(final String name) {
        return UserLookup.asking(catalog, queryExecutor.getSecurityManager(), name, Privilege.MANAGE_GRANTS);
    }

    /** The privileges a user is granted on by, which ALL stands for (live-verified). */
    private static final List<String> USER_PRIVILEGES = List.of("APPLY_AUTHENTICATION_POLICY", "APPLY_INGRESS_POLICY",
        "APPLY_PASSWORD_POLICY", "APPLY_SESSION_POLICY", "IMPERSONATE", "MODIFY_PROGRAMMATIC_AUTHENTICATION_METHODS",
        "MONITOR");

    /**
     * The privileges a GRANT or a REVOKE on a user names: its own, ALL standing for every one of them; any other is
     * refused, {@code Invalid object type 'USER' for privilege 'SELECT'.}, and OWNERSHIP only where it stands alone
     * (live-verified).
     */
    private static List<String> userPrivileges(final FrostlakeParser.PrivilegeListContext list) {
        if (list.ALL() != null) {
            return USER_PRIVILEGES;
        }
        rejectMisplacedOwnership(list, null);
        final List<String> named = new ArrayList<>();
        for (final FrostlakeParser.PrivilegeContext privCtx : list.privilege()) {
            final StringBuilder word = new StringBuilder();
            for (int i = 0; i < privCtx.getChildCount(); i++) {
                word.append(i > 0 ? "_" : "").append(privCtx.getChild(i).getText().toUpperCase(Locale.ROOT));
            }
            if (!USER_PRIVILEGES.contains(word.toString())) {
                throw new RuntimeException("SQL compilation error:\nInvalid object type 'USER' for privilege '"
                    + word.toString().replace('_', ' ') + "'.");
            }
            named.add(word.toString());
        }
        return named;
    }

    /** The user a GRANT or a REVOKE grants on, found as a statement over grants finds one (see {@link UserLookup}). */
    private User grantedUserOf(final FrostlakeParser.GrantedUserContext written) {
        return grantee(principal(written.principalName()));
    }

    /**
     * GRANT … ON USER: each privilege, once the user and the grantee are found, recorded in the name of the user's
     * owner as a grant on an object is.
     */
    private void grantOnUser(final FrostlakeParser.GrantStatementContext ctx) {
        final List<String> privileges = userPrivileges(ctx.privilegeList());
        final User user = grantedUserOf(ctx.grantedUser());
        final boolean isUser = ctx.USER() != null;
        final String targetName = principal(ctx.principalName(0));
        requireGrantee(isUser, targetName);
        if (queryExecutor.getSecurityManager() != null) {
            queryExecutor.getSecurityManager().checkGrantAuthority("USER", user.getName(), user.getOwner(),
                privileges);
        }
        for (final String privilege : privileges) {
            grantTo(null, isUser, targetName, privilege, "USER", user.getName(), user.getOwner(),
                ctx.withGrantOption() != null);
        }
        logger.trace("Granted {} on user {} to {}", privileges, user.getName(), targetName);
    }

    /** REVOKE … ON USER: counts every privilege it takes back, as a REVOKE naming its object does (live-verified). */
    private Object revokeOnUser(final FrostlakeParser.RevokeStatementContext ctx) {
        final List<String> privileges = userPrivileges(ctx.privilegeList());
        final User user = grantedUserOf(ctx.grantedUser());
        final boolean isUser = ctx.USER() != null;
        final String targetName = principal(ctx.principalName(0));
        requireGrantee(isUser, targetName);
        final boolean optionOnly = ctx.grantOptionFor() != null;
        final boolean cascade = ctx.revokeMode() != null && ctx.revokeMode().CASCADE() != null;
        final RevokeTally tally = new RevokeTally();
        int revoked = 0;
        for (final String privilege : privileges) {
            revoked += revokeFrom(null, isUser, targetName, privilege, "USER", user.getName(), optionOnly, cascade,
                tally);
        }
        tally.requireNoneSkipped();
        return objectsAffected(revoked);
    }

    /**
     * Refuses an account privilege that creates an object, granted to a user: a user owns no object outside its own
     * database (live-verified, CREATE DATABASE and CREATE ROLE alike).
     */
    private static void refuseCreationToUser(final List<String> privileges) {
        for (final String privilege : privileges) {
            if (privilege.startsWith("CREATE_")) {
                throw new RuntimeException("SQL execution error: Cannot grant object creation privileges to users: "
                    + "users cannot own objects outside their personal database. Use the personal database for "
                    + "creating user-owned objects.");
            }
        }
    }

    /**
     * Refuses a privilege ON ACCOUNT names that is none of the account's: {@code GRANT CREATE SCHEMA ON ACCOUNT} is
     * {@code Invalid object type 'ACCOUNT' for privilege 'CREATE SCHEMA'.} (live-verified).
     */
    private static void refuseNoAccountPrivilege(final String privilege) {
        throw new RuntimeException("SQL compilation error:\nInvalid object type 'ACCOUNT' for privilege '"
            + privilege.replace('_', ' ') + "'.");
    }

    /** Whether a privilege list names OWNERSHIP. */
    private static boolean namesOwnership(final FrostlakeParser.PrivilegeListContext list) {
        if (list == null || list.ALL() != null) {
            return false;
        }
        for (final FrostlakeParser.PrivilegeContext privilege : list.privilege()) {
            if (privilege.privilegeLead() != null && privilege.privilegeLead().OWNERSHIP() != null) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a grant transfers ownership, refusing the two misplacements live refuses: OWNERSHIP beside another
     * privilege, and a COPY or REVOKE CURRENT GRANTS tail on a grant of anything but OWNERSHIP, in the sentence live
     * uses for both tails (live-verified).
     *
     * @param list the privileges the grant names
     * @param tail its COPY or REVOKE CURRENT GRANTS tail, or null
     * @return true when the grant names OWNERSHIP alone
     */
    private static boolean rejectMisplacedOwnership(final FrostlakeParser.PrivilegeListContext list,
                                                    final FrostlakeParser.CurrentGrantsContext tail) {
        final boolean ownership = namesOwnership(list);
        if (ownership && list.privilege().size() > 1) {
            throw new RuntimeException("Cannot specify OWNERSHIP in privilege list.");
        }
        if (tail != null && !ownership) {
            throw new RuntimeException(SqlCompilationError.of(
                "Only OWNERSHIP grant command may specify REVOKE CURRENT GRANTS option."));
        }
        return ownership;
    }

    /**
     * The kind a grant is recorded under. A relation's grant belongs to the relation itself, whichever of
     * TABLE or VIEW the statement wrote: GRANT … ON VIEW t for a table t is the table's grant, listed by
     * SHOW GRANTS ON TABLE t and taken back by REVOKE … ON TABLE t, and a grant ON TABLE v for a view v
     * is the view's (live-verified). A grant ON TABLE or ON VIEW over a materialized view or a dynamic table is
     * recorded under that kind, where SHOW GRANTS ON and the privilege views read it; an event table's is the
     * table's, which SHOW GRANTS ON lists under its own kind. Every other kind is recorded as written.
     */
    private String grantedKind(final String writtenType, final String[] parts) {
        if ("EVENT_TABLE".equals(writtenType)) {
            return "TABLE";
        }
        if ("DYNAMIC_TABLE".equals(writtenType)) {
            return writtenType;
        }
        if (!"TABLE".equals(writtenType) && !"VIEW".equals(writtenType) && !"MATERIALIZED_VIEW".equals(writtenType)) {
            return writtenType;
        }
        if (!"MATERIALIZED_VIEW".equals(writtenType)) {
            final GrantedObject materializedOrDynamic = queryExecutor.materializedOrDynamic(parts);
            if (materializedOrDynamic != null) {
                return materializedOrDynamic.getKind();
            }
        }
        final GrantedObject granted = queryExecutor.grantedObject(writtenType, parts, null);
        return granted != null ? granted.getKind() : writtenType;
    }

    /**
     * Canonical enum name for a privilege parse node (a {@code privilege} or {@code globalPrivilege}
     * context). ANTLR's {@code getText()} concatenates child tokens with NO separator, so a
     * multi-word privilege like {@code CREATE VIEW} would collapse to "CREATEVIEW" and fail
     * {@code Privilege.valueOf(...)}; joining the child tokens with '_' yields the enum-matching
     * "CREATE_VIEW" (and "CREATE_MASKING_POLICY", "MONITOR_USAGE", …).
     */
    /**
     * Snowflake checks that a privilege is defined for the object type it is granted on. Live-verified
     * on a real account: {@code GRANT SELECT ON DATABASE d TO ROLE r} fails "Invalid object
     * type 'DATABASE' for privilege 'SELECT'", as do SELECT on SCHEMA and on WAREHOUSE, INSERT on
     * DATABASE and CREATE TABLE on DATABASE — while SELECT on TABLE / VIEW, USAGE on DATABASE / SCHEMA,
     * CREATE TABLE on SCHEMA, MODIFY on WAREHOUSE and GRANT ALL on DATABASE all succeed. Conversely
     * {@code GRANT USAGE ON TABLE t} fails "Invalid object type 'TABLE' for privilege 'USAGE'". A
     * database holds SCHEMAS, so CREATE SCHEMA ON DATABASE is legal while CREATE VIEW / CREATE TABLE ON
     * DATABASE are not. Only the pairs probed are enforced; anything else keeps passing.
     */
    private void rejectInvalidPrivilegeForObjectType(final String privilege, final String objectType) {
        final boolean rowPrivilege = "SELECT".equals(privilege) || "INSERT".equals(privilege)
            || "UPDATE".equals(privilege) || "DELETE".equals(privilege)
            || "TRUNCATE".equals(privilege) || "REFERENCES".equals(privilege);
        final boolean container = "DATABASE".equals(objectType) || "SCHEMA".equals(objectType)
            || "WAREHOUSE".equals(objectType);
        final boolean relation = "TABLE".equals(objectType) || "VIEW".equals(objectType);
        final boolean schemaLevelCreate = privilege.startsWith("CREATE_")
            && !"CREATE_SCHEMA".equals(privilege) && !"CREATE_DATABASE_ROLE".equals(privilege);
        if ((rowPrivilege && container)
                || ("USAGE".equals(privilege) && relation)
                || (schemaLevelCreate && "DATABASE".equals(objectType))
                || ("SELECT".equals(privilege) && "FILE_FORMAT".equals(objectType))) {
            // A relation is refused as a TABLE whichever keyword named it and whatever it is (live-verified).
            throw new RuntimeException("SQL compilation error:\nInvalid object type '" + (relation ? "TABLE" : objectType)
                + "' for privilege '" + privilege.replace('_', ' ') + "'.");
        }
        // DROP is no privilege of any object — dropping one takes its OWNERSHIP — so granting it is refused for
        // whatever it names, a table, a stream or a schema alike (live-verified).
        if ("DROP".equals(privilege)) {
            throw new RuntimeException("SQL compilation error:\nInvalid object type '" + (relation ? "TABLE" : objectType)
                + "' for privilege 'DROP'.");
        }
        // A share alone refers to a database that is not its own (documented).
        if ("REFERENCE_USAGE".equals(privilege)) {
            throw new RuntimeException(SqlCompilationError.of(
                "Privilege 'REFERENCE USAGE' cannot be granted to a role."));
        }
        // Which tables a warehouse keeps warm is a warehouse's alone to grant.
        if ("MANAGE_ATTACHED_TABLES".equals(privilege) && !"WAREHOUSE".equals(objectType)) {
            throw new RuntimeException("SQL compilation error:\nInvalid object type '" + (relation ? "TABLE" : objectType)
                + "' for privilege 'MANAGE ATTACHED TABLES'.");
        }
        // Live names a masking policy by the last word of its kind here.
        if ("SELECT".equals(privilege) && "MASKING_POLICY".equals(objectType)) {
            throw new RuntimeException("SQL compilation error:\nInvalid object type 'POLICY' for privilege 'SELECT'.");
        }
        // A network policy, a network rule, a policy, a contact and a secret each take a closed set, and name the
        // kind in the refusal as their grants record it — a password policy, like a masking policy, as POLICY.
        final List<String> securityObjectPrivileges = securityObjectPrivileges(objectType);
        if (securityObjectPrivileges != null && !securityObjectPrivileges.contains(privilege)) {
            throw new RuntimeException("SQL compilation error:\nInvalid object type '"
                + (objectType.endsWith("_POLICY") && !"NETWORK_POLICY".equals(objectType) ? "POLICY" : objectType)
                + "' for privilege '" + privilege.replace('_', ' ') + "'.");
        }
    }

    /**
     * The privileges a network policy, a network rule, a password, aggregation, authentication, join, packages,
     * projection, privacy or storage lifecycle policy, a semantic view, a contact, a secret, a compute pool, an external volume, an
     * integration or a task takes; null for another kind.
     */
    private static List<String> securityObjectPrivileges(final String objectType) {
        switch (objectType) {
            case "NETWORK_POLICY":
            case "NETWORK_RULE":
            case "EXTERNAL_VOLUME":
            case "INTEGRATION":
                return List.of("USAGE");
            case "PASSWORD_POLICY":
            case "AGGREGATION_POLICY":
            case "AUTHENTICATION_POLICY":
            case "JOIN_POLICY":
            case "PACKAGES_POLICY":
            case "PROJECTION_POLICY":
            case "PRIVACY_POLICY":
            case "STORAGE_LIFECYCLE_POLICY":
                return List.of("APPLY");
            case "SEMANTIC_VIEW":
                return List.of("MONITOR", "REFERENCES", "SELECT");
            case "CONTACT":
                return List.of("APPLY", "MODIFY");
            case "SECRET":
                return List.of("READ", "USAGE");
            case "COMPUTE_POOL":
                return List.of("MODIFY", "MONITOR", "OPERATE", "USAGE");
            case "TASK":
                // "Task privileges": APPLYBUDGET, MONITOR, OPERATE and OWNERSHIP (documented); the refusal's words
                // for a task are unmeasured on live.
                return List.of("APPLYBUDGET", "MONITOR", "OPERATE", "OWNERSHIP");
            default:
                return null;
        }
    }

    /**
     * The privileges {@code GRANT ALL} expands to for one securable type, as the account lists them after the grant:
     * SHOW GRANTS names each one, revoking one leaves the rest, REVOKE ALL clears them, and OWNERSHIP is never among
     * them. The account adds privileges over time, so each list is its measured state (live-verified); a type not
     * measured keeps its documented set, and an unmapped one the legacy single ALL row.
     */
    private List<String> allPrivilegesFor(final String objectType) {
        switch (objectType) {
            case "TABLE":
            case "MATERIALIZED_VIEW":
                return List.of("APPLY_COMMENT", "APPLYBUDGET", "DELETE", "DELETE_ERROR_TABLE", "EVOLVE_SCHEMA",
                    "INSERT", "REBUILD", "REFERENCES", "SELECT", "SELECT_ERROR_TABLE", "TRUNCATE", "UPDATE");
            case "DYNAMIC_TABLE":
                return List.of("MONITOR", "OPERATE", "SELECT");
            case "VIEW":
                return List.of("APPLY_COMMENT", "APPLYBUDGET", "DELETE", "DELETE_ERROR_TABLE", "EVOLVE_SCHEMA",
                    "INSERT", "REBUILD", "REFERENCES", "SELECT", "SELECT_ERROR_TABLE", "TRUNCATE", "UPDATE",
                    "VIEW_EXPANDED_QUERY_PROFILE");
            case "SCHEMA":
                return List.of("ADD_SEARCH_OPTIMIZATION", "ADD_SEMANTIC_VIEW_MATERIALIZATION", "APPLY_COMMENT",
                    "APPLYBUDGET", "CREATE_AGENT", "CREATE_AGENT_TASK", "CREATE_AGGREGATION_POLICY", "CREATE_ALERT",
                    "CREATE_APPLICATION_SERVICE", "CREATE_ARTIFACT_REPOSITORY", "CREATE_AUTHENTICATION_POLICY",
                    "CREATE_BACKUP_POLICY", "CREATE_BACKUP_SET", "CREATE_CONTACT", "CREATE_CORTEX_EXTENSION",
                    "CREATE_CORTEX_SEARCH_SERVICE", "CREATE_DATA_METRIC_FUNCTION", "CREATE_DATA_MOVEMENT_POLICY",
                    "CREATE_DATA_MOVEMENT_RULE", "CREATE_DATASET", "CREATE_DBT_PROJECT", "CREATE_DCM_PROJECT",
                    "CREATE_DYNAMIC_TABLE", "CREATE_EVENT_TABLE", "CREATE_EXPERIMENT", "CREATE_EXTERNAL_AGENT",
                    "CREATE_EXTERNAL_MCP_SERVER", "CREATE_EXTERNAL_TABLE", "CREATE_FEATURE_POLICY",
                    "CREATE_FILE_FORMAT", "CREATE_FUNCTION", "CREATE_GATEWAY", "CREATE_GIT_REPOSITORY",
                    "CREATE_HYBRID_TABLE", "CREATE_ICEBERG_TABLE", "CREATE_IMAGE_REPOSITORY", "CREATE_INGRESS_POLICY",
                    "CREATE_INTERACTIVE_TABLE", "CREATE_JOIN_POLICY", "CREATE_MAINTENANCE_POLICY",
                    "CREATE_MANAGED_MCP_SERVER", "CREATE_MASKING_POLICY", "CREATE_MATERIALIZED_VIEW",
                    "CREATE_MCP_SERVER", "CREATE_METADATA_CONNECTOR", "CREATE_MODEL", "CREATE_MODEL_MONITOR",
                    "CREATE_MULTI_PARTY_APPROVAL_POLICY", "CREATE_NETWORK_RULE", "CREATE_NOTEBOOK",
                    "CREATE_NOTEBOOK_PROJECT", "CREATE_ONLINE_FEATURE_TABLE", "CREATE_OPENFLOW_CONNECTOR",
                    "CREATE_OPENFLOW_RUNTIME", "CREATE_PACKAGES_POLICY", "CREATE_PASSWORD_POLICY", "CREATE_PIPE",
                    "CREATE_PRIVACY_POLICY", "CREATE_PROCEDURE", "CREATE_PROJECTION_POLICY", "CREATE_RESOURCE_GROUP",
                    "CREATE_RESTRICTED_SESSION_SCOPE", "CREATE_ROW_ACCESS_POLICY", "CREATE_SECRET",
                    "CREATE_SEMANTIC_VIEW", "CREATE_SEQUENCE", "CREATE_SERVICE", "CREATE_SERVICE_CLASS",
                    "CREATE_SESSION_POLICY", "CREATE_SNAPSHOT", "CREATE_STAGE", "CREATE_STORAGE_LIFECYCLE_POLICY",
                    "CREATE_STREAM", "CREATE_STREAMLIT", "CREATE_TABLE", "CREATE_TAG", "CREATE_TASK",
                    "CREATE_TEMPORARY_TABLE", "CREATE_TYPE", "CREATE_VARIABLE", "CREATE_VIEW", "CREATE_WORKSPACE",
                    "CREATE_ZEROCOPY_CONNECTOR", "EXECUTE_AUTO_CLASSIFICATION", "MODIFY", "MONITOR", "USAGE");
            case "DATABASE":
                return List.of("APPLY_COMMENT", "APPLYBUDGET", "CREATE_DATABASE_ROLE", "CREATE_SCHEMA",
                    "EXECUTE_AUTO_CLASSIFICATION", "MODIFY", "MONITOR", "USAGE");
            case "WAREHOUSE":
                return List.of("MODIFY", "MONITOR", "OPERATE", "USAGE");
            case "STAGE":
                return List.of("READ", "WRITE");
            case "FUNCTION":
            case "PROCEDURE":
                return List.of("APPLY_COMMENT", "MONITOR", "USAGE");
            case "SEQUENCE":
                return List.of("USAGE");
            case "STREAM":
                return List.of("SELECT");
            case "TASK":
                return List.of("APPLYBUDGET", "MONITOR", "OPERATE");
            case "FILE_FORMAT":
                return List.of("USAGE");
            case "MASKING_POLICY":
            case "ROW_ACCESS_POLICY":
                return List.of("APPLY");
            case "TAG":
                return List.of("APPLY", "APPLYBUDGET", "MODIFY", "MONITOR", "READ");
            case "NETWORK_POLICY":
            case "NETWORK_RULE":
            case "PASSWORD_POLICY":
            case "AGGREGATION_POLICY":
            case "AUTHENTICATION_POLICY":
            case "JOIN_POLICY":
            case "PACKAGES_POLICY":
            case "PROJECTION_POLICY":
            case "PRIVACY_POLICY":
            case "STORAGE_LIFECYCLE_POLICY":
            case "SEMANTIC_VIEW":
            case "CONTACT":
            case "SECRET":
            case "EXTERNAL_VOLUME":
            case "INTEGRATION":
            case "COMPUTE_POOL":
                return securityObjectPrivileges(objectType);
            case "CORTEX_SEARCH_SERVICE":
                return List.of("OPERATE", "USAGE");
            default:
                return List.of("ALL");
        }
    }

    /**
     * Refuses a REVOKE naming a privilege no grant can record before anything is taken back, so that such a
     * statement changes nothing.
     */
    private void requireKnown(final List<? extends ParserRuleContext> privileges) {
        for (final ParserRuleContext privilege : privileges) {
            Privilege.valueOf(privilegeName(privilege));
        }
    }

    private String privilegeName(final ParserRuleContext privCtx) {
        final StringBuilder sb = new StringBuilder();
        for (int i = 0; i < privCtx.getChildCount(); i++) {
            if (i > 0) {
                sb.append('_');
            }
            sb.append(privCtx.getChild(i).getText());
        }
        return sb.toString().toUpperCase(Locale.ROOT);
    }
}
