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

import dev.frostlake.executor.SqlCompilationError;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import tools.jackson.databind.JsonNode;

/** A listing's manifest, read: the properties SHOW LISTINGS and DESCRIBE LISTING answer from it. */
final class ListingManifest {

    private final JsonNode root;

    private ListingManifest(final JsonNode root) {
        this.root = root;
    }

    /**
     * Reads a manifest, or refuses one that is no YAML mapping or has no title. The refusals' wording is the engine's
     * own.
     *
     * @param text the manifest as written
     * @return the manifest
     */
    static ListingManifest of(final String text) {
        final JsonNode root;
        try {
            root = YamlText.read(text);
        } catch (final IllegalArgumentException e) {
            throw new RuntimeException(SqlCompilationError.of("Invalid listing manifest: " + e.getMessage() + "."));
        }
        final ListingManifest manifest = new ListingManifest(root);
        if (!root.isObject() || manifest.text("title") == null || manifest.text("title").isEmpty()) {
            throw new RuntimeException(SqlCompilationError.of("Invalid listing manifest: a title is required."));
        }
        return manifest;
    }

    /** A property's text: a scalar as written, a mapping or a sequence as JSON, or null when the manifest has none. */
    String text(final String key) {
        final JsonNode value = root.get(key);
        return value == null || value.isNull() ? null : value.isString() ? value.stringValue() : json(value);
    }

    /** The names under {@code targets} of one kind, accounts or regions. */
    List<String> targets(final String kind) {
        final List<String> names = new ArrayList<>();
        final JsonNode targets = root.get("targets");
        final JsonNode listed = targets == null ? null : targets.get(kind);
        if (listed != null && listed.isArray()) {
            for (final JsonNode name : listed) {
                names.add(name.asString());
            }
        }
        return names;
    }

    /** Whether the listing is offered to named accounts, and so to no marketplace. */
    boolean isTargeted() {
        final JsonNode targets = root.get("targets");
        return targets != null && targets.has("accounts");
    }

    /** JSON as the listing's columns print it: an entry a line, a blank on either side of the colon. */
    private static String json(final JsonNode value) {
        if (!value.isObject() && !value.isArray()) {
            return value.toString();
        }
        final StringBuilder out = new StringBuilder(value.isObject() ? "{" : "[");
        String separator = "\n";
        if (value.isObject()) {
            for (final Map.Entry<String, JsonNode> entry : value.properties()) {
                out.append(separator).append('"').append(entry.getKey()).append("\" : ")
                    .append(json(entry.getValue()));
                separator = ",\n";
            }
        } else {
            for (final JsonNode item : value) {
                out.append(separator).append(json(item));
                separator = ",\n";
            }
        }
        return out.append(value.isObject() ? "\n}" : "\n]").toString();
    }
}
