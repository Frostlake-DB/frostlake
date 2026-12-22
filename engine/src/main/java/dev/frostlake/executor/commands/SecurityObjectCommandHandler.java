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

import dev.frostlake.executor.ConditionalDdlOutcome;
import dev.frostlake.executor.LeadingCommentOffset;
import dev.frostlake.executor.ParseTreeText;
import dev.frostlake.executor.QueryExecutor;
import dev.frostlake.executor.SessionZone;
import dev.frostlake.executor.ShowResultHelpers;
import dev.frostlake.executor.SqlCompilationError;
import dev.frostlake.executor.SqlIdentifiers;
import dev.frostlake.executor.SqlStringLiterals;
import dev.frostlake.functions.scalar.SharedFunctionHelpers;
import dev.frostlake.metastore.Catalog;
import dev.frostlake.metastore.GrantNames;
import dev.frostlake.metastore.QualifiedName;
import dev.frostlake.metastore.model.Database;
import dev.frostlake.metastore.model.Integration;
import dev.frostlake.metastore.model.IntegrationKind;
import dev.frostlake.metastore.model.Privilege;
import dev.frostlake.metastore.model.Schema;
import dev.frostlake.metastore.model.SecurityObject;
import dev.frostlake.metastore.model.SecurityObjectKind;
import dev.frostlake.metastore.model.SecurityObjectStore;
import dev.frostlake.metastore.model.SecurityPropertySpec;
import dev.frostlake.metastore.model.SecurityPropertySpecs;
import dev.frostlake.metastore.model.SecurityPropertyType;
import dev.frostlake.metastore.model.User;
import dev.frostlake.parser.FrostlakeLexer;
import dev.frostlake.parser.FrostlakeParser;
import dev.frostlake.parser.PropertyListKeys;
import dev.frostlake.parser.UnmodelledDropKind;
import dev.frostlake.security.SecurityManager;
import dev.frostlake.storage.ResultSet;
import dev.frostlake.storage.ResultSetColumn;
import dev.frostlake.storage.Row;
import dev.frostlake.types.NumericType;
import dev.frostlake.types.StringType;

import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.tree.ParseTree;
import org.antlr.v4.runtime.tree.TerminalNode;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * CREATE, ALTER, DROP, SHOW and DESCRIBE of network rules, network policies, password, session, authentication and
 * packages policies and secrets, and the attachment of a password policy or a network policy to the account or to a
 * user. A session, an authentication and a packages policy's DROP, SHOW and DESCRIBE are read with the kinds that
 * model no object, and reach it through {@link #dropFound}, {@link #showRows} and {@link #describeModelled}.
 *
 * <p>The objects have no behaviour: nothing here authenticates, allows or blocks anyone. They are recorded so that
 * scripts that set an account up can create, describe, alter and drop them as they would on a real account. A
 * property is checked against its kind's documented set ({@link SecurityPropertySpecs}); one the kind does not have
 * is refused as an invalid property of the kind. A secret's credential — its password, secret string or OAuth
 * refresh token — is kept and never shown back by any listing or description.
 */
public final class SecurityObjectCommandHandler {

    private static final String ACCOUNT = "ACCOUNT";
    private static final String LANGUAGE = "LANGUAGE";
    private static final String PYTHON = "PYTHON";

    /** The capitalized prefix an authentication policy's refusals open with. */
    private static final String COMPILATION_ERROR = "SQL Compilation Error:";

    /** What DESCRIBE AUTHENTICATION POLICY shows of the MFA settings, as value and as default. */
    private static final String MFA_POLICY_DEFAULT =
        "{ALLOWED_METHODS=[ALL], ENFORCE_MFA_ON_EXTERNAL_AUTHENTICATION=NONE}";

    private static final String PASSWORD_POLICY_PREFIX = "PASSWORD_POLICY|";
    private static final String NETWORK_POLICY_PREFIX = "NETWORK_POLICY|";
    /** The scopes an account's authentication or session policy is set for besides the whole account. */
    private static final String PERSON_USERS = "PERSON_USERS";
    private static final String SERVICE_USERS = "SERVICE_USERS";
    private static final String AUTHENTICATION_POLICY_PREFIX = "AUTHENTICATION_POLICY|";
    private static final String SESSION_POLICY_PREFIX = "SESSION_POLICY|";
    /** The prefixes of every kind of policy the account or a user holds. */
    private static final String[] HOLDER_POLICY_PREFIXES = {NETWORK_POLICY_PREFIX, PASSWORD_POLICY_PREFIX,
        AUTHENTICATION_POLICY_PREFIX, SESSION_POLICY_PREFIX};
    private static final String NETWORK_RULE_LIST = "_NETWORK_RULE_LIST";
    /** What a policy's description shows in a cell that holds nothing. */
    private static final String NO_VALUE = "null";

    /**
     * The key a user's network policy is attached under.
     *
     * @param userName the user's name, as the account holds it
     * @return the attachment's key
     */
    static String userNetworkPolicyKey(final String userName) {
        return NETWORK_POLICY_PREFIX + "USER|" + userName;
    }

    /**
     * Takes the policies attached to a user off as the user goes: a dropped or replaced user holds no policy, so
     * the policies it held may be dropped.
     *
     * @param catalog the catalog
     * @param userName the user's name, as the account holds it
     */
    static void forgetUser(final Catalog catalog, final String userName) {
        for (final String prefix : HOLDER_POLICY_PREFIXES) {
            catalog.getSecurityObjects().detach(prefix + "USER|" + userName);
        }
    }

    /**
     * The password policy a user's new password is held to: the user's own, else the account's.
     *
     * @param catalog  the catalog
     * @param userName the user's name, as the account holds it
     * @return the policy, or null when the built-in one governs
     */
    static SecurityObject passwordPolicyOf(final Catalog catalog, final String userName) {
        final SecurityObjectStore account = catalog.getSecurityObjects();
        String attached = account.attachment(PASSWORD_POLICY_PREFIX + "USER|" + userName);
        if (attached == null) {
            attached = account.attachment(PASSWORD_POLICY_PREFIX + ACCOUNT);
        }
        if (attached == null) {
            return null;
        }
        try {
            final QualifiedName name = QualifiedName.parse(attached);
            return catalog.databaseExact(name.part(0)).schemaExact(name.part(1)).getSecurityObjects()
                .get(SecurityObjectKind.PASSWORD_POLICY, name.last());
        } catch (final RuntimeException gone) {
            // The policy's database or schema is no longer there: no policy of its own governs.
            return null;
        }
    }

    /**
     * Moves the policies attached to a user to the name the user is renamed to.
     *
     * @param catalog the catalog
     * @param oldName the name the user had, as the account held it
     * @param newName the name the user has now, as the account holds it
     */
    static void renameUser(final Catalog catalog, final String oldName, final String newName) {
        final SecurityObjectStore account = catalog.getSecurityObjects();
        for (final String prefix : HOLDER_POLICY_PREFIXES) {
            final String attached = account.attachment(prefix + "USER|" + oldName);
            if (attached != null) {
                account.detach(prefix + "USER|" + oldName);
                account.attach(prefix + "USER|" + newName, attached);
            }
        }
    }

    private final Catalog catalog;
    private final QueryExecutor queryExecutor;

    /**
     * @param catalog the catalog the objects are recorded in
     * @param queryExecutor the executor whose session variables a tag value may read
     */
    public SecurityObjectCommandHandler(final Catalog catalog, final QueryExecutor queryExecutor) {
        this.catalog = catalog;
        this.queryExecutor = queryExecutor;
    }

    // ---- CREATE / ALTER / DROP ---------------------------------------------------------------------------------

    /**
     * Runs one CREATE, ALTER or DROP of these kinds, or an attachment of a policy to the account or a user.
     *
     * @param ctx the statement
     * @return null: the statement answers with its status sentence
     */
    public Object handle(final FrostlakeParser.SecurityObjectStatementContext ctx) {
        if (ctx.ACCOUNT() != null || ctx.USER() != null) {
            return attach(ctx);
        }
        final SecurityObjectKind kind = kindOf(ctx);
        if (ctx.CREATE() != null) {
            return create(ctx, kind);
        }
        if (ctx.DROP() != null) {
            return drop(ctx, kind);
        }
        return alter(ctx, kind);
    }

    /**
     * The kind of object a statement names.
     *
     * @param ctx the statement
     * @return its kind
     */
    static SecurityObjectKind kindOf(final FrostlakeParser.SecurityObjectStatementContext ctx) {
        if (ctx.RULE() != null) {
            return SecurityObjectKind.NETWORK_RULE;
        }
        if (ctx.NETWORK() != null) {
            return SecurityObjectKind.NETWORK_POLICY;
        }
        if (ctx.SESSION() != null) {
            return SecurityObjectKind.SESSION_POLICY;
        }
        if (ctx.AUTHENTICATION() != null) {
            return SecurityObjectKind.AUTHENTICATION_POLICY;
        }
        if (ctx.PACKAGES() != null) {
            return SecurityObjectKind.PACKAGES_POLICY;
        }
        return ctx.SECRET() != null ? SecurityObjectKind.SECRET : SecurityObjectKind.PASSWORD_POLICY;
    }

    /**
     * Whether a kind's names are shared with the other policies of its schema: a password, a session, an
     * authentication or a packages policy's.
     *
     * @param kind the kind
     * @return whether it shares them
     */
    static boolean sharesPolicyNames(final SecurityObjectKind kind) {
        return kind == SecurityObjectKind.PASSWORD_POLICY || kind == SecurityObjectKind.SESSION_POLICY
            || kind == SecurityObjectKind.AUTHENTICATION_POLICY || kind == SecurityObjectKind.PACKAGES_POLICY;
    }

    private Schema owningSchema(final FrostlakeParser.QualifiedNameContext name) {
        return catalog.requireOwningSchema(QualifiedName.of(ParseTreeText.qualifiedNameParts(name)));
    }

    private static String lastPart(final FrostlakeParser.QualifiedNameContext name) {
        final String[] parts = ParseTreeText.qualifiedNameParts(name);
        return parts[parts.length - 1];
    }

    private SecurityObjectStore store(final SecurityObjectKind kind, final Schema schema) {
        return kind.isSchemaObject() ? schema.getSecurityObjects() : catalog.getSecurityObjects();
    }

    private static String display(final SecurityObjectKind kind, final Schema schema, final String name) {
        return kind.isSchemaObject() ? schema.qualifiedName(name) : name;
    }

    private static RuntimeException missing(final SecurityObjectKind kind, final Schema schema, final String name) {
        return new RuntimeException(SqlCompilationError.doesNotExist(kind.noun(), display(kind, schema, name)));
    }

    /**
     * Whether the session is told about a schema's security object: SHOW lists and DESCRIBE answers only what the
     * role holds some privilege on, with USAGE on its database and schema, or owns (the SHOW usage note: "only
     * returns objects for which the current user's current role has been granted at least one access privilege"),
     * as for every other schema object.
     *
     * @param security the session's security manager, or null when none is installed
     * @param kind the object's kind
     * @param schema the schema holding it
     * @param object the object
     * @return whether it is shown
     */
    static boolean sees(final SecurityManager security, final SecurityObjectKind kind, final Schema schema,
                        final SecurityObject object) {
        return security == null
            || security.sees(kind.name(), schema.qualifiedName(object.getName()), object.getOwner());
    }

    /** Whether the session sees a network policy: SHOW lists it and DESCRIBE answers it (see {@link #sees}). */
    private boolean seesNetworkPolicy(final SecurityObject policy) {
        final SecurityManager security = queryExecutor.getSecurityManager();
        return security == null || security.sees(SecurityObjectKind.NETWORK_POLICY.name(), policy.getName(),
            policy.getOwner());
    }

    private Object create(final FrostlakeParser.SecurityObjectStatementContext ctx, final SecurityObjectKind kind) {
        if (ctx.or_replace() != null && ctx.if_not_exists() != null) {
            throw new RuntimeException(SqlCompilationError.of("options IF NOT EXISTS and OR REPLACE are incompatible."));
        }
        final Schema schema = kind.isSchemaObject() ? owningSchema(ctx.qualifiedName(0)) : null;
        final String name = kind.isSchemaObject() ? lastPart(ctx.qualifiedName(0))
            : SqlIdentifiers.canonical(ctx.identifier(0));
        if (schema != null) {
            final boolean plain = ctx.or_replace() == null && ctx.if_not_exists() == null && ctx.or_alter() == null;
            queryExecutor.refuseHiddenName(kind.name(), nameParts(ctx, kind, name), false,
                plain ? null : Privilege.valueOf("CREATE_" + kind.name()));
        }
        final SecurityObjectStore store = store(kind, schema);
        final SecurityObject existing = store.get(kind, name);
        // A password or a session policy shares its name with the schema's other policies (live-verified).
        final String otherPolicy = schema != null && sharesPolicyNames(kind) && existing == null
            ? schema.policyKindHolding(name) : null;
        // A plain CREATE over a name that is taken is refused for the name before the privilege is asked.
        final boolean plainOverTaken = ctx.or_replace() == null && ctx.if_not_exists() == null
            && ctx.or_alter() == null && (existing != null || otherPolicy != null);
        if (schema != null && !plainOverTaken) {
            queryExecutor.requireCreatePrivilege(Privilege.valueOf("CREATE_" + kind.name()), schema);
        } else if (schema == null) {
            AccountPrivileges.requireOnAccount(queryExecutor, catalog, Privilege.CREATE_NETWORK_POLICY);
        }
        if (kind == SecurityObjectKind.PACKAGES_POLICY) {
            requirePython(ctx);
        }
        final Map<String, Object> properties = read(kind, ctx.securityProperty());
        if (kind == SecurityObjectKind.NETWORK_POLICY) {
            requireIngressRules(properties, name);
        }
        if (kind == SecurityObjectKind.AUTHENTICATION_POLICY) {
            resolveListSettings(properties, null);
        }
        if (existing != null && ctx.or_alter() != null) {
            // Altering an object it finds needs OWNERSHIP of it, as replacing it does (documented).
            queryExecutor.requireOwnershipToReplace(kind.name(), nameParts(ctx, kind, name));
            recreateInPlace(existing, properties);
            // An object found is altered, and the statement answers as an ALTER does.
            ConditionalDdlOutcome.alteredInPlace();
            return null;
        }
        if (existing != null && ctx.or_replace() != null) {
            // Replacing an object needs OWNERSHIP of it.
            queryExecutor.requireOwnershipToReplace(kind.name(), nameParts(ctx, kind, name));
        }
        // A password, an authentication or a session policy set on the account or on a user is not replaced.
        if (existing != null && ctx.or_replace() != null && kind.isSchemaObject() && holderPrefix(kind) != null
                && isAttached(holderPrefix(kind), display(kind, schema, name))) {
            throw policyInUse(name);
        }
        if (existing != null && ctx.or_replace() != null && kind == SecurityObjectKind.NETWORK_RULE) {
            NetworkRuleAssociations.requireFree(catalog, schema, name);
        }
        if (otherPolicy != null && ctx.or_replace() != null) {
            throw new RuntimeException(SqlCompilationError.PREFIX + " Object found is of type '" + otherPolicy
                + "', not specified type '" + kind.name() + "'.");
        }
        if ((existing != null || otherPolicy != null) && ctx.or_replace() == null) {
            if (ctx.if_not_exists() != null) {
                ConditionalDdlOutcome.createSkipped();
                return null;
            }
            final String written = kind.isSchemaObject()
                ? String.join(".", ParseTreeText.qualifiedNameParts(ctx.qualifiedName(0))) : name;
            throw new RuntimeException(SqlCompilationError.of("Object '"
                + SqlIdentifiers.spellAlreadyCanonicalPath(written) + "' already exists."));
        }
        if (kind == SecurityObjectKind.SECRET && properties.get("API_AUTHENTICATION") != null
                && properties.get("TYPE") != null && !SecurityPropertySpecs.secretCreateProperties(
                    properties.get("TYPE").toString()).contains("API_AUTHENTICATION")) {
            // The integration is looked up before the secret's type refuses the property (live-verified).
            new IntegrationReferences(catalog).requireAuthenticationIntegration(
                properties.get("API_AUTHENTICATION").toString());
        }
        if (kind == SecurityObjectKind.NETWORK_POLICY) {
            readAddresses(properties);
        }
        requireCreatable(kind, properties);
        if (kind == SecurityObjectKind.SECRET && properties.get("API_AUTHENTICATION") != null) {
            // The integration a secret authenticates through has to exist and to suit the secret's type.
            final Object scopes = properties.get("OAUTH_SCOPES");
            new IntegrationReferences(catalog).requireSecretAuthentication(String.valueOf(properties.get("TYPE")),
                properties.get("API_AUTHENTICATION").toString(),
                scopes == null ? new ArrayList<String>() : asStrings(scopes));
        }
        final SecurityObject created = new SecurityObject(kind, name);
        created.setOwner(catalog.currentRoleForOwner());
        if (kind == SecurityObjectKind.NETWORK_RULE && !properties.containsKey("MODE")) {
            created.setProperty("MODE", "INGRESS");
        }
        for (final SecurityPropertySpec spec : SecurityPropertySpecs.of(kind)) {
            // A list left out holds its default: a rule's values and a session policy's roles (live-verified).
            final Object unset = SecurityPropertySpecs.unsetValue(spec.getName());
            if (unset != null && !properties.containsKey(spec.getName())) {
                created.setProperty(spec.getName(), unset);
            }
        }
        if (kind == SecurityObjectKind.PACKAGES_POLICY) {
            created.setProperty(LANGUAGE, PYTHON);
        }
        apply(created, properties);
        store.add(created);
        if (existing == null) {
            // A new object takes the name: the privileges a dropped one of that name left recorded are not its own
            // (see GrantNames#created); an object it replaces keeps them.
            GrantNames.created(catalog, kind.name(), schema != null ? schema.qualifiedName(name) : name);
        }
        return created(kind, name);
    }

    /**
     * A packages policy's language, which is PYTHON alone: any other word is no value of the languages a function
     * is written in, {@code invalid property 'JAVA' for 'FUNCTION_LANGUAGE'} (live-verified).
     */
    private static void requirePython(final FrostlakeParser.SecurityObjectStatementContext ctx) {
        final FrostlakeParser.IdentifierContext language = ctx.identifier(0);
        if (language.getStart().getType() == FrostlakeLexer.QUOTED_IDENTIFIER) {
            // A quoted word is read as no language: it is refused, and the token after it (live-verified).
            final Token after = !ctx.securityProperty().isEmpty() ? ctx.securityProperty(0).getStart()
                : ctx.SEMI() != null ? ctx.SEMI().getSymbol() : null;
            throw new RuntimeException(SqlCompilationError.of(syntaxLine(language.getStart())
                + "\n" + (after != null ? syntaxLine(after) : endOfInputLine(language.getStop()))));
        }
        final String word = SqlIdentifiers.canonical(language);
        if (!PYTHON.equals(word)) {
            throw new RuntimeException(SqlCompilationError.invalidPropertyFor(word, "FUNCTION_LANGUAGE"));
        }
    }

    /**
     * The sentence a CREATE answers with: a network rule or a network policy "is created", a password, an
     * authentication and a packages policy are "created successfully" under their quoted name, a session policy as
     * well with a full stop after it, and a secret takes the common sentence.
     */
    private static ResultSet created(final SecurityObjectKind kind, final String name) {
        final String sentence;
        if (kind == SecurityObjectKind.NETWORK_RULE || kind == SecurityObjectKind.NETWORK_POLICY) {
            sentence = kind.noun() + " " + name + " is created.";
        } else if (kind == SecurityObjectKind.PASSWORD_POLICY || kind == SecurityObjectKind.AUTHENTICATION_POLICY
                || kind == SecurityObjectKind.PACKAGES_POLICY) {
            sentence = kind.noun() + " '" + name + "' created successfully";
        } else if (kind == SecurityObjectKind.SESSION_POLICY) {
            sentence = kind.noun() + " '" + name + "' created successfully.";
        } else {
            return null;
        }
        return new ResultSet(columns("status"), Collections.singletonList(new Row(Arrays.<Object>asList(sentence))));
    }

    /** The properties a CREATE must carry: a TYPE for a network rule or a secret, and what a secret's type needs. */
    private static void requireCreatable(final SecurityObjectKind kind, final Map<String, Object> properties) {
        if (kind != SecurityObjectKind.NETWORK_RULE && kind != SecurityObjectKind.SECRET) {
            return;
        }
        final Object type = properties.get("TYPE");
        if (type == null) {
            throw new RuntimeException(SqlCompilationError.of("Missing option(s): [TYPE]"));
        }
        if (kind == SecurityObjectKind.NETWORK_RULE) {
            // A rule's type decides the modes it takes and how its values read (see NetworkRuleChecks).
            final Object mode = properties.containsKey("MODE") ? properties.get("MODE") : "INGRESS";
            NetworkRuleChecks.requireMode(type.toString(), mode.toString());
            if (properties.get("VALUE_LIST") != null) {
                NetworkRuleChecks.requireValues(type.toString(), asStrings(properties.get("VALUE_LIST")));
            }
            return;
        }
        final List<String> takes = SecurityPropertySpecs.secretCreateProperties(type.toString());
        for (final String property : properties.keySet()) {
            if (!"TYPE".equals(property) && !takes.contains(property)) {
                throw new RuntimeException(wrongTypeProperty(property, type.toString()));
            }
        }
        final List<String> absent = new ArrayList<>();
        for (final String required : SecurityPropertySpecs.secretRequiredProperties(type.toString())) {
            if (!properties.containsKey(required)) {
                absent.add(required);
            }
        }
        if (!absent.isEmpty()) {
            throw new RuntimeException(SqlCompilationError.of("Missing option(s): " + absent));
        }
    }

    /**
     * CREATE OR ALTER over an existing network rule or network policy: the statement tells the whole object, so a
     * rule's value list and comment it leaves out are emptied, and so are a policy's two IP lists and its comment,
     * while a rule list of the policy it leaves out is kept.
     * A network rule's TYPE and MODE cannot change; a MODE left out changes nothing (live-verified).
     */
    private static void recreateInPlace(final SecurityObject existing, final Map<String, Object> properties) {
        final Map<String, Object> changes = new LinkedHashMap<>(properties);
        if (existing.getKind() == SecurityObjectKind.NETWORK_RULE) {
            for (final String fixed : new String[] {"TYPE", "MODE"}) {
                final boolean kept = "MODE".equals(fixed) && !properties.containsKey(fixed);
                if (!kept && !existing.getProperty(fixed).equals(properties.get(fixed))) {
                    throw new RuntimeException(SqlCompilationError.PREFIX + " Property '" + fixed
                        + "' cannot be changed in CREATE OR ALTER.");
                }
            }
            if (properties.get("VALUE_LIST") != null) {
                NetworkRuleChecks.requireValues(existing.text("TYPE"), asStrings(properties.get("VALUE_LIST")));
            }
            if (!changes.containsKey("VALUE_LIST")) {
                changes.put("VALUE_LIST", new ArrayList<String>());
            }
            if (!changes.containsKey("COMMENT")) {
                changes.put("COMMENT", null);
            }
        }
        if (existing.getKind() == SecurityObjectKind.NETWORK_POLICY) {
            readAddresses(changes);
            // A rule list the statement leaves out stays as it was, where an IP list and the comment are emptied.
            for (final String told : new String[] {"ALLOWED_IP_LIST", "BLOCKED_IP_LIST", "COMMENT"}) {
                if (!changes.containsKey(told)) {
                    changes.put(told, null);
                }
            }
        }
        if (existing.getKind() == SecurityObjectKind.AUTHENTICATION_POLICY) {
            // The statement tells the whole policy: a list setting it leaves out is at its defaults (live-verified),
            // and so is every other property, as the account documents it.
            for (final String setting : listSettings()) {
                if (!changes.containsKey(setting)) {
                    changes.put(setting, null);
                }
            }
            for (final SecurityPropertySpec spec : SecurityPropertySpecs.of(SecurityObjectKind.AUTHENTICATION_POLICY)) {
                if (!changes.containsKey(spec.getName())) {
                    changes.put(spec.getName(), SecurityPropertySpecs.unsetValue(spec.getName()));
                }
            }
        }
        changes.remove("TYPE");
        changes.remove("MODE");
        apply(existing, changes);
    }

    /** An authentication policy's settings that are lists of properties, CLIENT_POLICY first. */
    private static List<String> listSettings() {
        final List<String> settings = new ArrayList<>();
        settings.add(AuthenticationPolicyLists.CLIENT_POLICY);
        settings.addAll(AuthenticationPolicyLists.SETTINGS);
        return settings;
    }

    /**
     * Judges the list settings a statement writes for an authentication policy and leaves each as the policy will hold
     * it: over its defaults for a CREATE, and for an ALTER … SET over what the policy holds where the setting changes
     * only the properties written, over its defaults where it is replaced (see {@link AuthenticationPolicyLists}).
     *
     * @param properties what the statement writes, its list settings replaced by their properties
     * @param altered    the policy an ALTER changes, or null for a CREATE
     */
    private void resolveListSettings(final Map<String, Object> properties, final SecurityObject altered) {
        for (final String setting : listSettings()) {
            if (!properties.containsKey(setting)) {
                continue;
            }
            final Map<String, Object> base = altered != null && AuthenticationPolicyLists.merges(setting)
                ? AuthenticationPolicyLists.held(altered, setting) : AuthenticationPolicyLists.defaults(setting);
            properties.put(setting, AuthenticationPolicyLists.resolve(setting, properties.get(setting), base,
                catalog));
        }
    }

    private static void apply(final SecurityObject target, final Map<String, Object> properties) {
        for (final Map.Entry<String, Object> property : properties.entrySet()) {
            target.setProperty(property.getKey(), property.getValue());
            if ("COMMENT".equals(property.getKey())) {
                target.setComment((String) property.getValue());
            }
        }
    }

    /** The properties a statement writes, each checked against its kind's documented set and value shape. */
    private Map<String, Object> read(final SecurityObjectKind kind,
                                     final List<FrostlakeParser.SecurityPropertyContext> written) {
        final Map<String, Object> properties = new LinkedHashMap<>();
        for (final FrostlakeParser.SecurityPropertyContext property : written) {
            final String key = property.optionKey().getText().toUpperCase(Locale.ROOT);
            if (kind == SecurityObjectKind.AUTHENTICATION_POLICY && PropertyListKeys.isListKey(key)) {
                // A list of properties of its own, judged once the statement knows what it starts from.
                if (properties.containsKey(key)) {
                    throw new RuntimeException(SqlCompilationError.duplicateProperty(key));
                }
                properties.put(key, AuthenticationPolicyLists.written(key, property));
                continue;
            }
            final SecurityPropertySpec spec = SecurityPropertySpecs.find(kind, key);
            if (spec == null) {
                throw new RuntimeException(SqlCompilationError.invalidPropertyFor(key, kind.name()));
            }
            if (properties.containsKey(key)) {
                throw new RuntimeException(SqlCompilationError.duplicateProperty(key));
            }
            if (property.dottedScopeName() != null) {
                // An agent scope's dotted name, judged as written once the other values are (see AgentSessionScopes).
                properties.put(key, ParseTreeText.getOriginalText(property.dottedScopeName()));
                continue;
            }
            if (leavesOut(kind, spec, property.securityPropertyValue())) {
                continue;
            }
            Object value = value(kind, spec, property.securityPropertyValue());
            if (key.endsWith(NETWORK_RULE_LIST)) {
                value = ruleReferences(asStrings(value));
            }
            if (key.endsWith("_SECONDARY_ROLES")) {
                value = secondaryRoles(key, asStrings(value));
            }
            if (SecurityPropertySpecs.SECURITY_INTEGRATIONS.equals(key)) {
                value = securityIntegrations(asStrings(value));
            }
            properties.put(key, value);
        }
        // An agent scope is looked up once every other value is judged (live-verified).
        final Object scope = properties.get(SecurityPropertySpecs.AGENT_RESTRICTED_SESSION_SCOPE);
        if (scope != null) {
            AgentSessionScopes.require(scope.toString());
        }
        if (kind == SecurityObjectKind.NETWORK_RULE && properties.get("MODE") != null) {
            final Object type = properties.get("TYPE");
            NetworkRuleChecks.requireKnownMode(type == null ? null : type.toString(),
                properties.get("MODE").toString());
        }
        return properties;
    }

    /**
     * Whether a property's value leaves the property out: the NULL or the Boolean a session variable holds, given to
     * one of an authentication policy's choices, keeps the choice as it was (live-verified).
     */
    private static boolean leavesOut(final SecurityObjectKind kind, final SecurityPropertySpec spec,
                                     final FrostlakeParser.SecurityPropertyValueContext v) {
        return spec != null && kind == SecurityObjectKind.AUTHENTICATION_POLICY
            && spec.getType() == SecurityPropertyType.CHOICE && v.NULL() != null
            && v.NULL().getSymbol() instanceof BoundVariableToken;
    }

    /**
     * What one of a network rule's or a secret's choices reads the NULL or the Boolean a session variable holds as: a
     * rule's TYPE as no type and its MODE as no mode, and a secret's as the value 'null'. The account answers a rule's
     * MODE and a secret's TYPE given one with an internal error, and the engine with these refusals.
     */
    private static Object boundNothing(final SecurityObjectKind kind, final String key) {
        if (kind == SecurityObjectKind.NETWORK_RULE && "TYPE".equals(key)) {
            throw NetworkRuleChecks.unknownType();
        }
        if (kind == SecurityObjectKind.NETWORK_RULE) {
            return "NULL";
        }
        throw invalidValue("null", key);
    }

    /**
     * The security integrations an authentication policy names: a list that holds ALL, written in capitals, is taken
     * as it is, and any other names integrations of the account that are there and enabled — the others refused
     * together, as written, {@code Security integrations [nosuch_si] do not exist or are inactive.}, {@code 'all'}
     * among them (live-verified).
     */
    private List<String> securityIntegrations(final List<String> written) {
        if (written.contains("ALL")) {
            return written;
        }
        final List<String> missing = new ArrayList<>();
        for (final String item : written) {
            final Integration integration = catalog.getIntegrations().find(SqlIdentifiers.canonicalText(item));
            if (integration == null || integration.getKind() != IntegrationKind.SECURITY
                    || !integration.isEnabled()) {
                missing.add(item);
            }
        }
        if (!missing.isEmpty()) {
            throw new RuntimeException(COMPILATION_ERROR + " Security integrations " + missing
                + " do not exist or are inactive.");
        }
        return written;
    }

    @SuppressWarnings("unchecked")
    private static List<String> asStrings(final Object value) {
        return (List<String>) value;
    }

    /**
     * The roles a session policy's role list names, each a role of the account, or the word ALL alone: ALL beside a
     * role is no value of the list, {@code invalid value [[ALL, x]] for parameter 'ALLOWED_SECONDARY_ROLES'}, and the
     * roles that are missing are refused together, {@code Role '[X, Y]' does not exist or not authorized.}
     * (live-verified).
     */
    private List<String> secondaryRoles(final String key, final List<String> written) {
        if (written.size() > 1) {
            for (final String role : written) {
                if ("ALL".equals(SqlIdentifiers.canonicalText(role))) {
                    throw new RuntimeException(SqlCompilationError.invalidValueForParameter(written.toString(), key));
                }
            }
        }
        final List<String> roles = new ArrayList<>();
        final List<String> missing = new ArrayList<>();
        for (final String role : written) {
            final String name = SqlIdentifiers.canonicalText(role);
            if (!"ALL".equals(name) && !catalog.roleExistsExact(name)) {
                missing.add(name);
            }
            roles.add(name);
        }
        if (!missing.isEmpty()) {
            throw new RuntimeException(SqlCompilationError.of("Role '" + missing
                + "' does not exist or not authorized."));
        }
        return roles;
    }

    private static Object value(final SecurityObjectKind kind, final SecurityPropertySpec spec,
                                final FrostlakeParser.SecurityPropertyValueContext v) {
        final String written = v.getText();
        final String key = spec.getName();
        if (v.NULL() != null) {
            // A session policy reads NULL as a value: its scope and its comment take it, a number refuses it as the
            // value 'null'; a password policy's comment takes the NULL or the Boolean a session variable holds as no
            // comment (live-verified).
            if (spec.getType() == SecurityPropertyType.SESSION_SCOPE
                    || kind == SecurityObjectKind.SESSION_POLICY && spec.getType() == SecurityPropertyType.TEXT
                    || v.NULL().getSymbol() instanceof BoundVariableToken
                        && spec.getType() == SecurityPropertyType.TEXT) {
                return null;
            }
            if (kind == SecurityObjectKind.SESSION_POLICY && spec.getType() == SecurityPropertyType.INTEGER) {
                throw invalidValue("null", key);
            }
            if (v.NULL().getSymbol() instanceof BoundVariableToken && spec.getType() == SecurityPropertyType.CHOICE) {
                return boundNothing(kind, key);
            }
            // NULL is no value of any other property: the statement is refused where it stands.
            final Token at = v.NULL().getSymbol();
            final int[] shown = LeadingCommentOffset.rebase(at.getLine(), at.getCharPositionInLine());
            throw new RuntimeException(SqlCompilationError.of("syntax error line " + shown[0] + " at position "
                + shown[1] + " unexpected 'NULL'."));
        }
        if (!v.securityListNumber().isEmpty() && spec.getType() != SecurityPropertyType.SESSION_SCOPE) {
            // A number among a list's items is no value of the parameter: ALLOWLIST = (1) is refused as
            // invalid value [1] (live-verified).
            throw new RuntimeException(SqlCompilationError.invalidValueForParameter(
                v.securityListNumber(0).getText(), key));
        }
        final TerminalNode text = v.STRING_LITERAL().isEmpty() || v.LPAREN() != null ? null : v.STRING_LITERAL(0);
        final String word = v.identifier() != null ? v.identifier().getText().toUpperCase(Locale.ROOT)
            : text != null ? SqlStringLiterals.decode(text.getText()).toUpperCase(Locale.ROOT) : null;
        switch (spec.getType()) {
            case TEXT:
                if (text == null && kind != SecurityObjectKind.PASSWORD_POLICY && sharesPolicyNames(kind)) {
                    // A session policy reads a value of another shape as a parameter's (live-verified).
                    throw new RuntimeException(SqlCompilationError.invalidValueForParameter(written, key));
                }
                if (text == null) {
                    throw invalidValue(written, key);
                }
                return SqlStringLiterals.decode(text.getText());
            case INTEGER:
                if (v.INTEGER_LITERAL() == null) {
                    throw new RuntimeException(SqlCompilationError.invalidValueForParameter(written, key));
                }
                final long number;
                try {
                    number = Long.parseLong(written);
                } catch (final NumberFormatException tooLarge) {
                    throw invalidValue(written, key);
                }
                if (number < spec.getMin() || number > spec.getMax()) {
                    throw invalidValue(written, key);
                }
                return Long.valueOf(number);
            case NAME:
                if (v.identifier() != null) {
                    return SqlIdentifiers.canonical(v.identifier());
                }
                if (text == null) {
                    throw invalidValue(written, key);
                }
                return SqlStringLiterals.decode(text.getText());
            case TEXT_LIST:
                if (v.LPAREN() == null && v.identifier() != null && key.endsWith(NETWORK_RULE_LIST)) {
                    // A rule written bare is no value of a rule list, where a string is no list (live-verified).
                    throw new RuntimeException(SqlCompilationError.invalidValueForParameter(written, key));
                }
                if (v.LPAREN() == null) {
                    throw new RuntimeException(SqlCompilationError.of("invalid type of property '" + written + "' for '"
                        + key + "'"));
                }
                return SecurityListItems.of(v);
            case BOOLEAN:
                if ("TRUE".equals(word) || "FALSE".equals(word)) {
                    return Boolean.valueOf("TRUE".equals(word));
                }
                throw invalidValue(written, key);
            case CHOICE_LIST:
                return choices(spec, v, written);
            case SESSION_SCOPE:
                return sessionScope(v, written, key);
            case CHOICE:
            default:
                if (word != null && Arrays.asList(spec.getChoices()).contains(word)) {
                    return word;
                }
                if ("ALGORITHM".equals(key)) {
                    throw new RuntimeException(SqlCompilationError.PREFIX + " Invalid algorithm name " + written
                        + " for SYMMETRIC_KEY Secret.");
                }
                if ("TYPE".equals(key) && spec.getChoices().length > 0 && "IPV4".equals(spec.getChoices()[0])) {
                    throw NetworkRuleChecks.unknownType();
                }
                if ("MODE".equals(key) && spec.getChoices().length > 0 && "INGRESS".equals(spec.getChoices()[0])) {
                    if (word == null) {
                        throw NetworkRuleChecks.unknownMode();
                    }
                    // A word no type takes is judged once the rule's type is read (see NetworkRuleChecks).
                    return word;
                }
                if (kind == SecurityObjectKind.AUTHENTICATION_POLICY) {
                    if (word == null) {
                        throw new RuntimeException(SqlCompilationError.invalidValueForParameter(written, key));
                    }
                    // A string is named as written, a word as it resolves (live-verified).
                    throw new RuntimeException(COMPILATION_ERROR + " " + (text != null
                        ? SqlStringLiterals.decode(text.getText()) : word) + " invalid for " + key + ". ");
                }
                // A session variable's text is named without quotes (live-verified).
                throw invalidValue(text != null && text.getSymbol() instanceof BoundVariableToken
                    ? SqlStringLiterals.decode(text.getText()) : written, key);
        }
    }

    /** The syntax-error line of a token the statement does not read where it stands. */
    private static String syntaxLine(final Token token) {
        final int[] shown = LeadingCommentOffset.rebase(token.getLine(), token.getCharPositionInLine());
        return "syntax error line " + shown[0] + " at position " + shown[1] + " unexpected '" + token.getText() + "'.";
    }

    /** The syntax-error line of the end of the input, after a statement's last token. */
    private static String endOfInputLine(final Token last) {
        final int[] shown = LeadingCommentOffset.rebase(last.getLine(),
            last.getCharPositionInLine() + last.getText().length());
        return "syntax error line " + shown[0] + " at position " + shown[1] + " unexpected '<EOF>'.";
    }

    /**
     * A list of words of a fixed set, written as strings in any case and kept upper-cased: an authentication policy's
     * methods and client types. A word of no set is refused in the list's own words, {@code NOPE invalid for
     * Authentication Methods.} (live-verified).
     */
    private static List<String> choices(final SecurityPropertySpec spec,
                                        final FrostlakeParser.SecurityPropertyValueContext v, final String written) {
        if (v.LPAREN() == null) {
            throw new RuntimeException(SqlCompilationError.of("invalid type of property '" + written + "' for '"
                + spec.getName() + "'"));
        }
        final List<String> words = new ArrayList<>();
        for (final String item : SecurityListItems.of(v)) {
            final String word = item.toUpperCase(Locale.ROOT);
            if (!Arrays.asList(spec.getChoices()).contains(word)) {
                throw new RuntimeException(COMPILATION_ERROR + " " + word + " invalid for "
                    + choiceListNoun(spec.getName()) + ". ");
            }
            words.add(word);
        }
        return words;
    }

    /** The words a refusal of a choice list names the list by. */
    private static String choiceListNoun(final String key) {
        return "AUTHENTICATION_METHODS".equals(key) ? "Authentication Methods" : "Client Types";
    }

    /**
     * A session policy's agent scope as written: a string kept as it is, a word as it resolves. A list is no value of
     * it, refused without the compilation prefix, and a number or a boolean is no value of the parameter; whether the
     * value names a scope is judged once the statement's other values are (see {@link AgentSessionScopes}).
     */
    private static String sessionScope(final FrostlakeParser.SecurityPropertyValueContext v, final String written,
                                       final String key) {
        if (v.LPAREN() != null) {
            throw new RuntimeException("Invalid value specified for property '" + key + "'");
        }
        if (!v.STRING_LITERAL().isEmpty()) {
            return SqlStringLiterals.decode(v.STRING_LITERAL(0).getText());
        }
        final String word = v.identifier() == null ? null : SqlIdentifiers.canonical(v.identifier());
        if (word == null || "TRUE".equals(word) || "FALSE".equals(word)) {
            throw new RuntimeException(SqlCompilationError.invalidValueForParameter(written, key));
        }
        return word;
    }

    /** The object's name, part by part: a schema object's as written, a network policy's its own. */
    private static String[] nameParts(final FrostlakeParser.SecurityObjectStatementContext ctx,
                                      final SecurityObjectKind kind, final String name) {
        return kind.isSchemaObject() ? ParseTreeText.qualifiedNameParts(ctx.qualifiedName(0)) : new String[] {name};
    }

    /** A secret property the secret's type does not take. */
    private static String wrongTypeProperty(final String property, final String type) {
        return SqlCompilationError.of("invalid type of property '" + property + "' for '" + type + "'");
    }

    /** A password policy something is attached to, which can be neither dropped nor replaced. */
    private static RuntimeException policyInUse(final String name) {
        return new RuntimeException(SqlCompilationError.PREFIX + " Policy " + name
            + " cannot be dropped/replaced as it is associated with one or more entities.");
    }

    /**
     * Whether a password, an authentication, a session or a network policy, named as attachments record it, is
     * attached to anything.
     */
    private boolean isAttached(final String prefix, final String attached) {
        for (final Map.Entry<String, String> attachment : catalog.getSecurityObjects().attachments().entrySet()) {
            if (attachment.getKey().startsWith(prefix) && attachment.getValue().equals(attached)) {
                return true;
            }
        }
        return false;
    }

    /** A network policy takes no egress rule: such a rule has no effect there. */
    /**
     * A network policy's IP lists as the policy keeps them, the allowed list judged before the blocked one: a list
     * holding an address of another shape is refused (see NetworkPolicyAddresses).
     */
    private static void readAddresses(final Map<String, Object> properties) {
        for (final String list : new String[] {"ALLOWED_IP_LIST", "BLOCKED_IP_LIST"}) {
            if (properties.get(list) != null) {
                properties.put(list, NetworkPolicyAddresses.read(asStrings(properties.get(list))));
            }
        }
    }

    private void requireIngressRules(final Map<String, Object> properties, final String policy) {
        for (final String list : new String[] {"ALLOWED_NETWORK_RULE_LIST", "BLOCKED_NETWORK_RULE_LIST"}) {
            if (properties.get(list) != null) {
                for (final String rule : asStrings(properties.get(list))) {
                    requireIngressRule(rule, policy);
                }
            }
        }
    }

    private void requireIngressRule(final String qualified, final String policy) {
        final QualifiedName name = QualifiedName.of(SqlIdentifiers.canonicalTextParts(qualified));
        final SecurityObject rule = catalog.requireOwningSchema(name).getSecurityObjects()
            .get(SecurityObjectKind.NETWORK_RULE, name.last());
        if (rule != null && "EGRESS".equals(rule.text("MODE"))) {
            throw new RuntimeException("The egress network rule " + name.last()
                + " cannot be attached to the network policy " + policy
                + ". Egress network rules do not take effect when attached to network policies.");
        }
    }

    private static RuntimeException invalidValue(final String written, final String property) {
        return new RuntimeException(SqlCompilationError.invalidValueForProperty(written, property));
    }

    /**
     * The network rules a network policy's rule list names, each resolved to an existing rule and kept as its
     * fully qualified name.
     */
    private List<String> ruleReferences(final List<String> written) {
        final List<String> resolved = new ArrayList<>();
        for (final String reference : written) {
            final String qualified = ruleReference(reference);
            if (!resolved.contains(qualified)) {
                resolved.add(qualified);
            }
        }
        return resolved;
    }

    private String ruleReference(final String reference) {
        final String[] parts = SqlIdentifiers.canonicalTextParts(reference);
        if (parts.length > 3) {
            // A name of more parts than a schema object's names nothing (live-verified).
            throw new RuntimeException(SqlCompilationError.of(
                "Object does not exist, or operation cannot be performed."));
        }
        final QualifiedName name = QualifiedName.of(parts);
        final Schema schema = catalog.requireOwningSchema(name);
        if (schema.getSecurityObjects().get(SecurityObjectKind.NETWORK_RULE, name.last()) == null) {
            throw missing(SecurityObjectKind.NETWORK_RULE, schema, name.last());
        }
        return schema.qualifiedName(name.last());
    }

    private Object drop(final FrostlakeParser.SecurityObjectStatementContext ctx, final SecurityObjectKind kind) {
        final Schema schema = kind.isSchemaObject() ? owningSchema(ctx.qualifiedName(0)) : null;
        final String name = kind.isSchemaObject() ? lastPart(ctx.qualifiedName(0))
            : SqlIdentifiers.canonical(ctx.identifier(0));
        final SecurityObjectStore store = store(kind, schema);
        if (DropPurge.written(ctx.dropBehavior()) && kind == SecurityObjectKind.PASSWORD_POLICY
                && (ctx.if_exists() != null || store.get(kind, name) != null)) {
            // A secret, a network rule and a network policy take the word and drop as if it were not there.
            throw DropPurge.refusal(ParseTreeText.qualifiedNameParts(ctx.qualifiedName(0)));
        }
        if (store.get(kind, name) == null) {
            if (ctx.if_exists() != null) {
                ConditionalDdlOutcome.dropSkipped();
                return null;
            }
            throw missing(kind, schema, name);
        }
        // Dropping an object needs OWNERSHIP of it, with or without IF EXISTS.
        queryExecutor.requireOwnership(kind.name(), nameParts(ctx, kind, name), null);
        // A password policy set on a user or on the account cannot be dropped (live-verified).
        if (kind == SecurityObjectKind.PASSWORD_POLICY
                && isAttached(PASSWORD_POLICY_PREFIX, display(kind, schema, name))) {
            throw policyInUse(name);
        }
        if (kind == SecurityObjectKind.NETWORK_RULE) {
            NetworkRuleAssociations.requireFree(catalog, schema, name);
        }
        if (kind == SecurityObjectKind.NETWORK_POLICY) {
            for (final Map.Entry<String, String> attachment : catalog.getSecurityObjects().attachments().entrySet()) {
                if (attachment.getKey().startsWith(NETWORK_POLICY_PREFIX + "USER|")
                        && attachment.getValue().equals(name)) {
                    throw new RuntimeException(SqlCompilationError.of("Cannot perform Drop operation on network policy "
                        + name + ". The policy is attached to USER with name "
                        + attachment.getKey().substring((NETWORK_POLICY_PREFIX + "USER|").length())
                        + ". Unset the network policy from USER and try the Drop operation again."));
                }
            }
        }
        store.remove(kind, name);
        forgetAttachments(kind, display(kind, schema, name), null);
        return null;
    }

    /**
     * Drops the object of a schema kind a DROP names when it is there: PURGE is refused once it is found, and OWNERSHIP
     * of it is asked for. A session policy is dropped this way, its DROP being read with the kinds that model no
     * object, which answer the missing one.
     *
     * @param kind the object's kind
     * @param schema the schema the name resolves to
     * @param parts the name as the statement wrote it, part by part
     * @param purged whether the statement wrote PURGE
     * @return whether the object was there, and is now dropped
     */
    boolean dropFound(final SecurityObjectKind kind, final Schema schema, final String[] parts, final boolean purged) {
        final String name = parts[parts.length - 1];
        if (schema.getSecurityObjects().get(kind, name) == null) {
            return false;
        }
        if (purged) {
            throw DropPurge.refusal(parts);
        }
        queryExecutor.requireOwnership(kind.name(), parts, null);
        // An authentication or a session policy set on the account or on a user cannot be dropped either.
        final String prefix = holderPrefix(kind);
        if (prefix != null && isAttached(prefix, schema.qualifiedName(name))) {
            throw policyInUse(name);
        }
        schema.getSecurityObjects().remove(kind, name);
        return true;
    }

    /** The prefix the attachments of a kind the account or a user holds are recorded under, or null. */
    private static String holderPrefix(final SecurityObjectKind kind) {
        if (kind == SecurityObjectKind.PASSWORD_POLICY) {
            return PASSWORD_POLICY_PREFIX;
        }
        if (kind == SecurityObjectKind.NETWORK_POLICY) {
            return NETWORK_POLICY_PREFIX;
        }
        if (kind == SecurityObjectKind.AUTHENTICATION_POLICY) {
            return AUTHENTICATION_POLICY_PREFIX;
        }
        return kind == SecurityObjectKind.SESSION_POLICY ? SESSION_POLICY_PREFIX : null;
    }

    /** Moves (or, when {@code renamed} is null, removes) every attachment of a policy that is renamed or dropped. */
    private void forgetAttachments(final SecurityObjectKind kind, final String attached, final String renamed) {
        final String prefix = holderPrefix(kind);
        if (prefix == null) {
            return;
        }
        final SecurityObjectStore account = catalog.getSecurityObjects();
        for (final Map.Entry<String, String> attachment : account.attachments().entrySet()) {
            if (attachment.getKey().startsWith(prefix) && attachment.getValue().equals(attached)) {
                if (renamed == null) {
                    account.detach(attachment.getKey());
                } else {
                    account.attach(attachment.getKey(), renamed);
                }
            }
        }
    }

    /**
     * COMMENT ON a schema's security object, answered as its ALTER … SET COMMENT is: a policy of another kind holding
     * the name is refused as that kind, and a missing object unless IF EXISTS forgives it.
     *
     * @param kind     the object's kind, one a schema holds
     * @param name     the object's name
     * @param comment  the comment
     * @param ifExists whether IF EXISTS forgives a missing object
     */
    public void comment(final SecurityObjectKind kind, final String[] name, final String comment,
                        final boolean ifExists) {
        final Schema schema = catalog.requireOwningSchema(QualifiedName.of(name));
        final String objectName = name[name.length - 1];
        final SecurityObject target = schema.getSecurityObjects().get(kind, objectName);
        if (target == null) {
            final String otherPolicy = sharesPolicyNames(kind) ? schema.policyKindHolding(objectName) : null;
            if (otherPolicy != null) {
                throw new RuntimeException(SqlCompilationError.objectOfOtherType(otherPolicy, kind.name()));
            }
            if (ifExists) {
                return;
            }
            throw missing(kind, schema, objectName);
        }
        queryExecutor.requireOwnership(kind.name(), name, null);
        target.setProperty("COMMENT", comment);
        target.setComment(comment);
    }

    private Object alter(final FrostlakeParser.SecurityObjectStatementContext ctx, final SecurityObjectKind kind) {
        RefusalsBeforeNames.refuseSecretUnset(ctx);
        final Schema schema = kind.isSchemaObject() ? owningSchema(ctx.qualifiedName(0)) : null;
        final String name = kind.isSchemaObject() ? lastPart(ctx.qualifiedName(0))
            : SqlIdentifiers.canonical(ctx.identifier(0));
        final SecurityObjectStore store = store(kind, schema);
        final SecurityObject target = store.get(kind, name);
        if (target == null) {
            final String otherPolicy = schema != null && sharesPolicyNames(kind) ? schema.policyKindHolding(name)
                : null;
            if (otherPolicy != null) {
                // A policy of another kind holds the name (live-verified).
                throw new RuntimeException(SqlCompilationError.objectOfOtherType(otherPolicy, kind.name()));
            }
            if (ctx.if_exists() != null) {
                return null;
            }
            throw missing(kind, schema, name);
        }
        final SecurityManager security = queryExecutor.getSecurityManager();
        final boolean tags = ctx.tagSet() != null || ctx.tagUnset() != null;
        if (!tags || security != null && !security.holdsAccountPrivilege(Privilege.APPLY_TAG)) {
            // Altering an object needs OWNERSHIP of it, but for its tags, which APPLY TAG on the account sets on
            // any object (documented).
            queryExecutor.requireOwnership(kind.name(), nameParts(ctx, kind, name), null);
        }
        if (ctx.securityPropertyChange() != null) {
            change(target, ctx.securityPropertyChange());
        } else if (ctx.RENAME() != null) {
            rename(ctx, target, schema, store);
        } else if (ctx.ADD() != null || ctx.REMOVE() != null) {
            addOrRemoveRule(ctx, target);
        } else if (ctx.tagSet() != null) {
            // A missing tag written alone is named as written (live-verified for a session policy).
            TagActions.set(target, ctx.tagSet(), catalog, queryExecutor);
        } else if (ctx.tagUnset() != null) {
            TagActions.unset(target, ctx.tagUnset(), catalog);
        }
        return null;
    }

    private void change(final SecurityObject target, final FrostlakeParser.SecurityPropertyChangeContext change) {
        final SecurityObjectKind kind = target.getKind();
        final List<String> alterable = kind == SecurityObjectKind.SECRET
            ? SecurityPropertySpecs.secretAlterableProperties(target.text("TYPE")) : null;
        if (change.SET() != null) {
            if (alterable == null) {
                // A property no ALTER takes is refused before its value is judged (live-verified).
                for (final FrostlakeParser.SecurityPropertyContext property : change.securityProperty()) {
                    final String key = property.optionKey().getText().toUpperCase(Locale.ROOT);
                    final SecurityPropertySpec spec = SecurityPropertySpecs.find(kind, key);
                    if (spec != null && !spec.isAlterable()) {
                        throw new RuntimeException(SqlCompilationError.invalidPropertyFor(key, kind.name()));
                    }
                }
            }
            final Map<String, Object> properties = read(kind, change.securityProperty());
            if (kind == SecurityObjectKind.AUTHENTICATION_POLICY) {
                resolveListSettings(properties, target);
            }
            for (final String key : properties.keySet()) {
                final SecurityPropertySpec spec = SecurityPropertySpecs.find(kind, key);
                if (spec == null) {
                    // A list setting of an authentication policy, which every ALTER takes.
                    continue;
                }
                if (alterable != null && !alterable.contains(key)) {
                    // The integration a secret authenticates through is no property an ALTER takes (live-verified).
                    throw new RuntimeException("API_AUTHENTICATION".equals(key)
                        ? SqlCompilationError.invalidPropertyFor(key, kind.name())
                        : wrongTypeProperty(key, target.text("TYPE")));
                }
                if (!spec.isAlterable()) {
                    throw new RuntimeException(SqlCompilationError.invalidPropertyFor(key, kind.name()));
                }
            }
            if (kind == SecurityObjectKind.NETWORK_POLICY) {
                requireIngressRules(properties, target.getName());
                readAddresses(properties);
            }
            if (kind == SecurityObjectKind.NETWORK_RULE && properties.get("VALUE_LIST") != null) {
                NetworkRuleChecks.requireValues(target.text("TYPE"), asStrings(properties.get("VALUE_LIST")));
            }
            if (kind == SecurityObjectKind.SECRET && properties.get("OAUTH_SCOPES") != null) {
                new IntegrationReferences(catalog).requireSecretScopes(target.text("API_AUTHENTICATION"),
                    asStrings(properties.get("OAUTH_SCOPES")));
            }
            apply(target, properties);
            return;
        }
        if (kind == SecurityObjectKind.SECRET) {
            throw new RuntimeException("Unsupported feature 'SECRET'.");
        }
        final List<String> keys = new ArrayList<>();
        for (final FrostlakeParser.OptionKeyContext option : change.optionKey()) {
            final String key = option.getText().toUpperCase(Locale.ROOT);
            if (kind == SecurityObjectKind.AUTHENTICATION_POLICY && PropertyListKeys.isListKey(key)) {
                // Back to its defaults.
                keys.add(key);
                continue;
            }
            final SecurityPropertySpec spec = SecurityPropertySpecs.find(kind, key);
            if (spec == null || !spec.isUnsettable()) {
                throw new RuntimeException(SqlCompilationError.invalidPropertyFor(key, kind.name()));
            }
            keys.add(key);
        }
        for (final String key : keys) {
            target.setProperty(key, SecurityPropertySpecs.unsetValue(key));
            if ("COMMENT".equals(key)) {
                target.setComment(null);
            }
        }
    }

    private void rename(final FrostlakeParser.SecurityObjectStatementContext ctx, final SecurityObject target,
                        final Schema schema, final SecurityObjectStore store) {
        final SecurityObjectKind kind = target.getKind();
        if (kind == SecurityObjectKind.NETWORK_RULE) {
            throw new RuntimeException("Unsupported feature 'renaming NETWORK_RULE'.");
        }
        final String before = display(kind, schema, target.getName());
        if (kind == SecurityObjectKind.NETWORK_POLICY) {
            final String renamed = SqlIdentifiers.canonical(ctx.identifier(1));
            if (store.get(kind, renamed) != null) {
                throw new RuntimeException(SqlCompilationError.of("Object '" + renamed + "' already exists."));
            }
            final String grantedBefore = target.getName();
            store.remove(kind, target.getName());
            target.rename(renamed);
            store.add(target);
            forgetAttachments(kind, before, renamed);
            GrantNames.renamed(catalog, kind.name(), grantedBefore, renamed);
            return;
        }
        final Schema into = owningSchema(ctx.qualifiedName(1));
        into.requireCreatable(Privilege.valueOf("CREATE_" + kind.name()));
        final String renamed = lastPart(ctx.qualifiedName(1));
        queryExecutor.refuseHiddenName(kind.name(), into, ParseTreeText.qualifiedNameParts(ctx.qualifiedName(1)), false,
            null);
        // A name that is taken — by any policy of the schema, for a password or a session policy — is refused as
        // the statement wrote it, and the schema is then asked for the privilege to create the object
        // (live-verified).
        if (into.getSecurityObjects().get(kind, renamed) != null
                || sharesPolicyNames(kind) && into.policyKindHolding(renamed) != null) {
            throw new RuntimeException(SqlCompilationError.of("Object '" + SqlIdentifiers.spellAlreadyCanonicalPath(
                String.join(".", ParseTreeText.qualifiedNameParts(ctx.qualifiedName(1)))) + "' already exists."));
        }
        queryExecutor.requireCreatePrivilege(Privilege.valueOf("CREATE_" + kind.name()), into);
        final String grantedBefore = schema.qualifiedName(target.getName());
        store.remove(kind, target.getName());
        target.rename(renamed);
        into.getSecurityObjects().add(target);
        forgetAttachments(kind, before, into.qualifiedName(renamed));
        GrantNames.renamed(catalog, kind.name(), grantedBefore, into.qualifiedName(renamed));
    }

    /**
     * ALTER NETWORK POLICY … ADD | REMOVE {ALLOWED | BLOCKED}_NETWORK_RULE_LIST = (rule, …): each rule a name or a
     * string, looked up whether it is added or removed; removing a rule the list does not hold changes nothing.
     */
    private void addOrRemoveRule(final FrostlakeParser.SecurityObjectStatementContext ctx, final SecurityObject target) {
        final String key = ctx.optionKey().getText().toUpperCase(Locale.ROOT);
        if (!"ALLOWED_NETWORK_RULE_LIST".equals(key) && !"BLOCKED_NETWORK_RULE_LIST".equals(key)) {
            // A property of the policy that is no rule list is refused as one of a network rule (live-verified).
            throw new RuntimeException(SqlCompilationError.invalidPropertyFor(key,
                SecurityPropertySpecs.find(target.getKind(), key) != null ? SecurityObjectKind.NETWORK_RULE.name()
                    : target.getKind().name()));
        }
        final FrostlakeParser.SecurityPropertyValueContext value = ctx.securityPropertyValue();
        if (value.LPAREN() == null && value.identifier() != null) {
            throw new RuntimeException(SqlCompilationError.invalidValueForParameter(value.getText(), key));
        }
        if (value.LPAREN() == null) {
            throw new RuntimeException(SqlCompilationError.of("invalid type of property '" + value.getText() + "' for '"
                + key + "'"));
        }
        if (!value.securityListNumber().isEmpty()) {
            throw new RuntimeException(SqlCompilationError.invalidValueForParameter(
                value.securityListNumber(0).getText(), key));
        }
        final List<String> rules = new ArrayList<>(target.list(key));
        for (final String item : SecurityListItems.of(value)) {
            final String rule = ruleReference(item);
            if (ctx.ADD() != null) {
                requireIngressRule(rule, target.getName());
                if (!rules.contains(rule)) {
                    rules.add(rule);
                }
            } else {
                rules.remove(rule);
            }
        }
        target.setProperty(key, rules);
    }

    /**
     * {@code ALTER ACCOUNT | USER … SET | UNSET PASSWORD | AUTHENTICATION | SESSION POLICY} and {@code …
     * NETWORK_POLICY}: the attachment is recorded, where {@code SHOW PASSWORD POLICIES ON} and POLICY_REFERENCES read
     * it back. A password policy judges the passwords ALTER USER sets (see {@link PasswordPolicyCheck}); the other
     * kinds are never enforced.
     */
    private Object attach(final FrostlakeParser.SecurityObjectStatementContext ctx) {
        if (ctx.NETWORK_POLICY() != null && ctx.INTEGER_LITERAL() != null) {
            // A number names no policy, and is refused before the user is looked up (live-verified).
            throw new RuntimeException(SqlCompilationError.of("invalid value [" + ctx.INTEGER_LITERAL().getText()
                + "] for parameter 'NETWORK_POLICY'"));
        }
        if (ctx.NETWORK_POLICY() != null && ctx.USER() != null && ctx.identifier().size() > 1) {
            // Neither does TRUE or FALSE written bare (live-verified).
            final Token word = ctx.identifier(1).getStart();
            if (word.getType() == FrostlakeParser.TRUE || word.getType() == FrostlakeParser.FALSE) {
                throw new RuntimeException(SqlCompilationError.of("invalid value ["
                    + word.getText().toUpperCase(Locale.ROOT) + "] for parameter 'NETWORK_POLICY'"));
            }
        }
        final String target;
        if (ctx.USER() != null) {
            final String user = SqlIdentifiers.canonical(ctx.identifier(0));
            if (!catalog.hasUserExact(user)) {
                if (ctx.if_exists() != null) {
                    return null;
                }
                throw new RuntimeException(SqlCompilationError.doesNotExist("User", user));
            }
            target = "USER|" + catalog.getUserExact(user).getName();
        } else {
            target = ACCOUNT;
        }
        final SecurityObjectStore account = catalog.getSecurityObjects();
        if (ctx.POLICY() != null) {
            return attachPolicy(ctx, ctx.accountUserType() == null ? target
                : target + "|" + userType(ctx.accountUserType()));
        }
        if (ctx.UNSET() != null) {
            requireNetworkPolicyAttachable(ctx);
            account.detach(NETWORK_POLICY_PREFIX + target);
            return null;
        }
        final FrostlakeParser.IdentifierContext written = ctx.identifier(ctx.USER() != null ? 1 : 0);
        // A user's policy given as a string is that name exactly, case and all, where a name written bare
        // folds as an identifier does: 'np' finds no policy NP (live-verified). The account's form is not
        // measured and keeps reading the string as a name.
        final boolean exact = written == null && ctx.USER() != null;
        final String policy = written != null ? SqlIdentifiers.canonical(written)
            : exact ? SqlStringLiterals.decode(ctx.STRING_LITERAL().getText())
            : SqlIdentifiers.canonicalText(SqlStringLiterals.decode(ctx.STRING_LITERAL().getText()));
        final SecurityObject found = account.get(SecurityObjectKind.NETWORK_POLICY, policy);
        if (found == null || exact && !policy.equals(found.getName())) {
            throw new RuntimeException("Network policy " + policy + " does not exist or not authorized.");
        }
        requireNetworkPolicyAttachable(ctx);
        account.attach(NETWORK_POLICY_PREFIX + target, found.getName());
        return null;
    }

    /**
     * The right to set or unset a network policy: ATTACH POLICY on the account for the account's, which SECURITYADMIN
     * holds (documented), and MODIFY on the user for a user's, as for the user's other properties.
     */
    private void requireNetworkPolicyAttachable(final FrostlakeParser.SecurityObjectStatementContext ctx) {
        if (ctx.USER() != null) {
            AccountPrivileges.requireModifyOnUser(queryExecutor,
                catalog.getUserExact(SqlIdentifiers.canonical(ctx.identifier(0))));
        } else {
            AccountPrivileges.requireOnAccount(queryExecutor, catalog, Privilege.ATTACH_POLICY);
        }
    }

    /**
     * The right to set or unset a password, an authentication or a session policy: the kind's APPLY on the account,
     * or for a user's policy on the user (documented).
     */
    private void requirePolicyApplicable(final FrostlakeParser.SecurityObjectStatementContext ctx,
                                         final SecurityObjectKind kind) {
        final Privilege apply = Privilege.valueOf("APPLY_" + kind.name());
        final SecurityManager security = queryExecutor.getSecurityManager();
        if (security == null || security.holdsAccountPrivilege(apply)) {
            return;
        }
        if (ctx.USER() != null) {
            final User user = catalog.getUserExact(SqlIdentifiers.canonical(ctx.identifier(0)));
            AccountPrivileges.requireOnObject(queryExecutor, apply, "USER", user.getName(), user.getOwner());
        } else {
            AccountPrivileges.requireOnAccount(queryExecutor, catalog, apply);
        }
    }

    /**
     * {@code ALTER ACCOUNT | USER … SET | UNSET PASSWORD | AUTHENTICATION | SESSION POLICY}: the policy must be there,
     * and a user — or, for an authentication or a session policy, the account and each type of its users — holds one
     * policy of a kind at a time unless FORCE replaces it. UNSET takes the kind's policy off, set or not.
     *
     * @param ctx the statement
     * @param target what the policy is set on: {@code ACCOUNT}, {@code ACCOUNT|PERSON_USERS}, {@code
     *               ACCOUNT|SERVICE_USERS} or
     *               {@code USER|<name>}
     * @return null: the statement answers with its status sentence
     */
    private Object attachPolicy(final FrostlakeParser.SecurityObjectStatementContext ctx, final String target) {
        final SecurityObjectKind kind = kindOf(ctx);
        final String prefix = holderPrefix(kind);
        final SecurityObjectStore account = catalog.getSecurityObjects();
        if (ctx.UNSET() != null) {
            requirePolicyApplicable(ctx, kind);
            account.detach(prefix + target);
            return null;
        }
        final Schema schema = owningSchema(ctx.qualifiedName(0));
        final String policy = lastPart(ctx.qualifiedName(0));
        if (schema.getSecurityObjects().get(kind, policy) == null) {
            throw missing(kind, schema, policy);
        }
        requirePolicyApplicable(ctx, kind);
        final boolean held = ctx.USER() != null || kind != SecurityObjectKind.PASSWORD_POLICY;
        if (held && ctx.FORCE() == null && account.attachment(prefix + target) != null) {
            final String holder = ctx.USER() != null ? target.substring("USER|".length()) : catalog.getAccountLocator();
            throw new RuntimeException("Object " + holder + " already has a " + kind.name() + ". Only one "
                + kind.name() + " is allowed at a time.");
        }
        account.attach(prefix + target, schema.qualifiedName(policy));
        return null;
    }

    /** The scope of an account's policy set for one type of user: {@code PERSON_USERS} or {@code SERVICE_USERS}. */
    private static String userType(final FrostlakeParser.AccountUserTypeContext clause) {
        return clause.userType.getStart().getType() == FrostlakeParser.SERVICE ? SERVICE_USERS : PERSON_USERS;
    }

    // ---- SHOW / DESCRIBE ---------------------------------------------------------------------------------------

    /**
     * Runs one SHOW or DESCRIBE of a network rule, a network policy, a password policy or a secret.
     *
     * @param ctx the statement
     * @return the listing or the description
     */
    public ResultSet list(final FrostlakeParser.SecurityObjectListingContext ctx) {
        final SecurityObjectKind kind = ctx.RULE() != null || ctx.RULES() != null ? SecurityObjectKind.NETWORK_RULE
            : ctx.NETWORK() != null ? SecurityObjectKind.NETWORK_POLICY
            : ctx.SECRET() != null || ctx.SECRETS() != null ? SecurityObjectKind.SECRET
            : ctx.AUTHENTICATION() != null ? SecurityObjectKind.AUTHENTICATION_POLICY
            : ctx.SESSION() != null ? SecurityObjectKind.SESSION_POLICY
            : SecurityObjectKind.PASSWORD_POLICY;
        if (kind == SecurityObjectKind.AUTHENTICATION_POLICY || kind == SecurityObjectKind.SESSION_POLICY) {
            return showHeldPolicyOn(ctx, kind);
        }
        if (ctx.DESCRIBE() != null || ctx.DESC() != null) {
            return describe(ctx, kind);
        }
        if (kind == SecurityObjectKind.NETWORK_POLICY) {
            requireAccountScope(ctx.securityListingScope());
            // The listing reads STARTS WITH and LIMIT … FROM as the others do (live-verified for the reading).
            return paged(ctx, kind, filter(showNetworkPolicies(), ctx.LIKE() == null ? null
                : ParseTreeText.stringValue(ctx.stringText(0))));
        }
        if (ctx.securityHolder() != null) {
            return listOnHolder(ctx, kind);
        }
        if (kind == SecurityObjectKind.PASSWORD_POLICY && ctx.ON() != null) {
            if (ctx.holderDatabase != null) {
                // A database holds no password policy of its own, and the account says so its own way.
                throw new RuntimeException("Unsupported feature 'SHOW PASSWORD POLICIES ON DATABASE'.");
            }
            return showPasswordPoliciesOn(ctx);
        }
        final List<Row> rows = new ArrayList<>();
        for (final Schema schema : scopeOf(kind, ctx.securityListingScope())) {
            for (final SecurityObject object : schema.getSecurityObjects().list(kind)) {
                if (sees(queryExecutor.getSecurityManager(), kind, schema, object)) {
                    rows.add(showRow(kind, schema, object, null));
                }
            }
        }
        final ResultSet listing = new ResultSet(showColumns(kind, false), rows);
        final FrostlakeParser.StringTextContext like = ctx.LIKE() != null ? ctx.stringText(0) : null;
        return paged(ctx, kind, sorted(filter(listing, like == null ? null : ParseTreeText.stringValue(like))));
    }

    /**
     * SHOW NETWORK RULES or SHOW SECRETS ON a name. A rule is shown on nothing a name names, a table or USER alike —
     * {@code Object does not exist, or operation cannot be performed.} — and a secret listing looks the name up as a
     * table, its database and schema first: {@code Table 'X' does not exist or not authorized.} (live-verified). A
     * table that exists holds no secret to list.
     */
    private ResultSet listOnHolder(final FrostlakeParser.SecurityObjectListingContext ctx,
                                   final SecurityObjectKind kind) {
        if (kind != SecurityObjectKind.SECRET) {
            throw new RuntimeException(SqlCompilationError.objectDoesNotExist());
        }
        final FrostlakeParser.SecurityHolderContext holder = ctx.securityHolder();
        final String[] parts = holder.holderUser != null ? new String[] {"USER"}
            : ParseTreeText.qualifiedNameParts(holder.qualifiedName());
        final Schema owner = catalog.requireOwningSchema(QualifiedName.of(parts));
        final String name = parts[parts.length - 1];
        if (owner.relationKindOf(name) == null) {
            throw new RuntimeException(SqlCompilationError.doesNotExist("Table",
                parts.length == 1 ? QualifiedName.join(name) : owner.qualifiedName(name)));
        }
        return paged(ctx, kind, new ResultSet(showColumns(kind, false), new ArrayList<Row>()));
    }

    /** A listing cut down by the statement's STARTS WITH and LIMIT … FROM. */
    private ResultSet paged(final FrostlakeParser.SecurityObjectListingContext ctx, final SecurityObjectKind kind,
                            final ResultSet filtered) {
        ResultSet listing = filtered;
        if (ctx.STARTS() != null) {
            final String prefix = ParseTreeText.stringValue(ctx.stringText(ctx.LIKE() == null ? 0 : 1));
            listing = startingWith(listing, prefix);
        }
        if (ctx.LIMIT() != null) {
            final int limit = ShowPageSize.require(ctx.INTEGER_LITERAL().getText());
            final String from = ctx.FROM() == null ? null
                : ParseTreeText.stringValue(ctx.stringText(ctx.stringText().size() - 1));
            // A network rule listing starts at the name's own row, a secret listing after it, and a password
            // policy listing reads the name and keeps every row (live-verified).
            final ShowPageStart start = kind == SecurityObjectKind.NETWORK_RULE ? ShowPageStart.AT_NAME
                : kind == SecurityObjectKind.PASSWORD_POLICY ? ShowPageStart.IGNORED : ShowPageStart.AFTER_NAME;
            listing = page(listing, limit, from, start);
        }
        return listing;
    }

    /**
     * The kind of object a scope names that holds no object of these kinds — a table, a view, a class, a failover or a
     * replication group — or null:
     * {@code SHOW SECRETS IN TABLE t} is {@code Cannot show objects of type SECRET in TABLE}, with the name or
     * without it (live-verified).
     */
    private static String holderKind(final FrostlakeParser.SecurityListingScopeContext scope) {
        if (scope == null) {
            return null;
        }
        if (scope.scopeKind != null) {
            return scope.scopeKind.getText().toUpperCase(Locale.ROOT);
        }
        if (scope.groupWord != null) {
            return scope.groupWord.getText().toUpperCase(Locale.ROOT) + " GROUP";
        }
        return scope.scopeClass != null ? "CLASS" : null;
    }

    /** The syntax-error line for what follows a scope that ends too early: the next word, or the statement's end. */
    private static String lineAfter(final FrostlakeParser.SecurityListingScopeContext scope) {
        final ParserRuleContext listing = scope.getParent();
        final int at = listing.children.indexOf(scope);
        if (at + 1 < listing.getChildCount()) {
            final ParseTree after = listing.getChild(at + 1);
            final Token next = after instanceof ParserRuleContext ? ((ParserRuleContext) after).getStart()
                : ((TerminalNode) after).getSymbol();
            final int[] shown = LeadingCommentOffset.rebase(next.getLine(), next.getCharPositionInLine());
            return "syntax error line " + shown[0] + " at position " + shown[1] + " unexpected '" + next.getText()
                + "'.";
        }
        final Token last = scope.getStop();
        final int[] shown = LeadingCommentOffset.rebase(last.getLine(),
            last.getCharPositionInLine() + last.getText().length());
        return "syntax error line " + shown[0] + " at position " + shown[1] + " unexpected '<EOF>'.";
    }

    /**
     * A network policy is the account's: a scope that names a kind of object holds none, and a bare name is another
     * account's.
     */
    private static void requireAccountScope(final FrostlakeParser.SecurityListingScopeContext scope) {
        if (scope != null && scope.ACCOUNT() != null && scope.accountName != null) {
            // IN ACCOUNT names another account, and no other is known here (live-verified).
            final String[] named = ParseTreeText.qualifiedNameParts(scope.accountName);
            throw new RuntimeException(SqlCompilationError.doesNotExistAsSpelled("Account",
                SqlIdentifiers.spellCanonical(named[named.length - 1])));
        }
        if (scope == null || scope.ACCOUNT() != null) {
            return;
        }
        final String holder = holderKind(scope) != null ? holderKind(scope)
            : scope.DATABASE() != null ? "DATABASE" : scope.SCHEMA() != null ? "SCHEMA"
            : scope.scopeApplication == null ? null : scope.PACKAGE() != null ? "APPLICATION PACKAGE" : "APPLICATION";
        if (holder != null) {
            throw ShowScopeKindRefusal.cannotShow("NETWORK POLICY", holder);
        }
        // A bare name is an account's, and no other account is known here.
        final String[] account = ParseTreeText.qualifiedNameParts(scope.qualifiedName());
        throw new RuntimeException(account.length > 1 ? SqlCompilationError.objectDoesNotExist()
            : SqlCompilationError.doesNotExistAsSpelled("Account", SqlIdentifiers.spellCanonical(account[0])));
    }

    /**
     * The schemas a listing of {@code kind} covers. A network rule listing does not name the schema or the database
     * its scope misses (live-verified); the other kinds do.
     */
    private List<Schema> scopeOf(final SecurityObjectKind kind,
                                 final FrostlakeParser.SecurityListingScopeContext scope) {
        if (scope != null && scope.ACCOUNT() != null && scope.accountName != null) {
            // A name after IN ACCOUNT is read as a path that does not start from a database (live-verified).
            final String[] named = ParseTreeText.qualifiedNameParts(scope.accountName);
            throw new RuntimeException(SqlCompilationError.of(
                "Must specify the full search path starting from database for " + named[named.length - 1]));
        }
        final String holder = holderKind(scope);
        if (holder != null) {
            throw ShowScopeKindRefusal.cannotShow(kind.name().replace('_', ' '), holder);
        }
        if (scope != null && scope.scopeApplication != null) {
            final FrostlakeParser.QualifiedNameContext written = scope.qualifiedName();
            if (scope.PACKAGE() == null && written.getStart() == written.getStop()
                    && written.getStart().getType() == FrostlakeLexer.PACKAGE) {
                // APPLICATION PACKAGE with no name after it: the package's name is missing.
                throw new RuntimeException(SqlCompilationError.of(lineAfter(scope)));
            }
            // An application is looked up, and none is modelled; a network rule listing names no scope it misses.
            final String[] application = ParseTreeText.qualifiedNameParts(scope.qualifiedName());
            if (kind == SecurityObjectKind.NETWORK_RULE || application.length > 1) {
                throw new RuntimeException(SqlCompilationError.objectDoesNotExist());
            }
            throw new RuntimeException(SqlCompilationError.doesNotExistAsSpelled(
                scope.PACKAGE() != null ? "Application package" : "Application",
                SqlIdentifiers.spellCanonical(application[0])));
        }
        if (scope != null && scope.DATABASE() != null && scope.qualifiedName() != null) {
            // A database is one part: a path after IN DATABASE asks for a full search path (live-verified).
            final String[] parts = ParseTreeText.qualifiedNameParts(scope.qualifiedName());
            if (parts.length > 1) {
                throw new RuntimeException(SqlCompilationError.of(
                    "Must specify the full search path starting from database for " + parts[parts.length - 1]));
            }
        }
        if (kind != SecurityObjectKind.NETWORK_RULE) {
            return scope(scope);
        }
        try {
            return scope(scope);
        } catch (final RuntimeException missing) {
            throw new RuntimeException(SqlCompilationError.objectDoesNotExist());
        }
    }

    /**
     * The schemas a listing's scope covers: every schema of the account, of a database, or one schema. With no
     * scope the current schema is listed (live-verified), or the account when there is none; a bare DATABASE or
     * SCHEMA with no current one has no effect.
     */
    private List<Schema> scope(final FrostlakeParser.SecurityListingScopeContext scope) {
        final String currentDatabase = catalog.getCurrentDatabase();
        if (scope == null) {
            if (currentDatabase == null || catalog.getCurrentSchema() == null) {
                return allSchemas();
            }
            return Collections.singletonList(catalog.databaseExact(currentDatabase)
                .schemaExact(catalog.getCurrentSchema()));
        }
        if (scope.ACCOUNT() != null) {
            return allSchemas();
        }
        final String[] parts = scope.qualifiedName() == null ? new String[0]
            : ParseTreeText.qualifiedNameParts(scope.qualifiedName());
        if (scope.DATABASE() != null) {
            if (parts.length == 0) {
                return currentDatabase == null ? allSchemas() : schemasOf(catalog.databaseExact(currentDatabase));
            }
            return schemasOf(catalog.databaseExact(parts[parts.length - 1]));
        }
        if (scope.SCHEMA() == null && parts.length == 1 && currentDatabase == null) {
            // With no current database a bare name can only be a database's; with one it is a schema of it,
            // and a database of that name is not looked for.
            return schemasOf(catalog.databaseExact(parts[0]));
        }
        if (parts.length == 0) {
            if (currentDatabase == null || catalog.getCurrentSchema() == null) {
                return allSchemas();
            }
            return Collections.singletonList(catalog.databaseExact(currentDatabase)
                .schemaExact(catalog.getCurrentSchema()));
        }
        return Collections.singletonList(catalog.resolveSchema(QualifiedName.of(parts)));
    }

    private List<Schema> allSchemas() {
        final List<Schema> schemas = new ArrayList<>();
        for (final Database database : catalog.getAllDatabases()) {
            schemas.addAll(schemasOf(database));
        }
        return schemas;
    }

    private static List<Schema> schemasOf(final Database database) {
        return database.getAllSchemas();
    }

    private static List<ResultSetColumn> columns(final String... names) {
        final List<ResultSetColumn> columns = new ArrayList<>();
        for (final String name : names) {
            if ("created_on".equals(name)) {
                columns.add(new ResultSetColumn(name, ShowResultHelpers.CREATED_ON));
            } else if (name.endsWith("_expiry_time")) {
                columns.add(new ResultSetColumn(name, ShowResultHelpers.CREATED_ON));
            } else if (name.startsWith("entries_in_")) {
                columns.add(new ResultSetColumn(name, ShowResultHelpers.COUNT));
            } else if ("key_length".equals(name)) {
                columns.add(new ResultSetColumn(name, NumericType.NUMBER));
            } else {
                columns.add(new ResultSetColumn(name, StringType.VARCHAR));
            }
        }
        return columns;
    }

    private static List<ResultSetColumn> showColumns(final SecurityObjectKind kind, final boolean setOn) {
        if (kind == SecurityObjectKind.NETWORK_RULE) {
            return columns("created_on", "name", "database_name", "schema_name", "owner", "comment", "type", "mode",
                "entries_in_valuelist", "owner_role_type");
        }
        if (kind == SecurityObjectKind.SECRET) {
            return columns("created_on", "name", "schema_name", "database_name", "owner", "comment", "secret_type",
                "oauth_scopes", "owner_role_type");
        }
        if (setOn) {
            return columns("created_on", "name", "database_name", "schema_name", "kind", "owner", "comment",
                "owner_role_type", "options", "set_on");
        }
        return columns("created_on", "name", "database_name", "schema_name", "kind", "owner", "comment",
            "owner_role_type", "options");
    }

    private static Row showRow(final SecurityObjectKind kind, final Schema schema, final SecurityObject object,
                               final String setOn) {
        return showRow(kind, schema, object, setOn, "");
    }

    private static Row showRow(final SecurityObjectKind kind, final Schema schema, final SecurityObject object,
                               final String setOn, final String options) {
        final List<Object> cells = new ArrayList<>();
        cells.add(ShowResultHelpers.createdOn(object.getCreatedTime()));
        cells.add(object.getName());
        if (kind == SecurityObjectKind.SECRET) {
            cells.add(schema.getName());
            cells.add(schema.getDatabaseName());
        } else {
            cells.add(schema.getDatabaseName());
            cells.add(schema.getName());
        }
        if (sharesPolicyNames(kind)) {
            cells.add(kind.name());
        }
        cells.add(object.getOwner());
        cells.add(object.getComment() == null && kind != SecurityObjectKind.SECRET ? "" : object.getComment());
        if (kind == SecurityObjectKind.NETWORK_RULE) {
            cells.add(object.text("TYPE"));
            cells.add(object.text("MODE"));
            cells.add(Long.valueOf(NetworkRuleChecks.entries(object.list("VALUE_LIST"))));
        } else if (kind == SecurityObjectKind.SECRET) {
            cells.add(object.text("TYPE"));
            cells.add(object.getProperty("OAUTH_SCOPES") == null ? null : scopes(object));
        }
        cells.add(ShowResultHelpers.ownerRoleType(object.getOwner()));
        if (sharesPolicyNames(kind)) {
            cells.add(options);
            if (setOn != null) {
                cells.add(setOn);
            }
        }
        return new Row(cells);
    }

    /**
     * The listing rows of a kind's objects in the schemas a listing covers, in the columns the kind's SHOW has. SHOW
     * SESSION POLICIES lists through here, its statement being read with the kinds that model no object.
     *
     * @param kind the kind listed
     * @param schemas the schemas the listing's scope covers
     * @param security the session's security manager, which hides what the role is not told about; null for none
     * @return a row per object the session sees, by database, schema and name
     */
    static List<Row> showRows(final SecurityObjectKind kind, final List<Schema> schemas,
                              final SecurityManager security) {
        final List<Row> rows = new ArrayList<>();
        for (final Schema schema : schemas) {
            for (final SecurityObject object : schema.getSecurityObjects().list(kind)) {
                if (sees(security, kind, schema, object)) {
                    rows.add(showRow(kind, schema, object, null));
                }
            }
        }
        return sorted(new ResultSet(showColumns(kind, false), rows)).getRows();
    }

    /**
     * An OAuth refresh token's expiry, written as a date or a timestamp, as the timestamp DESCRIBE shows: the wall
     * clock written is the session's, whatever zone the host keeps.
     */
    private static Object expiry(final String written) {
        if (written == null) {
            return null;
        }
        try {
            final LocalDateTime wallClock = written.length() <= 10 ? LocalDate.parse(written).atStartOfDay()
                : LocalDateTime.parse(written.trim().replace(' ', 'T'));
            return ShowResultHelpers.createdOn(wallClock.atZone(SessionZone.current()).toInstant());
        } catch (final DateTimeParseException unreadable) {
            return null;
        }
    }

    private static String scopes(final SecurityObject secret) {
        return "[" + String.join(", ", secret.list("OAUTH_SCOPES")) + "]";
    }

    private static ResultSet filter(final ResultSet listing, final String pattern) {
        if (pattern == null) {
            return listing;
        }
        final int name = nameIndex(listing);
        final List<Row> kept = new ArrayList<>();
        for (final Row row : listing.getRows()) {
            final Object value = row.getValue(name);
            if (value != null && ShowResultHelpers.matchesLike(value.toString(), pattern)) {
                kept.add(row);
            }
        }
        return new ResultSet(listing.getColumns(), kept);
    }

    private static int nameIndex(final ResultSet listing) {
        for (int i = 0; i < listing.getColumns().size(); i++) {
            if ("name".equals(listing.getColumns().get(i).getName())) {
                return i;
            }
        }
        return 1;
    }

    private static int columnIndex(final ResultSet listing, final String column) {
        for (int i = 0; i < listing.getColumns().size(); i++) {
            if (column.equals(listing.getColumns().get(i).getName())) {
                return i;
            }
        }
        return -1;
    }

    /** Ordered as live orders a listing: database, schema, then name. */
    private static ResultSet sorted(final ResultSet listing) {
        final List<Row> rows = new ArrayList<>(listing.getRows());
        Collections.sort(rows, new ShowNameComparator(columnIndex(listing, "database_name"),
            columnIndex(listing, "schema_name"), nameIndex(listing)));
        return new ResultSet(listing.getColumns(), rows);
    }

    private static ResultSet startingWith(final ResultSet listing, final String prefix) {
        final int name = nameIndex(listing);
        final List<Row> kept = new ArrayList<>();
        for (final Row row : listing.getRows()) {
            final Object value = row.getValue(name);
            if (value != null && value.toString().startsWith(prefix)) {
                kept.add(row);
            }
        }
        return new ResultSet(listing.getColumns(), kept);
    }

    private static ResultSet page(final ResultSet listing, final int limit, final String from,
                                  final ShowPageStart start) {
        final int name = nameIndex(listing);
        final List<Row> kept = new ArrayList<>();
        for (final Row row : listing.getRows()) {
            final Object value = row.getValue(name);
            if (from != null && !start.keeps(value == null ? null : value.toString(), from, !kept.isEmpty())) {
                continue;
            }
            kept.add(row);
            if (kept.size() >= limit) {
                break;
            }
        }
        return new ResultSet(listing.getColumns(), kept);
    }

    /**
     * SHOW NETWORK POLICIES: every network policy of the account the session sees, by name. A role that owns a
     * policy or holds a privilege on it sees it, as does one holding MANAGE GRANTS; any other sees none
     * (live-verified for PUBLIC).
     */
    private ResultSet showNetworkPolicies() {
        final List<Row> rows = new ArrayList<>();
        for (final SecurityObject policy : catalog.getSecurityObjects().list(SecurityObjectKind.NETWORK_POLICY)) {
            if (!seesNetworkPolicy(policy)) {
                continue;
            }
            rows.add(new Row(Arrays.<Object>asList(
                ShowResultHelpers.createdOn(policy.getCreatedTime()),
                policy.getName(),
                policy.getComment() == null ? "" : policy.getComment(),
                Long.valueOf(policy.list("ALLOWED_IP_LIST").size()),
                Long.valueOf(policy.list("BLOCKED_IP_LIST").size()),
                Long.valueOf(policy.list("ALLOWED_NETWORK_RULE_LIST").size()),
                Long.valueOf(policy.list("BLOCKED_NETWORK_RULE_LIST").size()))));
        }
        final ResultSet listing = new ResultSet(columns("created_on", "name", "comment", "entries_in_allowed_ip_list",
            "entries_in_blocked_ip_list", "entries_in_allowed_network_rules", "entries_in_blocked_network_rules"),
            rows);
        final List<Row> ordered = new ArrayList<>(listing.getRows());
        Collections.sort(ordered, new ShowNameComparator(1));
        return new ResultSet(listing.getColumns(), ordered);
    }

    /**
     * SHOW PASSWORD POLICIES ON ACCOUNT | ON USER u: the policy attached there, if any. A user's listing names only a
     * policy set on the user itself: with none, it lists the built-in one even while the account's policy governs
     * the user (live-verified).
     */
    private ResultSet showPasswordPoliciesOn(final FrostlakeParser.SecurityObjectListingContext ctx) {
        final String target;
        final String setOn;
        if (ctx.USER() != null) {
            final String user = SqlIdentifiers.canonical(ctx.identifier());
            target = "USER|" + catalog.getUserExact(user).getName();
            setOn = "USER";
        } else {
            target = ACCOUNT;
            setOn = ACCOUNT;
        }
        final List<Row> rows = new ArrayList<>();
        final String attached = catalog.getSecurityObjects().attachment(PASSWORD_POLICY_PREFIX + target);
        if (attached != null) {
            final QualifiedName name = QualifiedName.parse(attached);
            final Schema schema = catalog.databaseExact(name.part(0)).schemaExact(name.part(1));
            final SecurityObject policy = schema.getSecurityObjects().get(SecurityObjectKind.PASSWORD_POLICY,
                name.last());
            if (policy != null) {
                rows.add(showRow(SecurityObjectKind.PASSWORD_POLICY, schema, policy, setOn));
            }
        }
        if (rows.isEmpty()) {
            // With no policy of its own, a user or the account is governed by the built-in one.
            rows.add(new Row(Arrays.<Object>asList(null, "BUILT-IN", null, null, "PASSWORD_POLICY", null, "", null, "",
                "SYSTEM")));
        }
        return new ResultSet(showColumns(SecurityObjectKind.PASSWORD_POLICY, true), rows);
    }

    /**
     * SHOW AUTHENTICATION | SESSION POLICIES ON ACCOUNT | USER: the policies in effect there. The account lists each
     * policy set on it, its options naming the scopes it is set for — {@code {"target_scopes":["ACCOUNT"]}}, with
     * {@code PERSON_USERS} and {@code SERVICE_USERS} for the policies set for one type of user. A user lists its own
     * policy, else the account's for the user's type, else the account's for every user. With none in effect the
     * listing is empty.
     */
    private ResultSet showHeldPolicyOn(final FrostlakeParser.SecurityObjectListingContext ctx,
                                       final SecurityObjectKind kind) {
        final String prefix = holderPrefix(kind);
        final SecurityObjectStore account = catalog.getSecurityObjects();
        final List<Row> rows = new ArrayList<>();
        if (ctx.USER() != null) {
            final User user = catalog.getUserExact(SqlIdentifiers.canonical(ctx.identifier()));
            final String own = account.attachment(prefix + "USER|" + user.getName());
            if (own != null) {
                addHeldPolicyRow(rows, kind, own, "USER", "");
            } else {
                final boolean service = user.getUserType() != null && user.getUserType().endsWith("SERVICE");
                final String scope = service ? SERVICE_USERS : PERSON_USERS;
                final String typed = account.attachment(prefix + ACCOUNT + "|" + scope);
                if (typed != null) {
                    addHeldPolicyRow(rows, kind, typed, ACCOUNT, targetScopes(scope));
                } else if (account.attachment(prefix + ACCOUNT) != null) {
                    addHeldPolicyRow(rows, kind, account.attachment(prefix + ACCOUNT), ACCOUNT,
                        targetScopes(ACCOUNT));
                }
            }
        } else {
            // One row per policy, naming every scope the account holds it for.
            final Map<String, List<String>> scopes = new LinkedHashMap<>();
            for (final String scope : new String[] {ACCOUNT, PERSON_USERS, SERVICE_USERS}) {
                final String attached = account.attachment(prefix + ACCOUNT
                    + (ACCOUNT.equals(scope) ? "" : "|" + scope));
                if (attached != null) {
                    if (!scopes.containsKey(attached)) {
                        scopes.put(attached, new ArrayList<String>());
                    }
                    scopes.get(attached).add(scope);
                }
            }
            for (final Map.Entry<String, List<String>> held : scopes.entrySet()) {
                addHeldPolicyRow(rows, kind, held.getKey(), ACCOUNT,
                    targetScopes(held.getValue().toArray(new String[0])));
            }
        }
        final ResultSet listing = new ResultSet(showColumns(kind, true), rows);
        final FrostlakeParser.StringTextContext like = ctx.LIKE() != null ? ctx.stringText(0) : null;
        return paged(ctx, kind, filter(listing, like == null ? null : ParseTreeText.stringValue(like)));
    }

    /** Adds the listing row of a held policy, named as attachments record it, when the policy is still there. */
    private void addHeldPolicyRow(final List<Row> rows, final SecurityObjectKind kind, final String attached,
                                  final String setOn, final String options) {
        final QualifiedName name = QualifiedName.parse(attached);
        final Schema schema;
        try {
            schema = catalog.databaseExact(name.part(0)).schemaExact(name.part(1));
        } catch (final RuntimeException gone) {
            // The policy's database or schema is no longer there: it is in effect nowhere.
            return;
        }
        final SecurityObject policy = schema.getSecurityObjects().get(kind, name.last());
        if (policy != null) {
            rows.add(showRow(kind, schema, policy, setOn, options));
        }
    }

    /** The options cell of a policy the account holds: the scopes it is set for, as JSON. */
    private static String targetScopes(final String... scopes) {
        final StringBuilder json = new StringBuilder("{\"target_scopes\":[");
        for (int i = 0; i < scopes.length; i++) {
            json.append(i == 0 ? "" : ",").append('"').append(scopes[i]).append('"');
        }
        return json.append("]}").toString();
    }

    /**
     * The modelled kind a statement read with the kinds that model no object names: a session, an authentication or a
     * packages policy.
     *
     * @param kind the kind the statement names
     * @return the kind of object it reaches, or null for a kind no object is modelled of
     */
    static SecurityObjectKind modelledKind(final UnmodelledDropKind kind) {
        if (kind == UnmodelledDropKind.SESSION_POLICY) {
            return SecurityObjectKind.SESSION_POLICY;
        }
        if (kind == UnmodelledDropKind.AUTHENTICATION_POLICY) {
            return SecurityObjectKind.AUTHENTICATION_POLICY;
        }
        return kind == UnmodelledDropKind.PACKAGES_POLICY ? SecurityObjectKind.PACKAGES_POLICY : null;
    }

    /**
     * DESCRIBE of a session, an authentication or a packages policy that is there, read with the kinds that model no
     * object.
     *
     * @param kind  the policy's kind
     * @param parts the policy's name as the statement wrote it, part by part
     * @return the description, or null when no policy of the kind has the name
     */
    ResultSet describeModelled(final SecurityObjectKind kind, final String[] parts) {
        final Schema schema = catalog.requireOwningSchema(QualifiedName.of(parts));
        final SecurityObject policy = schema.getSecurityObjects().get(kind, parts[parts.length - 1]);
        if (policy == null) {
            return null;
        }
        if (!sees(queryExecutor.getSecurityManager(), kind, schema, policy)) {
            // A policy the role is not told about is missing for it, as an absent one is.
            throw missing(kind, schema, parts[parts.length - 1]);
        }
        if (kind == SecurityObjectKind.AUTHENTICATION_POLICY) {
            return describeAuthenticationPolicy(policy);
        }
        return kind == SecurityObjectKind.PACKAGES_POLICY ? describePackagesPolicy(policy)
            : describeSessionPolicy(policy);
    }

    /**
     * DESCRIBE SESSION POLICY: a row per property — the policy's creation, name, owner and comment, each of its
     * settings with its default, and its agent scope — as property, value, default and description (live-verified).
     */
    private static ResultSet describeSessionPolicy(final SecurityObject policy) {
        final SecurityObjectKind kind = SecurityObjectKind.SESSION_POLICY;
        final List<Row> rows = new ArrayList<>();
        rows.add(describedRow("CREATED_ON", SharedFunctionHelpers.offsetTimestampText(ShowResultHelpers.createdOn(
            policy.getCreatedTime())), null, "Timestamp when the session policy was created."));
        rows.add(describedRow("NAME", policy.getName(), null, "Name of the session policy."));
        rows.add(describedRow("OWNER", policy.getOwner(), null, "Owner role of the session policy."));
        rows.add(describedRow("OWNER_ROLE_TYPE", ShowResultHelpers.ownerRoleType(policy.getOwner()), null,
            "Owner role type of the session policy."));
        for (final SecurityPropertySpec spec : SecurityPropertySpecs.of(kind)) {
            if ("COMMENT".equals(spec.getName())) {
                rows.add(4, describedRow(spec.getName(), policy.getComment(), null, spec.getDescription()));
            } else if (spec.getType() == SecurityPropertyType.TEXT_LIST) {
                // A role list is shown in brackets, and has no default to show.
                rows.add(describedRow(spec.getName(), "[" + String.join(", ", policy.list(spec.getName())) + "]", null,
                    spec.getDescription()));
            } else {
                final String value = policy.text(spec.getName());
                rows.add(describedRow(spec.getName(), value != null ? value : spec.getDefaultValue(),
                    spec.getDefaultValue(), spec.getDescription()));
            }
        }
        return new ResultSet(columns("property", "value", "default", "description"), rows);
    }

    /**
     * DESCRIBE AUTHENTICATION POLICY: the policy's name, owner and comment, then each setting with its default — a
     * list in brackets, the client, MFA, PAT and workload identity settings as their defaults, which no statement
     * here sets — as property, value, default and description (live-verified).
     */
    private static ResultSet describeAuthenticationPolicy(final SecurityObject policy) {
        final List<Row> rows = new ArrayList<>();
        rows.add(describedRow("NAME", policy.getName(), null, "Name of authentication policy."));
        rows.add(describedRow("OWNER", policy.getOwner(), null, "Owner of authentication policy."));
        for (final SecurityPropertySpec spec : SecurityPropertySpecs.of(SecurityObjectKind.AUTHENTICATION_POLICY)) {
            if ("COMMENT".equals(spec.getName())) {
                rows.add(2, describedRow(spec.getName(), policy.getComment(), null, spec.getDescription()));
            } else if (spec.getType() == SecurityPropertyType.TEXT_LIST
                    || spec.getType() == SecurityPropertyType.CHOICE_LIST) {
                rows.add(describedRow(spec.getName(), "[" + String.join(", ", policy.list(spec.getName())) + "]",
                    spec.getDefaultValue(), spec.getDescription()));
            } else {
                final String value = policy.text(spec.getName());
                rows.add(describedRow(spec.getName(), value != null ? value : spec.getDefaultValue(),
                    spec.getDefaultValue(), spec.getDescription()));
            }
            if ("CLIENT_TYPES".equals(spec.getName())) {
                rows.add(describedRow(AuthenticationPolicyLists.CLIENT_POLICY, listSetting(policy,
                    AuthenticationPolicyLists.CLIENT_POLICY), null, "Client policy for the authentication policy."));
            }
        }
        rows.add(describedRow(AuthenticationPolicyLists.MFA_POLICY, listSetting(policy,
            AuthenticationPolicyLists.MFA_POLICY), MFA_POLICY_DEFAULT,
            "MFA-specific configuration for the authentication policy."));
        rows.add(describedRow(AuthenticationPolicyLists.PAT_POLICY, listSetting(policy,
            AuthenticationPolicyLists.PAT_POLICY), null, "PAT-specific configuration for the authentication policy."));
        rows.add(describedRow(AuthenticationPolicyLists.WORKLOAD_IDENTITY_POLICY, listSetting(policy,
            AuthenticationPolicyLists.WORKLOAD_IDENTITY_POLICY), null,
            "Workload identity-specific configuration for the authentication policy."));
        return new ResultSet(columns("property", "value", "default", "description"), rows);
    }

    /** A list setting of an authentication policy as DESCRIBE tells it, its defaults when no statement set it. */
    private static String listSetting(final SecurityObject policy, final String setting) {
        return AuthenticationPolicyLists.describe(setting, AuthenticationPolicyLists.held(policy, setting));
    }

    /**
     * DESCRIBE PACKAGES POLICY: one row of the policy's creation, name, language and lists — each in brackets, its
     * packages quoted, the creation blocklist NULL until one is set — and comment (live-verified).
     */
    private static ResultSet describePackagesPolicy(final SecurityObject policy) {
        return new ResultSet(columns("created_on", "name", "language", "allowlist", "blocklist",
            "additional_creation_blocklist", "comment"), Collections.singletonList(new Row(Arrays.<Object>asList(
            ShowResultHelpers.createdOn(policy.getCreatedTime()), policy.getName(), policy.text(LANGUAGE),
            packages(policy, SecurityPropertySpecs.ALLOWLIST), packages(policy, SecurityPropertySpecs.BLOCKLIST),
            packages(policy, "ADDITIONAL_CREATION_BLOCKLIST"), policy.getComment()))));
    }

    /** A packages policy's list as DESCRIBE shows it, {@code ['numpy','pandas>=1']}, or null when it holds none. */
    private static String packages(final SecurityObject policy, final String key) {
        if (policy.getProperty(key) == null) {
            return null;
        }
        final StringBuilder shown = new StringBuilder("[");
        for (final String item : policy.list(key)) {
            shown.append(shown.length() > 1 ? "," : "").append('\'').append(item).append('\'');
        }
        return shown.append(']').toString();
    }

    /**
     * A row of a policy's description. No cell of it is NULL: a property that holds nothing, as a comment never
     * set, and a property with no default, as a name, show the text {@code null} (live-verified).
     */
    private static Row describedRow(final String property, final Object value, final String defaultValue,
                                    final String description) {
        return new Row(Arrays.<Object>asList(property, value == null ? NO_VALUE : value,
            defaultValue == null ? NO_VALUE : defaultValue, description));
    }

    private ResultSet describe(final FrostlakeParser.SecurityObjectListingContext ctx, final SecurityObjectKind kind) {
        // The properties are judged before the object is looked up, as after any other kind: a TYPE changes
        // nothing here and any other name is refused.
        DescribeProperties.describesStage(ctx, queryExecutor);
        if (kind == SecurityObjectKind.NETWORK_POLICY) {
            final String name = SqlIdentifiers.canonical(ctx.identifier());
            final SecurityObject policy = catalog.getSecurityObjects().get(kind, name);
            // A policy the session does not see is missing for it, with the same refusal as an absent one.
            if (policy == null || !seesNetworkPolicy(policy)) {
                throw missing(kind, null, name);
            }
            final List<Row> rows = new ArrayList<>();
            for (final SecurityPropertySpec spec : SecurityPropertySpecs.of(kind)) {
                final List<String> items = policy.list(spec.getName());
                if ("COMMENT".equals(spec.getName()) || items.isEmpty()) {
                    continue;
                }
                if (spec.getName().endsWith(NETWORK_RULE_LIST)) {
                    // A rule list is described as JSON, each rule by its fully qualified name.
                    final StringBuilder json = new StringBuilder("[");
                    for (final String rule : items) {
                        if (json.length() > 1) {
                            json.append(',');
                        }
                        json.append("{\"fullyQualifiedRuleName\":\"").append(rule.replace("\"", "\\\""))
                            .append("\"}");
                    }
                    rows.add(new Row(Arrays.<Object>asList(spec.getName(), json.append(']').toString())));
                } else {
                    rows.add(new Row(Arrays.<Object>asList(spec.getName(), String.join(",", items))));
                }
            }
            return new ResultSet(columns("name", "value"), rows);
        }
        final Schema schema = owningSchema(ctx.qualifiedName());
        final String name = lastPart(ctx.qualifiedName());
        final SecurityObject found = schema.getSecurityObjects().get(kind, name);
        // An object the role is not told about is missing for it, with the same refusal as an absent one.
        final SecurityObject object = found == null || sees(queryExecutor.getSecurityManager(), kind, schema, found)
            ? found : null;
        if (object == null) {
            // Describing a rule asks for any of a list of account privileges, where the rest ask for MONITOR.
            throw kind == SecurityObjectKind.NETWORK_RULE
                ? new RuntimeException(SqlCompilationError.networkRuleToDescribeDoesNotExist(
                    schema.qualifiedName(name)))
                : missing(kind, schema, name);
        }
        final String comment = object.getComment();
        if (kind == SecurityObjectKind.PASSWORD_POLICY) {
            final List<Row> rows = new ArrayList<>();
            rows.add(describedRow("NAME", object.getName(), null, "Name of password policy."));
            rows.add(describedRow("OWNER", object.getOwner(), null, "Owner of password policy."));
            for (final SecurityPropertySpec spec : SecurityPropertySpecs.of(kind)) {
                final String value = object.text(spec.getName());
                rows.add(describedRow(spec.getName(), value != null ? value : spec.getDefaultValue(),
                    spec.getDefaultValue(), spec.getDescription()));
            }
            // COMMENT is listed third, after the name and the owner.
            rows.add(2, rows.remove(rows.size() - 1));
            return new ResultSet(columns("property", "value", "default", "description"), rows);
        }
        if (kind == SecurityObjectKind.NETWORK_RULE) {
            return new ResultSet(columns("created_on", "name", "database_name", "schema_name", "owner", "comment",
                "type", "mode", "value_list"), Collections.singletonList(new Row(Arrays.<Object>asList(
                ShowResultHelpers.createdOn(object.getCreatedTime()), object.getName(), schema.getDatabaseName(),
                schema.getName(), object.getOwner(), comment == null ? "" : comment, object.text("TYPE"), object.text("MODE"),
                object.text("VALUE_LIST")))));
        }
        final String type = object.text("TYPE");
        return new ResultSet(columns("created_on", "name", "schema_name", "database_name", "owner", "comment",
            "secret_type", "username", "oauth_access_token_expiry_time", "oauth_refresh_token_expiry_time",
            "oauth_scopes", "integration_name", "algorithm", "key_length", "workload_identity_federation_issuer",
            "workload_identity_federation_subject"), Collections.singletonList(new Row(Arrays.<Object>asList(
            ShowResultHelpers.createdOn(object.getCreatedTime()), object.getName(), schema.getName(),
            schema.getDatabaseName(), object.getOwner(), comment, type, object.text("USERNAME"), null,
            expiry(object.text("OAUTH_REFRESH_TOKEN_EXPIRY_TIME")),
            object.getProperty("OAUTH_SCOPES") == null ? null : scopes(object),
            object.text("API_AUTHENTICATION"), object.text("ALGORITHM"),
            "SYMMETRIC_KEY".equals(type) ? Long.valueOf(256L) : null, null, null))));
    }
}
