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
package dev.frostlake.executor;

import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.QualifiedName;
import dev.frostlake.metastore.model.ExternalVolume;
import dev.frostlake.metastore.model.Integration;
import dev.frostlake.metastore.model.IntegrationKind;
import dev.frostlake.metastore.model.PropertyValue;
import dev.frostlake.metastore.model.Schema;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * The system functions that check an object against the outside world it points at: SYSTEM$VERIFY_EXTERNAL_VOLUME,
 * SYSTEM$VALIDATE_STORAGE_INTEGRATION, SYSTEM$VERIFY_CATALOG_INTEGRATION, SYSTEM$EXTERNAL_TABLE_PIPE_STATUS and
 * SYSTEM$GENERATE_SCIM_ACCESS_TOKEN. Each names one object, which has to exist and be of the function's kind: an
 * external volume and an external table are named as an identifier is, an integration exactly as it is stored
 * (documented). A NULL argument answers NULL. There is no storage, catalog or identity provider behind an embedded
 * engine, so an object that is there passes every check, and the answer has the shape its function documents.
 */
public final class IntegrationChecks {

    /** The actions SYSTEM$VALIDATE_STORAGE_INTEGRATION reports for {@code all}, in the documented order. */
    private static final List<String> ALL_ACTIONS = Arrays.asList("READ", "DELETE", "LIST", "WRITE");

    private static final String PASSED = "PASSED";
    private static final String SKIPPED = "SKIPPED";

    private IntegrationChecks() {
    }

    /**
     * SYSTEM$VERIFY_EXTERNAL_VOLUME: the volume's active storage location - its first - and the result of each step
     * of the verification, the reads and writes skipped for a volume that allows no writes, the provider's own
     * steps skipped for another provider.
     *
     * @param catalog the catalog the volume is looked up in
     * @param written the volume's name as written, or null
     * @return the verification as JSON text, or null for a NULL name
     */
    public static String verifyExternalVolume(final Catalog catalog, final Object written) {
        if (written == null) {
            return null;
        }
        final String name = SqlIdentifiers.canonicalText(String.valueOf(written).trim());
        final ExternalVolume volume = catalog.getExternalVolumes().find(name);
        if (volume == null) {
            throw new RuntimeException(SqlCompilationError.of("External volume '" + name
                + "' does not exist or not authorized."));
        }
        final Map<String, PropertyValue> location = volume.getStorageLocations().get(0);
        final String provider = text(location, "STORAGE_PROVIDER").toUpperCase(Locale.ROOT);
        final boolean azure = "AZURE".equals(provider);
        final String transfer = volume.isAllowWrites() ? PASSED : SKIPPED;
        final StringBuilder json = new StringBuilder("{\n  \"success\": true");
        member(json, "storageLocationSelectionResult", PASSED);
        member(json, "storageLocationName", text(location, "NAME"));
        member(json, "servicePrincipalProperties", "");
        member(json, "location", text(location, "STORAGE_BASE_URL"));
        if (azure) {
            member(json, "storageAccount", azureAccount(text(location, "STORAGE_BASE_URL")));
        }
        member(json, "region", "");
        member(json, "writeResult", transfer);
        member(json, "readResult", transfer);
        member(json, "listResult", transfer);
        member(json, "deleteResult", transfer);
        member(json, "awsRoleArnValidationResult", provider.startsWith("S3") ? PASSED : SKIPPED);
        member(json, "azureGetUserDelegationKeyResult", azure ? PASSED : SKIPPED);
        return json.append("\n}").toString();
    }

    /**
     * SYSTEM$VALIDATE_STORAGE_INTEGRATION: the status of the action asked for - read, write, list or delete, or
     * all of them - over a storage integration. Any other action is refused by its value.
     *
     * @param catalog the catalog the integration is looked up in
     * @param args    the integration's name, the storage path, the test file's name and the action
     * @return the validation as JSON text, or null when an argument is NULL
     */
    public static String validateStorageIntegration(final Catalog catalog, final List<Object> args) {
        for (final Object argument : args) {
            if (argument == null) {
                return null;
            }
        }
        requireIntegration(catalog, args.get(0), IntegrationKind.STORAGE, null);
        final String action = String.valueOf(args.get(3)).trim().toUpperCase(Locale.ROOT);
        final List<String> actions = "ALL".equals(action) ? ALL_ACTIONS : Arrays.asList(action);
        if (!"ALL".equals(action) && !ALL_ACTIONS.contains(action)) {
            throw new RuntimeException(SqlCompilationError.of("Invalid value [" + args.get(3)
                + "] for function 'SYSTEM$VALIDATE_STORAGE_INTEGRATION', parameter 4:"
                + " must be one of read, write, list, delete, all"));
        }
        final StringBuilder json = new StringBuilder("{\n  \"status\" : \"success\",\n  \"actions\" : {");
        for (int i = 0; i < actions.size(); i++) {
            json.append(i > 0 ? "," : "").append("\n    \"").append(actions.get(i))
                .append("\" : {\n      \"status\" : \"success\"\n    }");
        }
        return json.append("\n  }\n}").toString();
    }

    /**
     * SYSTEM$VERIFY_CATALOG_INTEGRATION: a catalog integration that is there verifies.
     *
     * @param catalog the catalog the integration is looked up in
     * @param written the integration's name as stored, or null
     * @return the verification as JSON text, or null for a NULL name
     */
    public static String verifyCatalogIntegration(final Catalog catalog, final Object written) {
        if (written == null) {
            return null;
        }
        requireIntegration(catalog, written, IntegrationKind.CATALOG, null);
        return "{\n  \"success\" : true\n}";
    }

    /**
     * SYSTEM$EXTERNAL_TABLE_PIPE_STATUS: the refresh status of an external table, which queues nothing here.
     *
     * @param catalog the catalog the table is looked up in
     * @param written the table's name as written, or null
     * @return the status as JSON text, or null for a NULL name
     */
    public static String externalTablePipeStatus(final Catalog catalog, final Object written) {
        if (written == null) {
            return null;
        }
        final String[] parts = SqlIdentifiers.canonicalTextParts(String.valueOf(written).trim());
        final Schema owner = catalog.requireOwningSchema(QualifiedName.of(parts));
        final String name = parts[parts.length - 1];
        if (!owner.hasTable(name) || owner.getTable(name).getExternalMetadata() == null) {
            throw new RuntimeException(SqlCompilationError.doesNotExist("External table", owner.qualifiedName(name)));
        }
        return "{\"executionState\":\"RUNNING\",\"pendingFileCount\":0}";
    }

    /**
     * SYSTEM$GENERATE_SCIM_ACCESS_TOKEN: a new token for a SCIM security integration, the token itself as text.
     *
     * @param catalog the catalog the integration is looked up in
     * @param written the integration's name as stored, or null
     * @return the token, or null for a NULL name
     */
    public static String generateScimAccessToken(final Catalog catalog, final Object written) {
        if (written == null) {
            return null;
        }
        requireIntegration(catalog, written, IntegrationKind.SECURITY, "SCIM");
        return "ver:1-hint:" + (UUID.randomUUID().getMostSignificantBits() & Long.MAX_VALUE) + "-"
            + UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "");
    }

    /** The integration a function names, of the kind - and, where one is asked, the TYPE - the function works on. */
    private static Integration requireIntegration(final Catalog catalog, final Object written,
                                                  final IntegrationKind kind, final String type) {
        final String name = String.valueOf(written);
        final Integration integration = catalog.getIntegrations().find(name);
        if (integration == null || integration.getKind() != kind
                || type != null && !type.equalsIgnoreCase(integration.text("TYPE"))) {
            throw new RuntimeException(SqlCompilationError.of("Integration '" + name
                + "' does not exist or not authorized."));
        }
        return integration;
    }

    private static String text(final Map<String, PropertyValue> properties, final String key) {
        final PropertyValue value = properties.get(key);
        return value == null || value.getText() == null ? "" : value.getText();
    }

    /** The storage account an Azure base URL names: the first label of its host. */
    private static String azureAccount(final String baseUrl) {
        final int host = baseUrl.indexOf("://");
        final String rest = host < 0 ? baseUrl : baseUrl.substring(host + 3);
        final int dot = rest.indexOf('.');
        return dot < 0 ? rest : rest.substring(0, dot);
    }

    private static void member(final StringBuilder json, final String key, final String value) {
        json.append(",\n  \"").append(key).append("\": ");
        PropertyValue.appendJsonString(json, value);
    }
}
