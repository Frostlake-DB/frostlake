/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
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
import dev.frostlake.executor.WrittenInteger;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.QualifiedName;
import dev.frostlake.metastore.model.Privilege;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.Warehouse;
import dev.frostlake.metastore.model.WarehouseSize;
import dev.frostlake.metastore.model.WarehouseState;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.task.TaskScheduler;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Interactive warehouses, as far as a catalog holds one: the properties CREATE INTERACTIVE WAREHOUSE and
 * ALTER WAREHOUSE … SET take for one, the tables attached to it, its fallback warehouse, and the statements a
 * session standing in one is refused. The engine has no compute of its own, so nothing is warmed, and a fallback
 * warehouse only lets a statement go on past the warehouse's timeout (see {@link #statementTimeoutSeconds}).
 */
public final class InteractiveWarehouses {

    /** The name of the property that names the fallback warehouse. */
    static final String FALLBACK_WAREHOUSE = "FALLBACK_WAREHOUSE";

    /** The lowest AUTO_SUSPEND an interactive warehouse takes, in seconds (documented). */
    private static final int LOWEST_AUTO_SUSPEND = 3600;

    /** How many tables an interactive warehouse holds at most (documented). */
    private static final int MOST_TABLES = 100;

    /** The properties and parameters an interactive warehouse takes (documented). */
    private static final Set<String> PROPERTIES = new HashSet<>(Arrays.asList("WAREHOUSE_SIZE", "MAX_CLUSTER_COUNT",
        "MIN_CLUSTER_COUNT", "AUTO_SUSPEND", "AUTO_RESUME", "INITIALLY_SUSPENDED", "RESOURCE_MONITOR",
        FALLBACK_WAREHOUSE, "COMMENT", "MAX_CONCURRENCY_LEVEL", "STATEMENT_QUEUED_TIMEOUT_IN_SECONDS",
        "STATEMENT_TIMEOUT_IN_SECONDS"));

    private InteractiveWarehouses() {
    }

    /** Whether an interactive warehouse has a property or a parameter of the name, upper-cased. */
    static boolean takes(final String name) {
        return PROPERTIES.contains(name);
    }

    /** A property's name as the statement writes it, upper-cased. */
    static String nameOf(final FrostlakeParser.WarehousePropertyContext property) {
        return property.getStart().getText().toUpperCase(Locale.ROOT);
    }

    /**
     * Judges the properties a statement writes for a warehouse before any of them is applied. A warehouse that is
     * not interactive takes no fallback warehouse. An interactive one takes the documented properties alone, sizes
     * up to 4X-Large, an AUTO_SUSPEND of an hour or more (or NULL), and a new size only while it is suspended.
     *
     * @param warehouse  the warehouse as it stands
     * @param properties the properties the statement writes
     * @param altering   whether an ALTER WAREHOUSE … SET writes them
     * @param sizes      reads a WAREHOUSE_SIZE property's value
     * @param catalog    the catalog
     */
    static void requireProperties(final Warehouse warehouse,
                                  final List<FrostlakeParser.WarehousePropertyContext> properties,
                                  final boolean altering, final DDLCommandHandler sizes, final Catalog catalog) {
        for (final FrostlakeParser.WarehousePropertyContext property : properties) {
            final String name = nameOf(property);
            if (!warehouse.isInteractive()) {
                if (property.fallbackWord != null) {
                    throw new RuntimeException(SqlCompilationError.of("invalid property '" + FALLBACK_WAREHOUSE
                        + "' for 'WAREHOUSE'"));
                }
                continue;
            }
            if (!PROPERTIES.contains(name)) {
                throw new RuntimeException(SqlCompilationError.of("invalid property '" + name + "' for 'WAREHOUSE'"));
            }
            if (property.WAREHOUSE_SIZE() != null) {
                final String written = sizes.warehouseSizeText(property);
                final WarehouseSize size = sizes.parseWarehouseSizeString(written);
                if (size == WarehouseSize.X5_LARGE || size == WarehouseSize.X6_LARGE) {
                    throw new RuntimeException(SqlCompilationError.of(
                        "invalid type of property '" + written + "' for 'WAREHOUSE_SIZE'"));
                }
                if (altering && size != warehouse.getSize() && warehouse.getState() != WarehouseState.SUSPENDED) {
                    // An interactive warehouse's cache is sized with it, so it is resized while suspended (documented).
                    throw new RuntimeException("Unable to perform warehouse operation.");
                }
            } else if (property.AUTO_SUSPEND() != null && property.NULL() == null) {
                final int seconds = WrittenInteger.ofProperty(property.INTEGER_LITERAL().getText(), "AUTO_SUSPEND");
                if (property.MINUS() != null || seconds < LOWEST_AUTO_SUSPEND) {
                    throw new RuntimeException(SqlCompilationError.invalidValueForProperty(
                        (property.MINUS() != null ? "-" : "") + seconds, "AUTO_SUSPEND"));
                }
            } else if (property.fallbackWord != null) {
                requireFallback(warehouse, fallbackName(property, sizes), catalog);
            }
        }
    }

    /** The fallback warehouse a property names, canonical. */
    private static String fallbackName(final FrostlakeParser.WarehousePropertyContext property,
                                       final DDLCommandHandler names) {
        return names.getText(property.identifier());
    }

    /** The fallback warehouse must be there, and a standard warehouse (documented). */
    private static void requireFallback(final Warehouse warehouse, final String name, final Catalog catalog) {
        if (!catalog.hasWarehouseExact(name)) {
            throw new RuntimeException(SqlCompilationError.doesNotExist("Warehouse", name));
        }
        final Warehouse fallback = catalog.getWarehouseExact(name);
        if (fallback == warehouse || !"STANDARD".equals(fallback.getWarehouseType())) {
            throw new RuntimeException(SqlCompilationError.of("invalid value [" + name + "] for parameter '"
                + FALLBACK_WAREHOUSE + "'"));
        }
    }

    /**
     * Applies a property only an interactive warehouse has, or one it holds in its own way: the fallback warehouse,
     * and a statement timeout, which is five seconds at most.
     *
     * @return whether the property was applied here
     */
    static boolean apply(final Warehouse warehouse, final FrostlakeParser.WarehousePropertyContext property,
                         final DDLCommandHandler names) {
        if (property.fallbackWord != null) {
            warehouse.setFallbackWarehouse(fallbackName(property, names));
            return true;
        }
        if (warehouse.isInteractive() && property.STATEMENT_TIMEOUT_IN_SECONDS() != null) {
            warehouse.markParameterSet("STATEMENT_TIMEOUT_IN_SECONDS");
            // Zero asks for the longest timeout there is, which is the five seconds here.
            final int seconds = WrittenInteger.ofParameter(property.INTEGER_LITERAL().getText(), "STATEMENT_TIMEOUT_IN_SECONDS");
            warehouse.setStatementTimeoutSeconds(seconds == 0 ? Warehouse.INTERACTIVE_STATEMENT_TIMEOUT_SECONDS
                : Math.min(seconds, Warehouse.INTERACTIVE_STATEMENT_TIMEOUT_SECONDS));
            return true;
        }
        return false;
    }

    /**
     * ALTER WAREHOUSE … ADD TABLES and … DROP TABLES, and the TABLES clause of CREATE INTERACTIVE WAREHOUSE. Every
     * table named must be there, before any is attached or detached; one already attached, or one detached that was
     * not attached, changes nothing. Only an interactive warehouse holds tables.
     *
     * @param warehouse the warehouse
     * @param tables    the list as written
     * @param attach    whether the tables are attached, or else detached
     * @param executor  the executor, which resolves the names
     */
    static void changeTables(final Warehouse warehouse, final FrostlakeParser.WarehouseTableListContext tables,
                             final boolean attach, final QueryExecutor executor) {
        if (!warehouse.isInteractive()) {
            throw new RuntimeException(SqlCompilationError.of("Invalid operation " + (attach ? "ADD" : "DROP")
                + " TABLES on warehouse '" + warehouse.getName() + "': it is not an interactive warehouse."));
        }
        final Catalog catalog = executor.getCatalog();
        final List<String> named = new ArrayList<>();
        for (final FrostlakeParser.ObjectNameContext written : tables.objectName()) {
            named.add(attachable(catalog, executor.resolveObjectNameParts(written)));
        }
        if (attach) {
            final List<String> standing = attached(warehouse, catalog);
            final Set<String> held = new HashSet<>(standing);
            held.addAll(named);
            if (held.size() > MOST_TABLES) {
                throw new RuntimeException(SqlCompilationError.of("Invalid operation ADD TABLES on warehouse '"
                    + warehouse.getName() + "': an interactive warehouse holds at most " + MOST_TABLES + " tables."));
            }
            // The statement changes the warehouse, so the tables dropped since they were attached are let go here.
            for (final String name : warehouse.getAttachedTables()) {
                if (!standing.contains(name)) {
                    warehouse.detachTable(name);
                }
            }
        }
        for (final String name : named) {
            if (attach) {
                warehouse.attachTable(name);
            } else {
                warehouse.detachTable(name);
            }
        }
    }

    /**
     * The fully qualified name of a table a warehouse may keep warm: a table of any kind, a dynamic table or a
     * materialized view. A name that finds none is refused as a table that does not exist.
     */
    private static String attachable(final Catalog catalog, final String[] written) {
        final QualifiedName name = QualifiedName.of(catalog.withoutAccount(written, 3));
        final Schema schema = catalog.requireOwningSchema(name);
        final String last = name.last();
        if (schema.tableExact(last) == null && !schema.hasDynamicTable(last) && !schema.hasMaterializedView(last)) {
            throw new RuntimeException(SqlCompilationError.doesNotExist("Table", schema.qualifiedName(last)));
        }
        return QualifiedName.join(schema.getDatabaseName(), schema.getName(), last);
    }

    /**
     * The tables attached to a warehouse that are there, in the order they were attached: a table dropped since is
     * not listed. Nothing is changed here, as a listing reads the warehouse beside other sessions.
     */
    public static List<String> attached(final Warehouse warehouse, final Catalog catalog) {
        final List<String> standing = new ArrayList<>();
        for (final String name : warehouse.getAttachedTables()) {
            final String[] parts = QualifiedName.parse(name).parts();
            if (!catalog.hasDatabaseExact(parts[0]) || !catalog.databaseExact(parts[0]).hasSchemaExact(parts[1])) {
                continue;
            }
            final Schema schema = catalog.databaseExact(parts[0]).schemaExact(parts[1]);
            if (schema.tableExact(parts[2]) != null || schema.hasDynamicTable(parts[2])
                    || schema.hasMaterializedView(parts[2])) {
                standing.add(name);
            }
        }
        return standing;
    }

    /**
     * The {@code tables} cell of SHOW WAREHOUSES: the fully qualified names of an interactive warehouse's tables,
     * comma-separated, or null for a warehouse that holds none or is not interactive (documented).
     */
    public static String tablesCell(final Warehouse warehouse, final Catalog catalog) {
        if (!warehouse.isInteractive()) {
            return null;
        }
        final List<String> standing = attached(warehouse, catalog);
        return standing.isEmpty() ? null : String.join(",", standing);
    }

    /**
     * Refuses a statement an interactive warehouse does not run: a CALL, and statements chained with the flow
     * operator (documented). A task's run is its own warehouse's, whatever the session that started it stands in.
     *
     * @param catalog the catalog
     * @param feature the statement, as the refusal names it
     */
    public static void refuseIn(final Catalog catalog, final String feature) {
        if (TaskScheduler.currentTask() != null) {
            return;
        }
        final Warehouse current = catalog.getCurrentWarehouseObject();
        if (current != null && current.isInteractive()) {
            throw new RuntimeException("Unsupported feature '" + feature + " in an interactive warehouse'.");
        }
    }

    /**
     * The seconds after which a statement run in an interactive warehouse is canceled, 0 for never. The warehouse's
     * own STATEMENT_TIMEOUT_IN_SECONDS, five at most, ends a statement where nothing takes it over. Where a fallback
     * warehouse does - it is set and there, it runs or resumes by itself, and the session may use it - the account
     * runs the statement again on it (documented), which only its result tells: here the statement simply goes on,
     * held to the fallback warehouse's timeout. {@code interactiveWarehouse.statementTimeout=report} ends no
     * statement and leaves the parameter reported.
     *
     * @param warehouse the interactive warehouse the session stands in
     * @param executor  the executor, for the session's rights and the configuration
     * @return the seconds
     */
    public static long statementTimeoutSeconds(final Warehouse warehouse, final QueryExecutor executor) {
        if (!executor.getEngineConfig().endsInteractiveStatements()) {
            return 0L;
        }
        final Catalog catalog = executor.getCatalog();
        final String name = warehouse.getFallbackWarehouse();
        if (name != null && catalog.hasWarehouseExact(name)) {
            final Warehouse fallback = catalog.getWarehouseExact(name);
            if ((fallback.canExecuteQueries() || fallback.isAutoResume())
                    && executor.holdsOnWarehouse(Privilege.USAGE, fallback)) {
                return fallback.getStatementTimeoutSeconds();
            }
        }
        return warehouse.getStatementTimeoutSeconds();
    }

    /** Whether the session stands in an interactive warehouse. */
    static boolean sessionIsIn(final Catalog catalog) {
        final Warehouse current = catalog.getCurrentWarehouseObject();
        return current != null && current.isInteractive();
    }
}
