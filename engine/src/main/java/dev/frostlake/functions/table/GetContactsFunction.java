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

package dev.frostlake.functions.table;

import dev.frostlake.executor.SqlCompilationError;
import dev.frostlake.executor.SqlIdentifiers;
import dev.frostlake.functions.TableFunction;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.QualifiedName;
import dev.frostlake.metastore.model.Contact;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.View;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.ResultSetColumn;
import dev.frostlake.storage.Row;
import dev.frostlake.types.StringType;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * The SNOWFLAKE.CORE.GET_CONTACTS(object_name, object_domain [, contact_name]) table function: the contacts attached
 * to one object, a row per purpose in the purposes' order, each with the contact's e-mail and URL and the domain the
 * contact is attached at. A table, a view and a task hold contacts here, a view's at the TABLE level under either
 * domain (live-verified); an object of another domain answers no rows, and a word that names no domain is refused as
 * the functions listing an object's tags refuse it, "Unknown domain: x.". With a contact named, only the purposes
 * that contact is attached for are told (documented); the contact has to exist.
 */
public class GetContactsFunction extends TableFunction {

    private static final String NAME = "GET_CONTACTS";

    private static final String[] COLUMN_NAMES = {"PURPOSE", "EMAIL", "URL", "USER", "LEVEL"};

    /** The most arguments a call takes: the object, its domain and a contact. */
    private static final int MOST_ARGUMENTS = 3;

    private final Catalog catalog;

    public GetContactsFunction(final Catalog catalog) {
        super(NAME);
        this.catalog = catalog;
    }

    @Override
    public void validateArgs(final Map<String, Object> namedArgs) {
        // Validated in execute, where the positional arguments are in hand.
    }

    @Override
    public ResultSet execute(final Map<String, Object> namedArgs) {
        if (namedArgs == null || namedArgs.isEmpty()) {
            // A call without an argument misses the first one.
            TagReferencesFunction.requireArguments(NAME, new ArrayList<Object>());
        }
        throw new RuntimeException(NAME + " requires an object name and an object domain");
    }

    @Override
    public ResultSet execute(final List<Object> positionalArgs) {
        if (positionalArgs != null && positionalArgs.size() > MOST_ARGUMENTS) {
            throw new RuntimeException(SqlCompilationError.of("too many arguments for function [" + NAME
                + "] expected " + MOST_ARGUMENTS + ", got " + positionalArgs.size()));
        }
        TagReferencesFunction.requireArguments(NAME, positionalArgs == null ? null
            : positionalArgs.subList(0, Math.min(2, positionalArgs.size())));
        final List<ResultSetColumn> columns = new ArrayList<ResultSetColumn>();
        for (final String name : COLUMN_NAMES) {
            columns.add(new ResultSetColumn(name, StringType.VARCHAR));
        }
        final String written = positionalArgs.get(1).toString();
        final String domain = written.toUpperCase(Locale.ROOT).replace('_', ' ');
        if (!TagReferencesFunction.isDomain(domain) && !"VIEW".equals(domain)) {
            throw new RuntimeException("Unknown domain: " + written + ".");
        }
        final String level = "VIEW".equals(domain) ? "TABLE" : domain;
        final String only = positionalArgs.size() > 2 && positionalArgs.get(2) != null
            ? namedContact(positionalArgs.get(2).toString()) : null;
        final List<Row> rows = new ArrayList<Row>();
        for (final Map.Entry<String, String> attached : contactsOf(positionalArgs.get(0).toString(), domain)
                .entrySet()) {
            final Contact contact = only == null || only.equals(attached.getValue())
                ? contact(attached.getValue()) : null;
            if (contact != null) {
                rows.add(new Row(Arrays.asList((Object) attached.getKey(), contact.getEmailDistributionList(),
                    contact.getUrl(), null, level)));
            }
        }
        return new ResultSet(columns, rows);
    }

    /** The full name of the contact a call names, read as an identifier is; one that is not there is refused. */
    private String namedContact(final String written) {
        final String name = SqlIdentifiers.canonicalText(written.trim());
        if (catalog.findContact(name) == null) {
            throw new RuntimeException(SqlCompilationError.doesNotExist("Contact", catalog.qualifiedExactName(name)));
        }
        return catalog.qualifiedExactName(name);
    }

    /** The contacts an object holds, by purpose in order; none for a domain that holds none here. */
    private Map<String, String> contactsOf(final String objectName, final String domain) {
        final String[] parts = SqlIdentifiers.canonicalTextParts(objectName);
        final Schema owner = catalog.requireOwningSchema(QualifiedName.of(parts));
        final String name = parts[parts.length - 1];
        if ("TABLE".equals(domain)) {
            // TABLE stands for every table-like object; a name that is none is a table that is not there.
            final View view = owner.hasTable(name) || !owner.hasView(name) ? null : owner.getView(name);
            return new TreeMap<String, String>(view != null ? view.getContacts() : owner.getTable(name).getContacts());
        }
        if ("VIEW".equals(domain)) {
            final View view = owner.hasTable(name) ? null : owner.getView(name);
            return new TreeMap<String, String>(view != null ? view.getContacts() : owner.getTable(name).getContacts());
        }
        if ("TASK".equals(domain)) {
            return owner.getTask(name).getContacts();
        }
        return new TreeMap<String, String>();
    }

    private Contact contact(final String qualifiedName) {
        try {
            return catalog.findContact(qualifiedName);
        } catch (final RuntimeException gone) {
            return null;
        }
    }
}
