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

    private volatile String identity;
    private volatile String accessToken;
    private volatile Instant expiresAt = Instant.MIN;
    private volatile Instant nextRefreshAttempt = Instant.MIN;

    RefreshingTokenCredentialSupplier(Clock clock) {
        this.clock = clock;
    }

    /**
     * Fetches a new token. Called with the refresh lock held.
     */
    protected abstract Token fetchToken() throws IOException, InterruptedException;

    /**
     * Describes the token for log and error messages, e.g. "an Azure workload identity token for storage account x".
     */
    protected abstract String describe();

    @Override
    public Credentials get() {
        if (needsRefresh()) {
            refresh();
        }
        return new Credentials(identity, accessToken);
    }

    private boolean needsRefresh() {
        Instant now = clock.instant();
        if (accessToken == null || !now.isBefore(expiresAt)) {
            // No usable token: every request must try to get one.
            return true;
        }
        return !now.isBefore(expiresAt.minus(REFRESH_MARGIN)) && !now.isBefore(nextRefreshAttempt);
    }

    private synchronized void refresh() {
        // Another thread may have refreshed while this one waited for the lock.
        if (!needsRefresh()) {
            return;
        }
        Instant requestedAt = clock.instant();
        nextRefreshAttempt = requestedAt.plus(MIN_REFRESH_INTERVAL);
        try {
            Token token = fetchToken();
            if (!"Bearer".equalsIgnoreCase(token.type)) {
                // jclouds sends the token as "Authorization: Bearer"; any other type would be rejected by storage.
                throw new IOException("The token response for " + describe() + " has token type '" + token.type
                        + "', expected Bearer");
            }
            if (token.expiresInSeconds <= 0) {
                throw new IOException("The token response for " + describe() + " has no expires_in");
            }
            identity = token.identity;
            accessToken = token.value;
            expiresAt = requestedAt.plusSeconds(token.expiresInSeconds);
            log.info("Obtained {}, valid until {}", describe(), expiresAt);
        } catch (InterruptedException e) {
            // Restore the flag so the caller (offload task, broker shutdown) still sees the interrupt.
            Thread.currentThread().interrupt();
            log.warn("Interrupted while getting {}", describe());
            throw new IllegalStateException("Interrupted while getting " + describe(), e);
        } catch (Exception e) {
            if (accessToken != null && clock.instant().isBefore(expiresAt)) {
                // The current token is inside the refresh margin but still valid: keep using it rather than
                // failing offload on a transient identity provider error.
                log.warn("Failed to refresh {}, the current token is valid until {}", describe(), expiresAt, e);
                return;
            }
            throw new IllegalStateException("Failed to get " + describe(), e);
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
    }

    // A proxy or gateway can answer with HTML or an empty body; treat that as "no fields" so error messages
    // still report the HTTP status.
    static JsonObject parseObject(String body) {
        try {
            JsonElement element = JsonParser.parseString(body);
            return element.isJsonObject() ? element.getAsJsonObject() : new JsonObject();
        } catch (JsonParseException e) {
            return new JsonObject();
        }
    }

    static String stringField(JsonObject json, String name) {
        JsonElement value = json.get(name);
        return value == null || !value.isJsonPrimitive() ? "" : value.getAsString();
    }

    static long longField(JsonObject json, String name) {
        try {
            String value = stringField(json, name);
            return value.isEmpty() ? 0 : Long.parseLong(value);
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
