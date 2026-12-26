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

package dev.frostlake.http.streaming;

import dev.frostlake.ConcurrentDatabaseEngine;
import dev.frostlake.executor.SqlIdentifiers;
import dev.frostlake.http.BasicCredentials;
import dev.frostlake.http.SessionAdmission;
import dev.frostlake.http.SessionContext;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Who a streaming request is let in as, by the rule of the server's other endpoints. A server that asks for no
 * sign-in lets every request in as the engine's own user, whatever its {@code Authorization} carries: a key-pair
 * JWT, the scoped token exchanged for one, or nothing. One that does ({@code http.authentication=password}) lets in
 * a request that names a user and the user's password in an {@code Authorization: Basic} header, and one that
 * carries a scoped token such a request exchanged; a key pair is not judged, so a JWT opens nothing there.
 *
 * <p>The role a request runs under is the one its token asks for: the {@code scp} claim {@code session:role:<role>}
 * of a JWT (documented), carried on into the scoped token exchanged for it. Without one the user's default role
 * stands.
 */
public final class StreamingAccess {

    /** What a JWT's scope claim asks for a role with, before the role's name (documented). */
    public static final String ROLE_SCOPE = "session:role:";
    /** The code of a role the user may not take, as a login naming it is refused. */
    public static final String ROLE_REFUSED_CODE = "390189";

    /** How long a scoped token is good for, in seconds. */
    private static final long TOKEN_SECONDS = 3600L;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String BEARER = "bearer ";
    /** The header of a scoped token: a client reads the algorithm's name and takes none it does not know. */
    private static final String TOKEN_HEADER = "{\"typ\":\"JWT\",\"alg\":\"HS256\"}";

    private final ConcurrentDatabaseEngine engine;
    /** The users the scoped tokens of a server that asks for a sign-in were exchanged by. */
    private final Map<String, StreamingGrant> exchanged = new ConcurrentHashMap<>();
    /** When each of those tokens ends, in milliseconds. */
    private final Map<String, Long> ends = new ConcurrentHashMap<>();
    /** What the scoped tokens are signed with. */
    private final byte[] tokenKey = new byte[32];

    /**
     * @param engine the engine
     */
    public StreamingAccess(final ConcurrentDatabaseEngine engine) {
        this.engine = engine;
        new SecureRandom().nextBytes(tokenKey);
    }

    /**
     * Who a request runs as.
     *
     * @param authorization the request's {@code Authorization} header, or null
     * @return the grant
     * @throws StreamingRefusal where the server asks for a sign-in and the header carries none it knows
     */
    public StreamingGrant grantOf(final String authorization) {
        final boolean signIn = engine.requiresSignIn();
        if (authorization == null || authorization.isBlank()) {
            if (signIn) {
                throw unauthorized();
            }
            return new StreamingGrant(null, null, null);
        }
        final BasicCredentials basic = BasicCredentials.of(authorization);
        if (basic != null) {
            return new StreamingGrant(null, basic.getUser(), basic.getPassword());
        }
        final String token = authorization.regionMatches(true, 0, BEARER, 0, BEARER.length())
            ? authorization.substring(BEARER.length()).trim() : authorization.trim();
        if (!signIn) {
            return new StreamingGrant(roleClaimed(token), null, null);
        }
        final StreamingGrant known = exchanged.get(token);
        final Long end = ends.get(token);
        if (known == null || end == null || end.longValue() < System.currentTimeMillis()) {
            throw unauthorized();
        }
        return known;
    }

    /**
     * Exchanges a request's credentials for a scoped token: a token in a JWT's three parts, whose claims carry the
     * role and the time the token ends - a client reads the latter to renew it in time. It is signed with a key of
     * this server's own, made as the server starts, which no client can check.
     *
     * @param grant who the request runs as
     * @param scope the scope the exchange asks for: the ingest host, and possibly a role
     * @return the token
     * @throws StreamingRefusal where the user may not sign in, or may not take the role
     */
    public String scopedToken(final StreamingGrant grant, final String scope) {
        String role = grant.role();
        String audience = null;
        for (final String part : scope == null ? new String[0] : scope.trim().split("\\s+")) {
            if (part.startsWith(ROLE_SCOPE)) {
                role = part.substring(ROLE_SCOPE.length());
            } else if (!part.isEmpty()) {
                audience = part;
            }
        }
        // The user and the role are judged here, as a login judges them, so a client that names a role it may not
        // take is told as it starts and holds no token that every later request would be refused under.
        engine.endSession(open(grant.withRole(role)));
        final long now = System.currentTimeMillis();
        final ObjectNode claims = JsonNodeFactory.instance.objectNode();
        claims.put("iss", "frostlake");
        if (audience != null) {
            claims.put("aud", audience);
        }
        if (role != null) {
            claims.put("scp", ROLE_SCOPE + role);
        }
        claims.put("iat", now / 1000L);
        claims.put("exp", now / 1000L + TOKEN_SECONDS);
        claims.put("jti", UUID.randomUUID().toString());
        final Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        final String signed = encoder.encodeToString(TOKEN_HEADER.getBytes(StandardCharsets.UTF_8)) + "."
            + encoder.encodeToString(claims.toString().getBytes(StandardCharsets.UTF_8));
        final String token = signed + "." + encoder.encodeToString(signature(signed));
        if (engine.requiresSignIn()) {
            forgetEnded(now);
            exchanged.put(token, grant.withRole(role));
            ends.put(token, Long.valueOf(now + TOKEN_SECONDS * 1000L));
        }
        return token;
    }

    private byte[] signature(final String signed) {
        try {
            final Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(tokenKey, "HmacSHA256"));
            return mac.doFinal(signed.getBytes(StandardCharsets.UTF_8));
        } catch (final GeneralSecurityException unavailable) {
            throw new IllegalStateException("HmacSHA256 is not available", unavailable);
        }
    }

    private void forgetEnded(final long now) {
        final Iterator<Map.Entry<String, Long>> each = ends.entrySet().iterator();
        while (each.hasNext()) {
            final Map.Entry<String, Long> one = each.next();
            if (one.getValue().longValue() < now) {
                exchanged.remove(one.getKey());
                each.remove();
            }
        }
    }

    /** The role a token's scope claim asks for, or null: a token that is no JWT, or one without the claim. */
    private static String roleClaimed(final String token) {
        final String[] parts = token.split("\\.");
        if (parts.length < 2) {
            return null;
        }
        try {
            final JsonNode claims = MAPPER.readTree(Base64.getUrlDecoder().decode(parts[1]));
            final String scope = claims.path("scp").asString("");
            for (final String part : scope.trim().split("\\s+")) {
                if (part.startsWith(ROLE_SCOPE) && part.length() > ROLE_SCOPE.length()) {
                    return part.substring(ROLE_SCOPE.length());
                }
            }
            return null;
        } catch (final IllegalArgumentException | JacksonException unreadable) {
            return null;
        }
    }

    /**
     * The session a request's statements run in: the request's own, which ends with it. Nobody is let in to it yet
     * (see {@link #enter}).
     *
     * @return the session
     */
    public SessionContext begin() {
        return engine.createSession();
    }

    /**
     * Lets a request in to its session, as the grant's user and under its role, while the request holds the engine:
     * what a request's entry does first (see {@link StreamingEntry}).
     *
     * @param sql   the entry's statements, run in the request's session
     * @param grant who the request runs as
     * @throws StreamingRefusal where the user may not sign in, or may not take the role
     */
    void enter(final StreamingSql sql, final StreamingGrant grant) {
        if (engine.requiresSignIn() && (grant.login() == null || !sql.signIn(grant.login(), grant.password()))) {
            throw unauthorized();
        }
        if (grant.role() != null) {
            try {
                sql.run("USE ROLE IDENTIFIER('" + grant.role().replace("'", "''") + "')");
            } catch (final StreamingStatementFailure refused) {
                throw new StreamingRefusal(403, ROLE_REFUSED_CODE, "Role '"
                    + SqlIdentifiers.canonicalText(grant.role()) + "' specified in the connect string does not"
                    + " exist or not authorized. Contact your local system administrator, or attempt to login with"
                    + " another role, e.g. PUBLIC.");
            }
        }
    }

    /**
     * Opens a session as the grant's user and under its role, for a request that runs no statement of its own in
     * it. The session is the request's own and ends with it. Where neither a sign-in nor a role is asked for,
     * nothing of the engine is waited for.
     *
     * @param grant who the request runs as
     * @return the session
     * @throws StreamingRefusal where the user may not sign in, or may not take the role
     */
    public SessionContext open(final StreamingGrant grant) {
        final SessionContext session = begin();
        if (engine.requiresSignIn() || grant.role() != null) {
            final StreamingEntry entry = new StreamingEntry(this, grant);
            try {
                engine.prepare(session, entry);
                entry.settle();
            } catch (final RuntimeException refused) {
                engine.endSession(session);
                throw refused;
            }
        }
        return session;
    }

    /**
     * Lets in a request that runs no statement: where the server asks for a sign-in, the grant has to open a
     * session as any other request's does.
     *
     * @param grant who the request runs as
     * @throws StreamingRefusal where the user may not sign in, or may not take the role
     */
    public void admit(final StreamingGrant grant) {
        if (engine.requiresSignIn()) {
            engine.endSession(open(grant));
        }
    }

    private static StreamingRefusal unauthorized() {
        return new StreamingRefusal(401, SessionAdmission.REFUSAL_CODE, SessionAdmission.REFUSAL);
    }
}
