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

import dev.frostlake.config.AccountIdentity;
import dev.frostlake.executor.ParseTreeText;
import dev.frostlake.executor.QueryExecutor;
import dev.frostlake.executor.ShowResultHelpers;
import dev.frostlake.executor.SqlCompilationError;
import dev.frostlake.executor.SqlIdentifiers;
import dev.frostlake.metastore.AccountObjectRegistry;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.GrantNames;
import dev.frostlake.metastore.QualifiedName;
import dev.frostlake.metastore.TagAssignments;
import dev.frostlake.metastore.model.Privilege;
import dev.frostlake.metastore.model.Share;
import dev.frostlake.metastore.model.Tag;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.ResultSetColumn;
import dev.frostlake.storage.Row;
import dev.frostlake.types.StringType;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * CREATE, ALTER, DROP and DESCRIBE of outbound shares and their rows in SHOW SHARES. A share keeps its comment, the
 * accounts it was given and what is granted to it (see {@link ShareGrants}); no other account reads through it.
 */
public final class ShareCommandHandler {

    private static final String KIND = "SHARE";
    /** How many of a share's accounts SHOW SHARES names. */
    private static final int LISTED_ACCOUNTS = 3;

    private final Catalog catalog;
    private final AccountIdentity identity;

    /**
     * @param catalog  the catalog holding the account's shares
     * @param identity the account the shares belong to
     */
    public ShareCommandHandler(final Catalog catalog, final AccountIdentity identity) {
        this.catalog = catalog;
        this.identity = identity;
    }

    private AccountObjectRegistry<Share> registry() {
        return catalog.getShares();
    }

    /**
     * Runs a CREATE or an ALTER of a share and answers its status. A CREATE asks CREATE SHARE on the account, and an
     * ALTER or a replacement OWNERSHIP of the share (documented).
     */
    public ResultSet handle(final FrostlakeParser.AccountObjectStatementContext ctx,
                            final QueryExecutor queryExecutor) {
        final String name = SqlIdentifiers.canonical(ctx.identifier());
        final Share standing = registry().find(name);
        if (ctx.ALTER() != null) {
            if (standing == null) {
                if (ctx.if_exists() != null) {
                    return StatusResults.of(StatusResults.EXECUTED);
                }
                throw missing(name);
            }
            AccountPrivileges.requireOwnership(queryExecutor, KIND, standing);
            if (ctx.shareAction().tagSet() != null || ctx.shareAction().tagUnset() != null) {
                changeTags(standing, ctx.shareAction(), queryExecutor);
            } else {
                alter(standing, ctx.shareAction());
            }
            return StatusResults.of(StatusResults.EXECUTED);
        }
        final boolean alters = ctx.or_alter() != null;
        if (alters && (ctx.if_not_exists() != null || ctx.booleanValue() != null)) {
            throw new RuntimeException(SqlCompilationError.of(ctx.if_not_exists() != null
                ? "options IF NOT EXISTS and OR ALTER are incompatible."
                : "CREATE OR ALTER SHARE sets no property but COMMENT."));
        }
        if (alters && standing != null) {
            AccountPrivileges.requireOwnership(queryExecutor, KIND, standing);
            standing.setComment(CommentClauses.text(ctx.commentClause()));
            return StatusResults.of(StatusResults.EXECUTED);
        }
        if (ctx.if_not_exists() != null && ctx.or_replace() != null) {
            throw new RuntimeException(SqlCompilationError.of("options IF NOT EXISTS and OR REPLACE are incompatible."));
        }
        AccountPrivileges.requireOnAccount(queryExecutor, catalog, Privilege.CREATE_SHARE);
        if (standing != null && ctx.or_replace() == null) {
            if (ctx.if_not_exists() != null) {
                return StatusResults.alreadyExists(name);
            }
            throw new RuntimeException(SqlCompilationError.of("Object '" + SqlIdentifiers.spellCanonical(name)
                + "' already exists."));
        }
        if (standing != null) {
            AccountPrivileges.requireOwnership(queryExecutor, KIND, standing);
        }
        final Share share = new Share(name);
        share.setOwner(catalog.currentRoleForOwner());
        share.setComment(CommentClauses.text(ctx.commentClause()));
        share.setSecureObjectsOnly(ctx.booleanValue() == null || ctx.booleanValue().TRUE() != null);
        registry().put(share);
        return StatusResults.created("Share", name);
    }

    private void changeTags(final Share share, final FrostlakeParser.ShareActionContext action,
                            final QueryExecutor queryExecutor) {
        if (action.tagUnset() != null) {
            for (final FrostlakeParser.QualifiedNameContext name : action.tagUnset().qualifiedName()) {
                TagAssignments.unset(share, catalog.getTagExact(QualifiedName.join(
                    ParseTreeText.qualifiedNameParts(name))));
            }
            return;
        }
        for (final FrostlakeParser.TagAssignContext assign : action.tagSet().tagAssign()) {
            final Tag tag = catalog.getTagExact(QualifiedName.join(
                ParseTreeText.qualifiedNameParts(assign.qualifiedName())));
            final String value = TagValues.text(assign.qualifiedName(), assign.tagValue(), queryExecutor);
            TagValues.requireAllowed(tag, value);
            TagAssignments.set(share, tag, value);
        }
    }

    private static void alter(final Share share, final FrostlakeParser.ShareActionContext action) {
        if (action.UNSET() != null) {
            share.setComment(null);
        } else if (action.ADD() != null) {
            for (final String account : accounts(action.qualifiedName())) {
                if (!share.getAccounts().contains(account)) {
                    share.getAccounts().add(account);
                }
            }
        } else if (action.REMOVE() != null) {
            share.getAccounts().removeAll(accounts(action.qualifiedName()));
        } else {
            for (final FrostlakeParser.ShareSetPropertyContext property : action.shareSetProperty()) {
                if (property.commentClause() != null) {
                    share.setComment(CommentClauses.text(property.commentClause()));
                } else {
                    share.getAccounts().clear();
                    share.getAccounts().addAll(accounts(property.qualifiedName()));
                }
            }
        }
    }

    private static List<String> accounts(final List<FrostlakeParser.QualifiedNameContext> written) {
        final List<String> accounts = new ArrayList<>();
        for (final FrostlakeParser.QualifiedNameContext account : written) {
            accounts.add(QualifiedName.join(ParseTreeText.qualifiedNameParts(account)));
        }
        return accounts;
    }

    /**
     * Drops the share of that name when there is one, which its owner alone may.
     *
     * @return whether one was dropped
     */
    boolean drop(final String name, final QueryExecutor queryExecutor) {
        final Share standing = registry().find(name);
        if (standing == null) {
            return false;
        }
        AccountPrivileges.requireOwnership(queryExecutor, KIND, standing);
        return registry().remove(name) != null;
    }

    private RuntimeException missing(final String name) {
        return new RuntimeException(SqlCompilationError.doesNotExistAsSpelled("Share",
            DropCommandHandler.shareName(catalog.getAccountLocator(), name)));
    }

    /**
     * The rows of SHOW SHARES for the shares created here, by name: each OUTBOUND, owned by this account, with no
     * database until one is granted to it, the accounts it reaches joined by commas - the first three, and how many
     * there are when there are more - and whether it takes secure objects alone.
     */
    List<Row> rows() {
        final List<Row> rows = new ArrayList<>();
        for (final Share share : registry().all()) {
            rows.add(new Row(Arrays.asList((Object) ShowResultHelpers.createdOn(share.getCreatedTime()), "OUTBOUND",
                identity.getOrganization() + "." + identity.getAccountName(), share.getName(),
                ShowResultHelpers.text(sharedDatabase(share)), listed(share.getAccounts()), share.getOwner(),
                ShowResultHelpers.text(share.getComment()), "", String.valueOf(share.isSecureObjectsOnly()))));
        }
        return rows;
    }

    /**
     * DESCRIBE SHARE of a share created here: the kind, the name and the moment of each object granted to it, its
     * database first, then the schemas and what they hold, by name. A database granted for its references alone is no
     * object of the share.
     *
     * @param name the share's canonical name
     * @return the rows, or null when no such share was created here
     */
    ResultSet describe(final String name) {
        final Share share = registry().find(name);
        if (share == null) {
            return null;
        }
        final List<Row> rows = new ArrayList<>();
        for (final Map.Entry<String, Set<Privilege>> held : share.getGrantee().getAllPrivileges().entrySet()) {
            final int split = held.getKey().indexOf(':');
            final String kind = held.getKey().substring(0, split);
            final String object = held.getKey().substring(split + 1);
            Instant shared = null;
            for (final Privilege privilege : held.getValue()) {
                final Instant granted = share.getGrantee().getPrivilegeGrantTime(kind, object, privilege);
                if (privilege != Privilege.REFERENCE_USAGE && (shared == null || granted.isBefore(shared))) {
                    shared = granted;
                }
            }
            if (shared != null && GrantNames.present(catalog, kind, object)) {
                rows.add(new Row(Arrays.<Object>asList(kind, GrantNames.spelled(kind, object),
                    ShowResultHelpers.createdOn(shared))));
            }
        }
        rows.sort(new Comparator<Row>() {
            @Override
            public int compare(final Row left, final Row right) {
                final int byKind = Integer.compare(rank(left), rank(right));
                return byKind != 0 ? byKind
                    : String.valueOf(left.getValue(1)).compareTo(String.valueOf(right.getValue(1)));
            }
        });
        return new ResultSet(Arrays.asList(new ResultSetColumn("kind", StringType.VARCHAR),
            new ResultSetColumn("name", StringType.VARCHAR),
            new ResultSetColumn("shared_on", ShowResultHelpers.CREATED_ON)), rows);
    }

    private static int rank(final Row row) {
        return "DATABASE".equals(row.getValue(0)) ? 0 : "SCHEMA".equals(row.getValue(0)) ? 1 : 2;
    }

    /** The database a share shares, while it is there. */
    private String sharedDatabase(final Share share) {
        final String shared = share.getSharedDatabase();
        return shared != null && catalog.hasDatabaseExact(shared) ? shared : null;
    }

    private static String listed(final List<String> accounts) {
        return accounts.size() <= LISTED_ACCOUNTS ? String.join(",", accounts)
            : String.join(",", accounts.subList(0, LISTED_ACCOUNTS)) + ",... (" + accounts.size() + " TOTAL)";
    }
}
