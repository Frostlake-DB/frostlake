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
import dev.frostlake.executor.StatementClock;
import dev.frostlake.metastore.AccountObjectRegistry;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.model.Listing;
import dev.frostlake.metastore.model.ListingState;
import dev.frostlake.metastore.model.Share;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.parser.UnmodelledKindWords;
import dev.frostlake.security.SecurityManager;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.ResultSetColumn;
import dev.frostlake.storage.Row;
import dev.frostlake.types.StringType;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import org.antlr.v4.runtime.Token;

/**
 * CREATE EXTERNAL LISTING, ALTER, DROP and DESCRIBE LISTING and the rows of SHOW LISTINGS. A listing is kept with its
 * manifest, its share and its state. One that targets accounts is published as soon as it is told to be; one that
 * targets none is the marketplace's, waits for a review no one makes here, and so stays unpublished. The refusals'
 * wording is the engine's own.
 */
final class ListingCommandHandler {

    private static final String KIND = "LISTING";

    private static final String[] SHOWN = {
        "global_name", "name", "title", "subtitle", "profile", "created_on", "updated_on", "published_on", "state",
        "review_state", "comment", "owner", "owner_role_type", "regions", "target_accounts", "is_monetized",
        "is_application", "is_targeted", "is_limited_trial", "is_by_request", "distribution",
        "is_mountless_queryable", "rejected_on", "organization_profile_name", "uniform_listing_locator",
        "detailed_target_accounts", "compliance_badges"
    };

    private static final String[] DESCRIBED = {
        "global_name", "name", "owner", "owner_role_type", "created_on", "updated_on", "published_on", "title",
        "subtitle", "description", "listing_terms", "state", "share", "application_package", "business_needs",
        "usage_examples", "data_attributes", "categories", "resources", "profile", "customized_contact_info",
        "data_dictionary", "data_preview", "comment", "revisions", "target_accounts", "regions", "refresh_schedule",
        "refresh_type", "review_state", "rejection_reason", "unpublished_by_admin_reasons", "is_monetized",
        "is_application", "is_targeted", "is_limited_trial", "is_by_request", "limited_trial_plan", "retired_on",
        "scheduled_drop_time", "manifest_yaml", "distribution", "is_mountless_queryable",
        "organization_profile_name", "uniform_listing_locator", "trial_details", "approver_contact",
        "support_contact", "live_version_uri", "last_committed_version_uri", "last_committed_version_name",
        "last_committed_version_alias", "published_version_uri", "published_version_name",
        "published_version_alias", "compliance_badges", "is_share", "monetization_version", "request_approval_type",
        "monetization_display_order", "legacy_uniform_listing_locators"
    };

    private final Catalog catalog;
    private final QueryExecutor queryExecutor;

    /**
     * @param catalog       the catalog holding the account's listings
     * @param queryExecutor the executor, for the session's rights
     */
    ListingCommandHandler(final Catalog catalog, final QueryExecutor queryExecutor) {
        this.catalog = catalog;
        this.queryExecutor = queryExecutor;
    }

    private AccountObjectRegistry<Listing> registry() {
        return catalog.getListings();
    }

    /** Runs a CREATE EXTERNAL LISTING and answers its status. */
    ResultSet create(final FrostlakeParser.AccountObjectStatementContext ctx) {
        final String name = SqlIdentifiers.canonical(ctx.identifier());
        final boolean publish = property(ctx.listingProperty(), "PUBLISH");
        final boolean review = property(ctx.listingProperty(), "REVIEW");
        if (publish && !review) {
            throw unreviewed();
        }
        final String text = ParseTreeText.stringValue(ctx.stringText());
        ListingManifest.of(text);
        // CREATE LISTING is the account administrators' until it is granted (documented).
        AccountPrivileges.requireAdministrator(queryExecutor, catalog);
        if (registry().find(name) != null) {
            if (ctx.if_not_exists() != null) {
                return StatusResults.alreadyExists(name);
            }
            throw exists(name);
        }
        final Listing listing = new Listing(name);
        if (ctx.listingContent() != null) {
            final String attached = SqlIdentifiers.canonical(ctx.listingContent().identifier());
            if (ctx.listingContent().SHARE() == null) {
                throw new RuntimeException(SqlCompilationError.doesNotExist("Application Package", attached));
            }
            final Share share = catalog.getShares().find(attached);
            if (share == null) {
                throw new RuntimeException(SqlCompilationError.doesNotExistAsSpelled("Share",
                    DropCommandHandler.shareName(catalog.getAccountLocator(), attached)));
            }
            listing.setShare(share.getName());
        }
        listing.setOwner(catalog.currentRoleForOwner());
        listing.setComment(comment(ctx.listingProperty(), null));
        listing.setDraft(text);
        listing.setUpdatedOn(StatementClock.instant());
        listing.setGlobalName(globalName(listing));
        advance(listing, publish, review);
        registry().put(listing);
        return StatusResults.created("Listing", name);
    }

    /** Runs an ALTER LISTING that gives a new manifest, publishes, unpublishes or sends to review. */
    ResultSet alter(final FrostlakeParser.AccountObjectStatementContext ctx) {
        final String name = SqlIdentifiers.canonical(ctx.identifier());
        final FrostlakeParser.ListingActionContext action = ctx.listingAction();
        final Listing listing = registry().find(name);
        if (listing == null && ctx.if_exists() != null) {
            return StatusResults.of(StatusResults.EXECUTED);
        }
        requireOwned(listing, name);
        if (action.AS() != null) {
            final boolean publish = property(action.listingProperty(), "PUBLISH");
            final boolean review = property(action.listingProperty(), "REVIEW");
            if (publish && !review) {
                throw unreviewed();
            }
            final String text = ParseTreeText.stringValue(action.stringText());
            ListingManifest.of(text);
            listing.setDraft(text);
            listing.setInReview(false);
            listing.setComment(comment(action.listingProperty(), listing.getComment()));
            advance(listing, publish, review);
        } else if (UnmodelledKindWords.is(action.IDENTIFIER().getSymbol(), "UNPUBLISH")) {
            if (listing.getState() == ListingState.PUBLISHED) {
                listing.setState(ListingState.UNPUBLISHED);
            }
        } else if (UnmodelledKindWords.is(action.IDENTIFIER().getSymbol(), "PUBLISH")) {
            if (!manifest(listing, false).isTargeted()) {
                throw new RuntimeException(SqlCompilationError.of("Listing " + SqlIdentifiers.spellCanonical(name)
                    + " targets no account, and is published on the marketplace once a review approves it."));
            }
            advance(listing, true, true);
        } else {
            advance(listing, false, true);
        }
        listing.setUpdatedOn(StatementClock.instant());
        return StatusResults.of(StatusResults.EXECUTED);
    }

    /**
     * Publishes a listing that targets accounts, or sends one of the marketplace to the review that comes before it is
     * published.
     */
    private static void advance(final Listing listing, final boolean publish, final boolean review) {
        if (!manifest(listing, false).isTargeted()) {
            listing.setInReview(listing.isInReview() || review);
            return;
        }
        if (publish) {
            if (listing.getDraft() != null) {
                listing.setPublished(listing.getDraft());
                listing.setDraft(null);
            }
            if (listing.getState() != ListingState.PUBLISHED || listing.getPublishedOn() == null) {
                listing.setState(ListingState.PUBLISHED);
            }
            listing.setPublishedOn(StatementClock.instant());
        }
    }

    /**
     * Sets or unsets a listing's comment, or renames it, which a draft alone is (documented).
     *
     * @param parts    the name's canonical parts
     * @param comment  the comment, or null to unset it
     * @param action   the ALTER's action
     * @param ifExists whether IF EXISTS forgives a missing listing
     */
    void change(final String[] parts, final String comment, final FrostlakeParser.UnmodelledAlterActionContext action,
                final boolean ifExists) {
        if (parts.length > 1) {
            throw new RuntimeException(SqlCompilationError.objectDoesNotExist());
        }
        if (action.tagSet() != null || action.tagUnset() != null || action.ADD() != null || action.DROP() != null) {
            throw new RuntimeException("Unsupported feature 'ALTER LISTING'.");
        }
        final Listing listing = registry().find(parts[0]);
        if (listing == null && ifExists) {
            return;
        }
        requireOwned(listing, parts[0]);
        if (action.RENAME() == null) {
            listing.setComment(comment);
        } else {
            final String[] renamed = queryExecutor.resolveObjectNameParts(action.objectName());
            if (renamed.length > 1) {
                throw new RuntimeException(SqlCompilationError.objectDoesNotExist());
            }
            if (listing.getState() != ListingState.DRAFT) {
                throw new RuntimeException(SqlCompilationError.of("Listing "
                    + SqlIdentifiers.spellCanonical(parts[0]) + " is " + listing.getState()
                    + ": a listing is renamed in state DRAFT only."));
            }
            if (registry().find(renamed[0]) != null) {
                throw exists(renamed[0]);
            }
            registry().remove(listing.getName());
            listing.setName(renamed[0]);
            registry().put(listing);
        }
        listing.setUpdatedOn(StatementClock.instant());
    }

    /**
     * Drops the listing of that name when there is one, which its owner alone may and not while it is published
     * (documented).
     *
     * @return whether one was dropped
     */
    boolean drop(final String name) {
        final Listing listing = registry().find(name);
        if (listing == null) {
            return false;
        }
        requireOwned(listing, name);
        if (listing.getState() == ListingState.PUBLISHED) {
            throw new RuntimeException(SqlCompilationError.of("Listing " + SqlIdentifiers.spellCanonical(name)
                + " is PUBLISHED: it is unpublished before it is dropped."));
        }
        return registry().remove(name) != null;
    }

    private void requireOwned(final Listing listing, final String name) {
        if (listing == null || hidden(listing)) {
            throw new RuntimeException(SqlCompilationError.doesNotExist("Data exchange listing", name));
        }
        AccountPrivileges.requireOwnership(queryExecutor, KIND, listing);
    }

    /** Whether the session's roles do not own a listing, on which nothing is granted here. */
    private boolean hidden(final Listing listing) {
        final SecurityManager security = queryExecutor.getSecurityManager();
        return security != null && !security.actsAsOwner(listing.getOwner());
    }

    /** SHOW LISTINGS: the listings the session's roles own, by name. */
    ResultSet show(final FrostlakeParser.ShowClassStatementContext ctx) {
        if (ctx.TERSE() != null || ctx.IN() != null) {
            final Token word = (ctx.TERSE() != null ? ctx.TERSE() : ctx.IN()).getSymbol();
            throw new RuntimeException(SqlCompilationError.of(ShowScopeRefusal.syntaxErrorAt(word, word.getText())));
        }
        final String like = ctx.LIKE() == null ? null : ParseTreeText.stringValue(ctx.stringText());
        final FrostlakeParser.ShowTailContext tail = ctx.showTail();
        String startsWith = null;
        String from = null;
        int limit = Integer.MAX_VALUE;
        if (tail != null) {
            int next = 0;
            if (tail.STARTS() != null) {
                startsWith = ParseTreeText.stringValue(tail.stringText(next++));
            }
            if (tail.LIMIT() != null && tail.INTEGER_LITERAL() != null) {
                ShowPageSize.require(tail.INTEGER_LITERAL().getText());
                limit = new BigInteger(tail.INTEGER_LITERAL().getText())
                    .min(BigInteger.valueOf(Integer.MAX_VALUE)).intValue();
                if (tail.FROM() != null) {
                    from = ParseTreeText.stringValue(tail.stringText(next));
                }
            }
        }
        final List<Row> rows = new ArrayList<>();
        for (final Listing listing : registry().all()) {
            final String name = listing.getName();
            if (rows.size() < limit && !hidden(listing)
                    && (like == null || ShowResultHelpers.matchesLike(name, like))
                    && (startsWith == null || name.startsWith(startsWith))
                    && (from == null || name.compareTo(from) > 0)) {
                rows.add(shown(listing));
            }
        }
        return new ResultSet(columns(SHOWN), rows);
    }

    private Row shown(final Listing listing) {
        final ListingManifest manifest = manifest(listing, true);
        return new Row(Arrays.<Object>asList(listing.getGlobalName(), listing.getName(), manifest.text("title"),
            manifest.text("subtitle"), ShowResultHelpers.text(manifest.text("profile")),
            ShowResultHelpers.createdOn(listing.getCreatedTime()), ShowResultHelpers.createdOn(listing.getUpdatedOn()),
            ShowResultHelpers.createdOn(listing.getPublishedOn()), listing.getState().name(),
            reviewState(listing, manifest), listing.getComment(), listing.getOwner(),
            ShowResultHelpers.OWNER_ROLE_TYPE, joined(manifest.targets("regions")),
            String.join(",", manifest.targets("accounts")), "false", "false",
            String.valueOf(manifest.isTargeted()), "false", "false", "EXTERNAL", "false", null, "", null, null, null));
    }

    /**
     * DESCRIBE LISTING, of the published revision unless DRAFT is asked for; one never published has a draft alone.
     *
     * @param ctx the statement
     * @return the listing's row
     */
    ResultSet describe(final FrostlakeParser.DescribeStatementContext ctx) {
        boolean draft = false;
        final FrostlakeParser.ListingRevisionContext written = ctx.listingRevision();
        if (written != null) {
            final String revision = written.identifier().getText().toUpperCase(Locale.ROOT);
            if (!"DRAFT".equals(revision) && !"PUBLISHED".equals(revision)) {
                throw new RuntimeException(SqlCompilationError.invalidValueForProperty(written.identifier().getText(),
                    "REVISION"));
            }
            draft = "DRAFT".equals(revision);
        }
        final String[] parts = ParseTreeText.qualifiedNameParts(ctx.qualifiedName());
        if (parts.length > 1) {
            throw new RuntimeException(SqlCompilationError.objectDoesNotExist());
        }
        final Listing listing = registry().find(parts[0]);
        if (listing == null || hidden(listing)) {
            throw new RuntimeException(SqlCompilationError.doesNotExist("Data exchange listing", parts[0]));
        }
        final ListingManifest manifest = manifest(listing, !draft);
        final List<Object> cells = new ArrayList<>();
        for (final String column : DESCRIBED) {
            cells.add(described(listing, manifest, column, !draft));
        }
        return new ResultSet(columns(DESCRIBED), new ArrayList<Row>(Arrays.asList(new Row(cells))));
    }

    private static Object described(final Listing listing, final ListingManifest manifest, final String column,
                                    final boolean published) {
        switch (column) {
            case "global_name":
                return listing.getGlobalName();
            case "name":
                return listing.getName();
            case "owner":
                return listing.getOwner();
            case "owner_role_type":
                return ShowResultHelpers.OWNER_ROLE_TYPE;
            case "created_on":
                return ShowResultHelpers.createdOn(listing.getCreatedTime());
            case "updated_on":
                return ShowResultHelpers.createdOn(listing.getUpdatedOn());
            case "published_on":
                return ShowResultHelpers.createdOn(listing.getPublishedOn());
            case "state":
                return listing.getState().name();
            case "share":
                return listing.getShare();
            case "comment":
                return listing.getComment();
            case "revisions":
                return listing.getPublished() == null ? "DRAFT" : listing.getDraft() == null ? "PUBLISHED"
                    : "DRAFT,PUBLISHED";
            case "target_accounts":
                return joined(manifest.targets("accounts"));
            case "regions":
                return joined(manifest.targets("regions"));
            case "review_state":
                return reviewState(listing, manifest);
            case "is_targeted":
                return String.valueOf(manifest.isTargeted());
            case "is_share":
                return String.valueOf(listing.getShare() != null);
            case "is_monetized":
            case "is_application":
            case "is_limited_trial":
            case "is_by_request":
            case "is_mountless_queryable":
                return "false";
            case "distribution":
                return "EXTERNAL";
            case "manifest_yaml":
                return text(listing, published);
            case "monetization_display_order":
            case "legacy_uniform_listing_locators":
                return "";
            case "title":
            case "subtitle":
            case "description":
            case "listing_terms":
            case "business_needs":
            case "usage_examples":
            case "data_attributes":
            case "categories":
            case "resources":
            case "profile":
            case "data_dictionary":
            case "data_preview":
                return manifest.text(column);
            default:
                return null;
        }
    }

    /** UNSENT or PENDING for a listing of the marketplace; one that targets accounts is not reviewed. */
    private static String reviewState(final Listing listing, final ListingManifest manifest) {
        return manifest.isTargeted() ? null : listing.isInReview() ? "PENDING" : "UNSENT";
    }

    private static String text(final Listing listing, final boolean published) {
        final String first = published ? listing.getPublished() : listing.getDraft();
        return first != null ? first : published ? listing.getDraft() : listing.getPublished();
    }

    private static ListingManifest manifest(final Listing listing, final boolean published) {
        return ListingManifest.of(text(listing, published));
    }

    private static String joined(final List<String> names) {
        return names.isEmpty() ? null : String.join(",", names);
    }

    /** PUBLISH or REVIEW as written, or TRUE, their default. */
    private static boolean property(final List<FrostlakeParser.ListingPropertyContext> properties, final String name) {
        Boolean value = null;
        for (final FrostlakeParser.ListingPropertyContext property : properties) {
            if (property.commentClause() != null) {
                continue;
            }
            final String key = ObjectProperties.key(property.optionKey());
            if (!"PUBLISH".equals(key) && !"REVIEW".equals(key)) {
                throw new RuntimeException(SqlCompilationError.invalidPropertyFor(property.optionKey().getText(), KIND));
            }
            if (name.equals(key)) {
                if (value != null) {
                    throw new RuntimeException(SqlCompilationError.duplicateProperty(key));
                }
                value = Boolean.valueOf(property.booleanValue().TRUE() != null);
            }
        }
        return value == null || value.booleanValue();
    }

    private static String comment(final List<FrostlakeParser.ListingPropertyContext> properties,
                                  final String standing) {
        String comment = standing;
        for (final FrostlakeParser.ListingPropertyContext property : properties) {
            if (property.commentClause() != null) {
                comment = CommentClauses.text(property.commentClause());
            }
        }
        return comment;
    }

    /** A name of the shape the account gives, the same for the same listing whenever its CREATE is run again. */
    private String globalName(final Listing listing) {
        final AccountIdentity identity = AccountIdentity.of(queryExecutor.getEngineConfig());
        final String seed = identity.getOrganization() + "." + identity.getAccountName() + "." + listing.getName()
            + "." + listing.getUpdatedOn();
        return "GZ" + UUID.nameUUIDFromBytes(seed.getBytes(StandardCharsets.UTF_8)).toString().replace("-", "")
            .substring(0, 12).toUpperCase(Locale.ROOT);
    }

    private static List<ResultSetColumn> columns(final String[] names) {
        final List<ResultSetColumn> columns = new ArrayList<>();
        for (final String name : names) {
            columns.add(new ResultSetColumn(name, name.endsWith("ed_on") ? ShowResultHelpers.CREATED_ON
                : StringType.VARCHAR));
        }
        return columns;
    }

    private static RuntimeException exists(final String name) {
        return new RuntimeException(SqlCompilationError.of("Object '" + SqlIdentifiers.spellCanonical(name)
            + "' already exists."));
    }

    private static RuntimeException unreviewed() {
        return new RuntimeException(SqlCompilationError.of(
            "A listing cannot be created or altered with PUBLISH = TRUE and REVIEW = FALSE."));
    }
}
