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
package dev.frostlake.metastore.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The network rules, network policies, password policies and secrets of one container — a schema, or the account
 * — keyed by kind and exact canonical name, and, in the account's store, which policies are
 * attached to the account and to users.
 */
public final class SecurityObjectStore {

    /** The objects by kind and name; a kind has no map until its first object, the store none until its first. */
    private Map<SecurityObjectKind, Map<String, SecurityObject>> objects;
    /** The attachments, none until the first. */
    private Map<String, String> attachments;

    /** An empty store. */
    public SecurityObjectStore() {
    }

    private Map<String, SecurityObject> ofKind(final SecurityObjectKind kind) {
        final Map<String, SecurityObject> held = objects == null ? null : objects.get(kind);
        return held != null ? held : Collections.<String, SecurityObject>emptyMap();
    }

    /** The object of this kind and exact name, or null. */
    public synchronized SecurityObject get(final SecurityObjectKind kind, final String name) {
        return name == null ? null : ofKind(kind).get(name);
    }

    /** Adds an object, replacing any of the same kind and name. */
    public synchronized void add(final SecurityObject object) {
        if (objects == null) {
            objects = new EnumMap<>(SecurityObjectKind.class);
        }
        Map<String, SecurityObject> held = objects.get(object.getKind());
        if (held == null) {
            held = new HashMap<>();
            objects.put(object.getKind(), held);
        }
        held.put(object.getName(), object);
    }

    /** Removes the object of this kind and exact name, answering it, or null when there was none. */
    public synchronized SecurityObject remove(final SecurityObjectKind kind, final String name) {
        return ofKind(kind).remove(name);
    }

    /** Every object of a kind. */
    public synchronized List<SecurityObject> list(final SecurityObjectKind kind) {
        return new ArrayList<>(ofKind(kind).values());
    }

    /**
     * The policy of a kind attached to a user.
     *
     * @param kind     the policy's kind as attachments record it, e.g. {@code PASSWORD_POLICY}
     * @param userName the user's name, as the account holds it
     * @return the policy's qualified name, or null when the user holds none of its own
     */
    public String userPolicy(final String kind, final String userName) {
        return attachment(kind + "|USER|" + userName);
    }

    /** What is attached under a key, e.g. the password policy of a user, or null. */
    public synchronized String attachment(final String key) {
        return attachments == null ? null : attachments.get(key);
    }

    /** Records an attachment. */
    public synchronized void attach(final String key, final String value) {
        if (attachments == null) {
            attachments = new HashMap<>();
        }
        attachments.put(key, value);
    }

    /** Removes an attachment. */
    public synchronized void detach(final String key) {
        if (attachments != null) {
            attachments.remove(key);
        }
    }

    /** Every attachment. */
    public synchronized Map<String, String> attachments() {
        return attachments == null ? new HashMap<String, String>() : new HashMap<>(attachments);
    }
}
