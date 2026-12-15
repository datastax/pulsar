/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.bookkeeper.mledger.offload.jcloud.provider;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.jclouds.domain.Credentials;

/**
 * Base class for credential suppliers that give jclouds a short-lived OAuth bearer token obtained through a cloud
 * workload identity mechanism (Azure Workload Identity, GKE Workload Identity).
 * <p>
 * jclouds calls {@link #get()} for every request, so the cached path must be cheap and the refresh path must be
 * safe under concurrency. The token is cached and refreshed {@link #REFRESH_MARGIN} before it expires. If a refresh
 * fails while the current token is still valid, the current token keeps being used and the refresh is retried at
 * most every {@link #MIN_REFRESH_INTERVAL}.
 * </p>
 * <p>
 * Tokens are never written to logs or exception messages: the {@link Credentials} returned by {@link #get()} and
 * {@link Token} redact the token in {@code toString()}, and error messages only carry HTTP status codes and the
 * error fields of failed token responses.
 * </p>
 */
@Slf4j
abstract class RefreshingTokenCredentialSupplier implements Supplier<Credentials> {

    // Refresh this long before expiry, so in-flight multipart uploads never carry an expired token. Same value as
    // the Azure SDK (azure-core AccessTokenCache REFRESH_OFFSET) and MSAL (ACCESS_TOKEN_EXPIRE_BUFFER_IN_SEC).
    static final Duration REFRESH_MARGIN = Duration.ofMinutes(5);
    // While the current token is still valid, wait at least this long between refresh attempts, so an identity
    // provider outage does not make every storage request block on a token request. Same value as azure-core's
    // AccessTokenCache REFRESH_DELAY.
    static final Duration MIN_REFRESH_INTERVAL = Duration.ofSeconds(30);
    static final Duration HTTP_TIMEOUT = Duration.ofSeconds(30);

    protected final Clock clock;

    private final AtomicReference<CachedToken> current = new AtomicReference<>();
    private final AtomicReference<Instant> nextRefreshAttempt = new AtomicReference<>(Instant.MIN);

    RefreshingTokenCredentialSupplier(Clock clock) {
        this.clock = clock;
    }

    /**
     * Fetches a new token. Called with the refresh lock held.
     */
    protected abstract Token fetchToken() throws IOException, InterruptedException;

    /**
     * Describes the token for log and error messages, e.g. "an Azure workload identity token for storage account x".
     * Must not contain the token or any other secret.
     */
    protected abstract String describe();

    @Override
    public Credentials get() {
        CachedToken token = current.get();
        if (needsRefresh(token)) {
            refresh();
            token = current.get();
        }
        return new BearerTokenCredentials(token.identity, token.value);
    }

    private boolean needsRefresh(CachedToken token) {
        Instant now = clock.instant();
        if (token == null || now.isAfter(token.expiresAt)) {
            // No usable token: every request must try to get one.
            return true;
        }
        return now.isAfter(token.expiresAt.minus(REFRESH_MARGIN)) && now.isAfter(nextRefreshAttempt.get());
    }

    private synchronized void refresh() {
        // Another thread may have refreshed while this one waited for the lock.
        CachedToken previous = current.get();
        if (!needsRefresh(previous)) {
            return;
        }
        Instant requestedAt = clock.instant();
        nextRefreshAttempt.set(requestedAt.plus(MIN_REFRESH_INTERVAL));
        try {
            // Problems with the response are reported as IOException, like transport errors, so that both go
            // through the handling below: keep a still-valid token, otherwise fail with IllegalStateException.
            Token token = fetchToken();
            if (!"Bearer".equalsIgnoreCase(token.type)) {
                // jclouds sends the token as "Authorization: Bearer"; any other type would be rejected by storage.
                throw new IOException("The token response for " + describe() + " has token type '" + token.type
                        + "', expected Bearer");
            }
            if (token.expiresInSeconds <= 0) {
                throw new IOException("The token response for " + describe() + " has expires_in "
                        + token.expiresInSeconds + ", expected a positive number of seconds");
            }
            // expires_in is the token's remaining lifetime in seconds, not an epoch timestamp (RFC 6749 section
            // 5.1; Entra ID v2.0 token endpoint; GCE/GKE metadata server). Counting it from before the request
            // was sent errs on the early side.
            Instant expiresAt = requestedAt.plusSeconds(token.expiresInSeconds);
            current.set(new CachedToken(token.identity, token.value, expiresAt));
            log.info("Obtained {}, valid until {}", describe(), expiresAt);
        } catch (InterruptedException e) {
            // Restore the flag so the caller (offload task, broker shutdown) still sees the interrupt.
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while getting " + describe(), e);
        } catch (Exception e) {
            if (previous == null || !clock.instant().isBefore(previous.expiresAt)) {
                // No token yet, or the current one has expired: fail, there is nothing usable to fall back to.
                throw new IllegalStateException("Failed to get " + describe(), e);
            }
            // The current token is inside the refresh margin but still valid: keep using it rather than failing
            // offload on a transient identity provider error. The refresh is retried after MIN_REFRESH_INTERVAL.
            log.warn("Failed to refresh {}, the current token is valid until {}", describe(), previous.expiresAt, e);
        }
    }

    private static final class CachedToken {
        final String identity;
        final String value;
        final Instant expiresAt;

        CachedToken(String identity, String value, Instant expiresAt) {
            this.identity = identity;
            this.value = value;
            this.expiresAt = expiresAt;
        }

        @Override
        public String toString() {
            return "CachedToken[identity=" + identity + ", expiresAt=" + expiresAt + ", value=<redacted>]";
        }
    }

    /**
     * A token returned by {@link #fetchToken()}.
     */
    static final class Token {
        final String identity;
        final String type;
        final String value;
        final long expiresInSeconds;

        Token(String identity, String type, String value, long expiresInSeconds) {
            this.identity = identity;
            this.type = type;
            this.value = value;
            this.expiresInSeconds = expiresInSeconds;
        }

        @Override
        public String toString() {
            return "Token[identity=" + identity + ", type=" + type + ", expiresInSeconds=" + expiresInSeconds
                    + ", value=<redacted>]";
        }
    }

    /**
     * jclouds {@link Credentials#toString()} prints the credential, which here is a bearer token. Redact it, so a
     * log line or exception that formats the credentials (ours, jclouds' or a caller's) cannot leak the token.
     */
    static final class BearerTokenCredentials extends Credentials {
        BearerTokenCredentials(String identity, String token) {
            super(identity, token);
        }

        @Override
        public String toString() {
            return "[identity=" + identity + ", credential=<redacted>]";
        }
    }

    /**
     * Parses a successful token response. The body is not included in the error, because it may hold a token.
     */
    static JsonObject parseTokenResponse(String body, String source) throws IOException {
        try {
            JsonElement element = JsonParser.parseString(body);
            if (element != null && element.isJsonObject()) {
                return element.getAsJsonObject();
            }
        } catch (JsonParseException e) {
            // reported below
        }
        throw new IOException(source + " returned a response that is not a JSON object");
    }

    /**
     * Describes the body of a failed token request for the caller's exception message: the error and
     * error_description fields of an OAuth error response (RFC 6749 section 5.2), or "" if the body is not one.
     * <p>
     * It deliberately does not throw. The caller is already failing the request with an IOException that carries
     * the HTTP status, and a proxy or gateway in front of the token endpoint can answer with HTML, plain text or an
     * empty body. Throwing a parse error here would replace that status, the useful part, with "not JSON".
     * </p>
     */
    static String describeErrorResponse(String body) {
        JsonElement element;
        try {
            element = JsonParser.parseString(body);
        } catch (JsonParseException e) {
            return "";
        }
        if (element == null || !element.isJsonObject()) {
            return "";
        }
        JsonObject json = element.getAsJsonObject();
        return (optionalString(json, "error") + " " + optionalString(json, "error_description")).trim();
    }

    /**
     * Returns a string field, or "" if it is missing or not a primitive.
     */
    static String optionalString(JsonObject json, String name) {
        JsonElement value = json.get(name);
        return value == null || !value.isJsonPrimitive() ? "" : value.getAsString();
    }

    static String requiredString(JsonObject json, String name, String source) throws IOException {
        String value = optionalString(json, name);
        if (value.isEmpty()) {
            throw new IOException(source + " returned a token response without " + name);
        }
        return value;
    }

    static long requiredLong(JsonObject json, String name, String source) throws IOException {
        String value = requiredString(json, name, source);
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw new IOException(source + " returned a token response with a non-numeric " + name);
        }
    }
}
