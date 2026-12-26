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

import dev.frostlake.metastore.QualifiedName;
import dev.frostlake.metastore.model.Tag;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What of a database a refresh of its secondary carries, applied to the snapshot of it a copy is made of (database
 * replication, not a replication group's):
 *
 * <ul>
 * <li>carried: schemas with the parameters set on them; permanent, transient and interactive tables with their
 * columns, constraints, comments, tags and policies, and the rows committed at the copy's moment; views, secure
 * views, materialized views (the definition) and semantic views; dynamic tables with the rows of their last refresh;
 * sequences at their positions; file formats; functions and procedures; streams with their pending changes; tags;
 * masking, row access, projection, aggregation, join, privacy and storage lifecycle policies; password, session,
 * authentication and packages policies and network rules; contacts; notebooks;</li>
 * <li>carried in another state: a task and an alert arrive suspended and without the runs they had; a dynamic table
 * arrives with its last refresh alone;</li>
 * <li>left behind: temporary objects, hybrid, event, external and Iceberg tables, stages and pipes, secrets, Cortex
 * search services, Streamlit apps, image and artifact repositories and services, a task that was never resumed or
 * run, the tables' load history and time-travel history, the database's own comment, parameters, tags and roles,
 * and every privilege and owner: what arrives is owned by the role that owns the secondary database.</li>
 * </ul>
 *
 * <p>A reference that leaves the database by something other than a name a view or a routine reads refuses the copy:
 * a foreign key, a column default's sequence, a policy, a tag, or a materialized view's table in another database,
 * and a materialized view that is invalid.
 */
final class ReplicatedContent {

    private final DatabaseCopyLook look;
    private final Set<String> hidden = new HashSet<String>();
    private final Set<String> ownTags = new HashSet<String>();
    private final List<String[]> dangling = new ArrayList<String[]>();

    ReplicatedContent(final DatabaseCopyLook look) {
        this.look = look;
    }

    /** Whether the table kept under a key is a permanent one a temporary table hid on the primary. */
    boolean wasHidden(final String key) {
        return hidden.contains(key);
    }

    /** The references out of the database the snapshot itself tells: each a referred entity and who refers to it. */
    List<String[]> dangling() {
        return dangling;
    }

    /**
     * The refusal of a copy whose database refers to what the copy cannot hold, in the account's sentence.
     *
     * @param references each a referred entity and who refers to it
     * @return the refusal
     */
    static String refusal(final List<String[]> references) {
        final StringBuilder text = new StringBuilder("Dangling references in the snapshot. Correct the errors before"
            + " refreshing again. The following references are missing (referred entity <- [referring entities]):");
        for (final String[] reference : references) {
            text.append(' ').append(reference[0]).append(" <- [").append(reference[1]).append(']');
        }
        return text.toString();
    }

    /**
     * Gives everything a copy's snapshot holds one owner: the role that owns the secondary database it is about to
     * fill. No owner travels with a copy.
     *
     * @param database the snapshot
     * @param owner    the role
     */
    static void own(final DatabaseSnapshot database, final String owner) {
        for (final SchemaSnapshot schema : database.schemas) {
            schema.owner = owner;
            for (final TableSnapshot table : schema.tables) {
                table.owner = owner;
            }
            for (final ViewSnapshot view : schema.views) {
                view.owner = owner;
            }
            for (final SequenceSnapshot sequence : schema.sequences) {
                sequence.owner = owner;
            }
            for (final FileFormatSnapshot format : schema.fileFormats) {
                format.owner = owner;
            }
            for (final FunctionSnapshot function : schema.functions) {
                function.owner = owner;
            }
            for (final ProcedureSnapshot procedure : schema.procedures) {
                procedure.owner = owner;
            }
            for (final StreamSnapshot stream : schema.streams) {
                stream.owner = owner;
            }
            for (final TaskSnapshot task : schema.tasks) {
                task.owner = owner;
            }
            if (schema.alerts != null) {
                for (final AlertSnapshot alert : schema.alerts) {
                    alert.owner = owner;
                }
            }
            for (final DynamicTableSnapshot table : schema.dynamicTables) {
                table.owner = owner;
            }
            if (schema.materializedViews != null) {
                for (final MaterializedViewSnapshot view : schema.materializedViews) {
                    view.owner = owner;
                }
            }
            owned(schema.projectionPolicies, owner);
            owned(schema.aggregationPolicies, owner);
            owned(schema.joinPolicies, owner);
            owned(schema.privacyPolicies, owner);
            if (schema.storageLifecyclePolicies != null) {
                for (final StorageLifecyclePolicySnapshot policy : schema.storageLifecyclePolicies) {
                    policy.owner = owner;
                }
            }
            for (final MaskingPolicySnapshot policy : schema.maskingPolicies) {
                policy.owner = owner;
            }
            for (final RowAccessPolicySnapshot policy : schema.rowAccessPolicies) {
                policy.owner = owner;
            }
            for (final TagSnapshot tag : schema.tags) {
                tag.owner = owner;
            }
            for (final ContactSnapshot contact : schema.contacts) {
                contact.owner = owner;
            }
            for (final SecurityObjectSnapshot object : schema.securityObjects) {
                object.owner = owner;
            }
            if (schema.semanticViews != null) {
                for (final SemanticViewSnapshot view : schema.semanticViews) {
                    view.owner = owner;
                }
            }
            for (final AppObjectSnapshot app : schema.appObjects) {
                app.owner = owner;
            }
        }
    }

    /** Leaves in the snapshot what replicates, in the state it arrives in, and notes the references that leave it. */
    void keepWhatReplicates() {
        final DatabaseSnapshot database = look.snapshot;
        database.comment = null;
        database.owner = null;
        database.replicaOf = null;
        database.sharedFrom = null;
        database.replicaIdentities = null;
        // Whom the primary replicates to is the primary's: a secondary stays a secondary.
        database.replicationPrimary = false;
        database.replicationAccounts = null;
        database.failoverAccounts = null;
        database.readOnly = false;
        database.dataRetentionTimeInDays = null;
        database.parameters.clear();
        database.databaseRoles.clear();
        database.tags = null;
        for (final SchemaSnapshot schema : database.schemas) {
            for (final TagSnapshot tag : schema.tags) {
                ownTags.add(tag.id);
            }
        }
        for (final Iterator<SchemaSnapshot> schemas = database.schemas.iterator(); schemas.hasNext();) {
            final SchemaSnapshot schema = schemas.next();
            if ("INFORMATION_SCHEMA".equals(schema.name)) {
                schemas.remove();
                continue;
            }
            keep(schema);
        }
    }

    private void keep(final SchemaSnapshot schema) {
        final String home = QualifiedName.join(look.database, schema.name);
        schema.tagValues = tags(schema.tagValues, "SCHEMA " + home);
        keepTables(schema, home);
        for (final ViewSnapshot view : schema.views) {
            final String name = "VIEW " + QualifiedName.join(look.database, schema.name, view.name);
            view.tags = tags(view.tags, name);
            policy(view.rowAccessPolicyName, name);
            policy(view.aggregationPolicyName, name);
            policy(view.joinPolicyName, name);
            policy(view.privacyPolicyName, name);
            columns(view.columns, name);
        }
        // Stages and pipes replicate with a replication group, not with their database.
        schema.stages.clear();
        schema.pipes.clear();
        for (final FunctionSnapshot function : schema.functions) {
            function.tags = tags(function.tags, "FUNCTION " + QualifiedName.join(look.database, schema.name,
                function.name));
        }
        for (final ProcedureSnapshot procedure : schema.procedures) {
            procedure.tags = tags(procedure.tags, "PROCEDURE " + QualifiedName.join(look.database, schema.name,
                procedure.name));
        }
        for (final StreamSnapshot stream : schema.streams) {
            stream.tags = tags(stream.tags, "STREAM " + QualifiedName.join(look.database, schema.name, stream.name));
        }
        keepTasks(schema);
        if (schema.alerts != null) {
            for (final AlertSnapshot alert : schema.alerts) {
                alert.state = "SUSPENDED";
                alert.history = null;
                alert.wasAutoSuspended = null;
            }
        }
        for (final DynamicTableSnapshot table : schema.dynamicTables) {
            keepLastRefresh(table);
        }
        if (schema.materializedViews != null) {
            for (final MaterializedViewSnapshot view : schema.materializedViews) {
                final String name = "MATERIALIZED VIEW " + QualifiedName.join(look.database, schema.name, view.name);
                if (view.invalidReason != null) {
                    dangling.add(new String[] {"TABLE " + QualifiedName.join(String.valueOf(view.sourceDatabase),
                        String.valueOf(view.sourceSchema), String.valueOf(view.sourceTable)), name});
                } else if (view.sourceDatabase != null && !look.database.equals(view.sourceDatabase)) {
                    dangling.add(new String[] {"TABLE " + QualifiedName.join(view.sourceDatabase,
                        String.valueOf(view.sourceSchema), String.valueOf(view.sourceTable)), name});
                }
            }
        }
        for (final TagSnapshot tag : schema.tags) {
            if (tag.maskingPolicies != null) {
                for (final String policy : tag.maskingPolicies) {
                    policy(policy, "TAG " + QualifiedName.join(look.database, schema.name, tag.name));
                }
            }
        }
        for (final Iterator<SecurityObjectSnapshot> objects = schema.securityObjects.iterator(); objects.hasNext();) {
            final SecurityObjectSnapshot object = objects.next();
            if ("SECRET".equals(object.kind)) {
                // A secret replicates with a replication group, not with its database.
                objects.remove();
            }
        }
        if (schema.cortexSearchServices != null) {
            schema.cortexSearchServices.clear();
        }
        for (final Iterator<AppObjectSnapshot> apps = schema.appObjects.iterator(); apps.hasNext();) {
            final AppObjectSnapshot app = apps.next();
            if (!"NOTEBOOK".equals(app.kind)) {
                apps.remove();
            }
        }
        schema.droppedAppObjects.clear();
        schema.imageRepositories.clear();
        schema.services.clear();
        schema.artifactRepositories.clear();
        schema.backupPolicies.clear();
        schema.codeBundles.clear();
    }

    private void keepTables(final SchemaSnapshot schema, final String home) {
        // A temporary table stays behind, and the permanent table it hid arrives as the table of its name.
        for (final TableSnapshot table : schema.tables) {
            if (table.shadowed) {
                hidden.add(DatabaseCopyLook.key(schema.name, table.name));
            }
        }
        for (final Iterator<TableSnapshot> tables = schema.tables.iterator(); tables.hasNext();) {
            final TableSnapshot table = tables.next();
            final String key = DatabaseCopyLook.key(schema.name, table.name);
            if (table.temporary || table.hybrid || table.eventTable || table.icebergMetadata != null
                    || !table.shadowed && look.unreplicatedTables.contains(key)) {
                tables.remove();
                continue;
            }
            final String name = "TABLE " + QualifiedName.join(look.database, schema.name, table.name);
            table.shadowed = false;
            table.loadedFiles = null;
            table.loads = null;
            table.tags = tags(table.tags, name);
            policy(table.rowAccessPolicyName, name);
            policy(table.aggregationPolicyName, name);
            policy(table.joinPolicyName, name);
            policy(table.privacyPolicyName, name);
            policy(table.storageLifecyclePolicyName, name);
            columns(table.columns, name);
            if (table.foreignKeys != null) {
                for (final ForeignKeyConstraintSnapshot key2 : table.foreignKeys) {
                    elsewhere(key2.referencedTable, "TABLE", name);
                }
            }
        }
    }

    private void columns(final List<ColumnSnapshot> columns, final String owner) {
        if (columns == null) {
            return;
        }
        for (final ColumnSnapshot column : columns) {
            column.tags = tags(column.tags, owner);
            policy(column.maskingPolicyName, owner);
            policy(column.projectionPolicyName, owner);
            elsewhere(column.referencedTable, "TABLE", owner);
            if (column.defaultIsExpression && column.defaultValue != null) {
                final String[] parts;
                try {
                    parts = QualifiedName.parse(column.defaultValue).parts();
                } catch (final RuntimeException notAName) {
                    continue;
                }
                if (parts.length == 4 && "NEXTVAL".equalsIgnoreCase(parts[3]) && !look.database.equals(parts[0])) {
                    dangling.add(new String[] {"SEQUENCE " + QualifiedName.join(parts[0], parts[1], parts[2]), owner});
                }
            }
        }
    }

    /**
     * A task arrives suspended and without its runs; one that was never resumed or run does not arrive at all, as
     * the account replicates a task from the version its first resume or run made.
     */
    private void keepTasks(final SchemaSnapshot schema) {
        for (final Iterator<TaskSnapshot> tasks = schema.tasks.iterator(); tasks.hasNext();) {
            final TaskSnapshot task = tasks.next();
            final boolean ran = task.history != null && !task.history.isEmpty();
            if (!"STARTED".equals(task.state) && task.resumedBy == null && !ran) {
                tasks.remove();
                continue;
            }
            task.state = "SUSPENDED";
            task.history = new ArrayList<TaskExecutionSnapshot>();
            task.tags = tags(task.tags, "TASK " + QualifiedName.join(look.database, schema.name, task.name));
        }
    }

    /** A dynamic table arrives with the rows of its last refresh; its earlier refreshes are history, which stays. */
    private static void keepLastRefresh(final DynamicTableSnapshot table) {
        if (table.refreshSequences == null || table.refreshSequences.size() <= 1) {
            return;
        }
        final int last = table.refreshSequences.size() - 1;
        table.refreshSequences = lastOf(table.refreshSequences, last);
        table.refreshMillis = lastOf(table.refreshMillis, last);
        table.refreshRows = lastOf(table.refreshRows, last);
        table.refreshRowIds = lastOf(table.refreshRowIds, last);
    }

    private static <T> List<T> lastOf(final List<T> all, final int last) {
        final List<T> kept = new ArrayList<T>();
        if (all != null && last < all.size()) {
            kept.add(all.get(last));
        }
        return kept;
    }

    private static void owned(final List<ProjectionPolicySnapshot> policies, final String owner) {
        if (policies != null) {
            for (final ProjectionPolicySnapshot policy : policies) {
                policy.owner = owner;
            }
        }
    }

    /**
     * An object's tags as they arrive: one of a tag that lives in another database refuses the copy, and one of a
     * tag that is gone is left behind.
     */
    private Map<String, String> tags(final Map<String, String> assigned, final String owner) {
        if (assigned == null) {
            return null;
        }
        for (final Iterator<String> keys = assigned.keySet().iterator(); keys.hasNext();) {
            final String key = keys.next();
            if (look.tagsElsewhere.contains(key)) {
                dangling.add(new String[] {"TAG " + key, owner});
            } else if (Tag.isId(key) && !ownTags.contains(key)) {
                keys.remove();
            }
        }
        return assigned;
    }

    private void policy(final String attached, final String owner) {
        elsewhere(attached, "POLICY", owner);
    }

    /** Notes a name of three parts whose database is another one. */
    private void elsewhere(final String name, final String kind, final String owner) {
        if (name == null) {
            return;
        }
        final String[] parts;
        try {
            parts = QualifiedName.parse(name).parts();
        } catch (final RuntimeException notAName) {
            return;
        }
        if (parts.length == 3 && !look.database.equals(parts[0])) {
            dangling.add(new String[] {kind + " " + QualifiedName.join(parts), owner});
        }
    }
}
