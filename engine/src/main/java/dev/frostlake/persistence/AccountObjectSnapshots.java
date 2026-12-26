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
package dev.frostlake.persistence;

import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.SqlObject;
import dev.frostlake.metastore.model.Connection;
import dev.frostlake.metastore.model.FailoverGroup;
import dev.frostlake.metastore.model.Listing;
import dev.frostlake.metastore.model.ListingState;
import dev.frostlake.metastore.model.ResourceMonitor;
import dev.frostlake.metastore.model.Share;

import java.io.Serializable;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Saves and restores the account's resource monitors, shares, failover and replication groups, connections and listings.
 * They were kept by the write-ahead log alone, so an engine that restored a snapshot - a checkpoint, an autosave -
 * came back without them.
 */
final class AccountObjectSnapshots {

    private static final String RESOURCE_MONITOR = "RESOURCE_MONITOR";
    private static final String SHARE = "SHARE";
    private static final String FAILOVER_GROUP = "FAILOVER_GROUP";
    private static final String CONNECTION = "CONNECTION";
    private static final String LISTING = "LISTING";

    private AccountObjectSnapshots() {
    }

    /** Every such object of a catalog, as snapshots. */
    static ArrayList<AccountObjectSnapshot> save(final Catalog catalog) {
        final ArrayList<AccountObjectSnapshot> saved = new ArrayList<>();
        for (final ResourceMonitor monitor : catalog.getResourceMonitors().all()) {
            final AccountObjectSnapshot snapshot = common(RESOURCE_MONITOR, monitor);
            set(snapshot, "creditQuota", monitor.getCreditQuota());
            set(snapshot, "frequency", monitor.getFrequency());
            set(snapshot, "startTime", monitor.getStartTime());
            set(snapshot, "endTime", monitor.getEndTime());
            set(snapshot, "notifyUsers", new ArrayList<String>(monitor.getNotifyUsers()));
            set(snapshot, "notifyAt", new ArrayList<Integer>(monitor.getNotifyAt()));
            set(snapshot, "suspendAt", monitor.getSuspendAt());
            set(snapshot, "suspendImmediatelyAt", monitor.getSuspendImmediatelyAt());
            set(snapshot, "accountLevel", Boolean.valueOf(monitor.isAccountLevel()));
            saved.add(snapshot);
        }
        for (final Share share : catalog.getShares().all()) {
            final AccountObjectSnapshot snapshot = common(SHARE, share);
            set(snapshot, "accounts", new ArrayList<String>(share.getAccounts()));
            set(snapshot, "secureObjectsOnly", Boolean.valueOf(share.isSecureObjectsOnly()));
            set(snapshot, "grantee", RestCatalogSnapshots.saveRole(share.getGrantee()));
            saved.add(snapshot);
        }
        for (final FailoverGroup group : catalog.getFailoverGroups().all()) {
            final AccountObjectSnapshot snapshot = common(FAILOVER_GROUP, group);
            set(snapshot, "groupType", group.getGroupType());
            set(snapshot, "objectTypes", new ArrayList<String>(group.getObjectTypes()));
            set(snapshot, "allowedDatabases", new ArrayList<String>(group.getAllowedDatabases()));
            set(snapshot, "allowedShares", new ArrayList<String>(group.getAllowedShares()));
            set(snapshot, "allowedIntegrationTypes", new ArrayList<String>(group.getAllowedIntegrationTypes()));
            set(snapshot, "allowedAccounts", new ArrayList<String>(group.getAllowedAccounts()));
            set(snapshot, "replicationSchedule", group.getReplicationSchedule());
            set(snapshot, "errorIntegration", group.getErrorIntegration());
            set(snapshot, "primary", group.getPrimary());
            set(snapshot, "optimizedRefresh", Boolean.valueOf(group.isOptimizedRefresh()));
            saved.add(snapshot);
        }
        for (final Listing listing : catalog.getListings().all()) {
            final AccountObjectSnapshot snapshot = common(LISTING, listing);
            set(snapshot, "globalName", listing.getGlobalName());
            set(snapshot, "share", listing.getShare());
            set(snapshot, "draft", listing.getDraft());
            set(snapshot, "published", listing.getPublished());
            set(snapshot, "state", listing.getState().name());
            set(snapshot, "inReview", Boolean.valueOf(listing.isInReview()));
            set(snapshot, "updatedOn", listing.getUpdatedOn());
            set(snapshot, "publishedOn", listing.getPublishedOn());
            saved.add(snapshot);
        }
        for (final Connection connection : catalog.getConnections().all()) {
            final AccountObjectSnapshot snapshot = common(CONNECTION, connection);
            set(snapshot, "failoverAccounts", new ArrayList<String>(connection.getFailoverAccounts()));
            set(snapshot, "primary", connection.getPrimary());
            saved.add(snapshot);
        }
        return saved;
    }

    /** Puts the objects of snapshots, which a snapshot written before they were kept does not have, back. */
    static void restore(final List<AccountObjectSnapshot> snapshots, final Catalog catalog) {
        if (snapshots == null) {
            return;
        }
        for (final AccountObjectSnapshot snapshot : snapshots) {
            if (RESOURCE_MONITOR.equals(snapshot.kind)) {
                final ResourceMonitor monitor = new ResourceMonitor(snapshot.name);
                monitor.setCreditQuota((BigDecimal) snapshot.settings.get("creditQuota"));
                monitor.setFrequency((String) snapshot.settings.get("frequency"));
                monitor.setStartTime((Instant) snapshot.settings.get("startTime"));
                monitor.setEndTime((Instant) snapshot.settings.get("endTime"));
                monitor.getNotifyUsers().addAll(texts(snapshot, "notifyUsers"));
                monitor.getNotifyAt().addAll(numbers(snapshot, "notifyAt"));
                monitor.setSuspendAt((Integer) snapshot.settings.get("suspendAt"));
                monitor.setSuspendImmediatelyAt((Integer) snapshot.settings.get("suspendImmediatelyAt"));
                monitor.setAccountLevel(Boolean.TRUE.equals(snapshot.settings.get("accountLevel")));
                catalog.getResourceMonitors().put(restored(monitor, snapshot));
            } else if (SHARE.equals(snapshot.kind)) {
                final Share share = new Share(snapshot.name);
                share.getAccounts().addAll(texts(snapshot, "accounts"));
                share.setSecureObjectsOnly(!Boolean.FALSE.equals(snapshot.settings.get("secureObjectsOnly")));
                final RoleSnapshot grantee = (RoleSnapshot) snapshot.settings.get("grantee");
                if (grantee != null) {
                    for (final PrivilegeSnapshot privilege : grantee.privileges) {
                        RestCatalogSnapshots.grant(share.getGrantee(), privilege);
                    }
                    RestCatalogSnapshots.restoreRoleGrants(grantee, share.getGrantee());
                }
                catalog.getShares().put(restored(share, snapshot));
            } else if (LISTING.equals(snapshot.kind)) {
                final Listing listing = new Listing(snapshot.name);
                listing.setGlobalName((String) snapshot.settings.get("globalName"));
                listing.setShare((String) snapshot.settings.get("share"));
                listing.setDraft((String) snapshot.settings.get("draft"));
                listing.setPublished((String) snapshot.settings.get("published"));
                listing.setState(ListingState.valueOf((String) snapshot.settings.get("state")));
                listing.setInReview(Boolean.TRUE.equals(snapshot.settings.get("inReview")));
                listing.setUpdatedOn((Instant) snapshot.settings.get("updatedOn"));
                listing.setPublishedOn((Instant) snapshot.settings.get("publishedOn"));
                catalog.getListings().put(restored(listing, snapshot));
            } else if (FAILOVER_GROUP.equals(snapshot.kind)) {
                final FailoverGroup group = new FailoverGroup(snapshot.name,
                    (String) snapshot.settings.get("groupType"));
                group.getObjectTypes().addAll(texts(snapshot, "objectTypes"));
                group.getAllowedDatabases().addAll(texts(snapshot, "allowedDatabases"));
                group.getAllowedShares().addAll(texts(snapshot, "allowedShares"));
                group.getAllowedIntegrationTypes().addAll(texts(snapshot, "allowedIntegrationTypes"));
                group.getAllowedAccounts().addAll(texts(snapshot, "allowedAccounts"));
                group.setReplicationSchedule((String) snapshot.settings.get("replicationSchedule"));
                group.setErrorIntegration((String) snapshot.settings.get("errorIntegration"));
                group.setPrimary((String) snapshot.settings.get("primary"));
                group.setOptimizedRefresh(Boolean.TRUE.equals(snapshot.settings.get("optimizedRefresh")));
                catalog.getFailoverGroups().put(restored(group, snapshot));
            } else if (CONNECTION.equals(snapshot.kind)) {
                final Connection connection = new Connection(snapshot.name);
                connection.getFailoverAccounts().addAll(texts(snapshot, "failoverAccounts"));
                connection.setPrimary((String) snapshot.settings.get("primary"));
                catalog.getConnections().put(restored(connection, snapshot));
            }
        }
    }

    private static AccountObjectSnapshot common(final String kind, final SqlObject object) {
        final AccountObjectSnapshot snapshot = new AccountObjectSnapshot();
        snapshot.kind = kind;
        snapshot.name = object.getName();
        snapshot.owner = object.getOwner();
        snapshot.comment = object.getComment();
        snapshot.createdOn = object.getCreatedTime();
        snapshot.tags.putAll(object.getTagValues());
        return snapshot;
    }

    private static <T extends SqlObject> T restored(final T object, final AccountObjectSnapshot snapshot) {
        if (snapshot.owner != null) {
            object.setOwner(snapshot.owner);
        }
        object.setComment(snapshot.comment);
        object.restoreCreatedTime(snapshot.createdOn);
        if (snapshot.tags != null) {
            for (final Map.Entry<String, String> tag : snapshot.tags.entrySet()) {
                object.setTag(tag.getKey(), tag.getValue());
            }
        }
        return object;
    }

    private static void set(final AccountObjectSnapshot snapshot, final String name, final Serializable value) {
        if (value != null) {
            snapshot.settings.put(name, value);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> texts(final AccountObjectSnapshot snapshot, final String name) {
        final Object kept = snapshot.settings.get(name);
        return kept == null ? new ArrayList<String>() : (List<String>) kept;
    }

    @SuppressWarnings("unchecked")
    private static List<Integer> numbers(final AccountObjectSnapshot snapshot, final String name) {
        final Object kept = snapshot.settings.get(name);
        return kept == null ? new ArrayList<Integer>() : (List<Integer>) kept;
    }
}
