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
package dev.frostlake.http;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import tools.jackson.databind.node.ObjectNode;

/**
 * The results the Snowflake endpoint keeps for a driver to read by query id, kept by request: a text of several
 * statements keeps its own result and every statement's together, so a driver reading a text of thousands of
 * statements one by one finds each, and the oldest requests' results are dropped together once more requests than
 * the bound came after them.
 */
final class KeptResults {

    private final int requests;
    private final Map<String, ObjectNode> byId = new HashMap<>();
    private final Map<String, String> owners = new HashMap<>();
    private final Deque<List<String>> order = new ArrayDeque<>();

    /**
     * @param requests how many requests' results are kept, the oldest dropped first
     */
    KeptResults(final int requests) {
        this.requests = requests;
    }

    /**
     * Keeps the results of one request, with the user they belong to.
     *
     * @param ids     their query ids, index-aligned with the results
     * @param results the results
     * @param owner   the user whose session ran the request
     */
    synchronized void keep(final List<String> ids, final List<ObjectNode> results, final String owner) {
        for (int i = 0; i < ids.size(); i++) {
            byId.put(ids.get(i), results.get(i));
            owners.put(ids.get(i), owner);
        }
        order.addLast(ids);
        while (order.size() > requests) {
            for (final String id : order.removeFirst()) {
                byId.remove(id);
                owners.remove(id);
            }
        }
    }

    /**
     * @param id a query id
     * @return the user whose session ran the request a kept result belongs to, or null
     */
    synchronized String ownerOf(final String id) {
        return owners.get(id);
    }

    /**
     * @param id a query id
     * @return the result kept for it, or null
     */
    synchronized ObjectNode get(final String id) {
        return byId.get(id);
    }

    /**
     * @param id a query id
     * @return whether a result is kept for it
     */
    synchronized boolean holds(final String id) {
        return byId.containsKey(id);
    }
}
