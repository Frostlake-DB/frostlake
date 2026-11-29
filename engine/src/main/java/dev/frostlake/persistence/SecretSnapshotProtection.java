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

import dev.frostlake.metastore.model.SecurityObjectKind;
import dev.frostlake.security.StoredSecretCipher;

import java.util.List;
import java.util.Map;

/**
 * The values of the secrets in a snapshot as it lies on disk: written encrypted where the engine has a key
 * (see {@link StoredSecretCipher}), and read back as they were. Every text a secret holds is written so - its
 * string, its password, its tokens and the user name beside them - in the schemas the snapshot holds and in those
 * it keeps for UNDROP.
 */
final class SecretSnapshotProtection {

    private SecretSnapshotProtection() {
    }

    /** Encrypts the secrets' values of a snapshot about to be written. */
    static void protect(final CatalogSnapshot snapshot, final StoredSecretCipher cipher) {
        if (cipher != null) {
            walk(snapshot, cipher, true);
        }
    }

    /** Decrypts the secrets' values of a snapshot just read; one written under a key is not read without it. */
    static void reveal(final CatalogSnapshot snapshot, final StoredSecretCipher cipher) {
        walk(snapshot, cipher, false);
    }

    private static void walk(final CatalogSnapshot snapshot, final StoredSecretCipher cipher,
                             final boolean protect) {
        each(snapshot.securityObjects, cipher, protect);
        databases(snapshot.databases, cipher, protect);
        if (snapshot.droppedObjects != null) {
            for (final DroppedObjectSnapshot dropped : snapshot.droppedObjects) {
                if (dropped.droppedDatabase != null) {
                    schemas(dropped.droppedDatabase.schemas, cipher, protect);
                }
                if (dropped.schema != null) {
                    each(dropped.schema.securityObjects, cipher, protect);
                }
            }
        }
    }

    private static void databases(final List<DatabaseSnapshot> databases, final StoredSecretCipher cipher,
                                  final boolean protect) {
        if (databases != null) {
            for (final DatabaseSnapshot database : databases) {
                schemas(database.schemas, cipher, protect);
            }
        }
    }

    private static void schemas(final List<SchemaSnapshot> schemas, final StoredSecretCipher cipher,
                                final boolean protect) {
        if (schemas != null) {
            for (final SchemaSnapshot schema : schemas) {
                each(schema.securityObjects, cipher, protect);
            }
        }
    }

    private static void each(final List<SecurityObjectSnapshot> objects, final StoredSecretCipher cipher,
                             final boolean protect) {
        if (objects == null) {
            return;
        }
        for (final SecurityObjectSnapshot object : objects) {
            if (!SecurityObjectKind.SECRET.name().equals(object.kind) || object.properties == null) {
                continue;
            }
            for (final Map.Entry<String, Object> property : object.properties.entrySet()) {
                if (property.getValue() instanceof String) {
                    final String text = (String) property.getValue();
                    property.setValue(protect ? StoredSecretCipher.protect(cipher, text)
                        : StoredSecretCipher.reveal(cipher, text));
                }
            }
        }
    }
}
