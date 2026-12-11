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
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.jclouds.domain.Credentials;

/**
 * Supplies Azure Storage credentials obtained through Azure AD (Microsoft Entra ID) Workload Identity.
 * <p>
 * The Azure Workload Identity webhook injects AZURE_CLIENT_ID, AZURE_TENANT_ID, AZURE_FEDERATED_TOKEN_FILE and
 * AZURE_AUTHORITY_HOST into pods whose service account is annotated with a managed identity client id. This
 * supplier exchanges the projected Kubernetes service account token for an Azure AD access token scoped to
 * Azure Storage, and returns it as the credential of a jclouds {@link Credentials} whose identity is the
 * storage account name. jclouds sends it as a bearer token when the azureblob provider runs in AZURE_AD mode.
 * </p>
 * <p>
 * The token is cached and refreshed shortly before it expires. The token file is re-read on every refresh,
 * because the kubelet rotates it. jclouds calls {@link #get()} for every request, so the cached path must be
 * cheap and the refresh path must be safe under concurrency.
 * </p>
 */
@Slf4j
public class AzureWorkloadIdentityCredentialSupplier implements Supplier<Credentials> {

    static final String ENV_CLIENT_ID = "AZURE_CLIENT_ID";
    static final String ENV_TENANT_ID = "AZURE_TENANT_ID";
    static final String ENV_FEDERATED_TOKEN_FILE = "AZURE_FEDERATED_TOKEN_FILE";
    static final String ENV_AUTHORITY_HOST = "AZURE_AUTHORITY_HOST";
    static final String DEFAULT_AUTHORITY_HOST = "https://login.microsoftonline.com/";
    static final String STORAGE_SCOPE = "https://storage.azure.com/.default";
    static final String CLIENT_ASSERTION_TYPE = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer";
    // Refresh this long before expiry, so in-flight multipart uploads never carry an expired token. Same value as
    // the Azure SDK (azure-core AccessTokenCache REFRESH_OFFSET) and MSAL (ACCESS_TOKEN_EXPIRE_BUFFER_IN_SEC).
    static final Duration REFRESH_MARGIN = Duration.ofMinutes(5);
    // While the current token is still valid, wait at least this long between refresh attempts, so an Entra ID
    // outage does not make every storage request block on a token request. Same value as azure-core's
    // AccessTokenCache REFRESH_DELAY.
    static final Duration MIN_REFRESH_INTERVAL = Duration.ofSeconds(30);
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(30);

    private final String accountName;
    private final String clientId;
    private final String tenantId;
    private final Path tokenFile;
    private final URI tokenEndpoint;
    private final HttpClient httpClient;
    private final Clock clock;

    private volatile String accessToken;
    private volatile Instant expiresAt = Instant.MIN;
    private volatile Instant nextRefreshAttempt = Instant.MIN;

    AzureWorkloadIdentityCredentialSupplier(String accountName, String clientId, String tenantId, Path tokenFile,
                                            String authorityHost, HttpClient httpClient, Clock clock) {
        this.accountName = accountName;
        this.clientId = clientId;
        this.tenantId = tenantId;
        this.tokenFile = tokenFile;
        String host = StringUtils.isBlank(authorityHost) ? DEFAULT_AUTHORITY_HOST : authorityHost;
        this.tokenEndpoint = URI.create(StringUtils.appendIfMissing(host, "/") + tenantId + "/oauth2/v2.0/token");
        this.httpClient = httpClient;
        this.clock = clock;
    }

    /**
     * Creates a supplier from the variables injected by the Azure Workload Identity webhook.
     *
     * @return the supplier, or null if workload identity is not configured for this pod
     */
    static AzureWorkloadIdentityCredentialSupplier fromEnvironment(String accountName, Map<String, String> env) {
        String clientId = env.get(ENV_CLIENT_ID);
        String tenantId = env.get(ENV_TENANT_ID);
        String tokenFile = env.get(ENV_FEDERATED_TOKEN_FILE);
        if (StringUtils.isAnyBlank(clientId, tenantId, tokenFile)) {
            return null;
        }
        return new AzureWorkloadIdentityCredentialSupplier(accountName, clientId, tenantId, Path.of(tokenFile),
                env.get(ENV_AUTHORITY_HOST),
                HttpClient.newBuilder().connectTimeout(HTTP_TIMEOUT).build(),
                Clock.systemUTC());
    }

    public String getTenantId() {
        return tenantId;
    }

    public String getAccountName() {
        return accountName;
    }

    @Override
    public Credentials get() {
        if (needsRefresh()) {
            refresh();
        }
        return new Credentials(accountName, accessToken);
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
        nextRefreshAttempt = clock.instant().plus(MIN_REFRESH_INTERVAL);
        try {
            fetchToken();
        } catch (InterruptedException e) {
            // Restore the flag so the caller (offload task, broker shutdown) still sees the interrupt.
            Thread.currentThread().interrupt();
            log.warn("Interrupted while getting an Azure workload identity token for storage account {}",
                    accountName);
            throw new IllegalStateException(
                    "Interrupted while getting an Azure workload identity token for storage account " + accountName,
                    e);
        } catch (Exception e) {
            if (accessToken != null && clock.instant().isBefore(expiresAt)) {
                // The current token is inside the refresh margin but still valid: keep using it and retry
                // on the next request, rather than failing offload on a transient Azure AD error.
                log.warn("Failed to refresh the Azure workload identity token for storage account {}, "
                        + "the current token is valid until {}", accountName, expiresAt, e);
                return;
            }
            throw new IllegalStateException(
                    "Failed to get an Azure workload identity token for storage account " + accountName, e);
        }
    }

    private void fetchToken() throws IOException, InterruptedException {
        String assertion = Files.readString(tokenFile, StandardCharsets.UTF_8).trim();
        if (assertion.isEmpty()) {
            throw new IOException("The federated token file " + tokenFile + " is empty");
        }
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "client_credentials");
        form.put("client_id", clientId);
        form.put("scope", STORAGE_SCOPE);
        form.put("client_assertion_type", CLIENT_ASSERTION_TYPE);
        form.put("client_assertion", assertion);
        String body = form.entrySet().stream()
                .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "="
                        + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));

        HttpRequest request = HttpRequest.newBuilder(tokenEndpoint)
                .timeout(HTTP_TIMEOUT)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        JsonObject json = parseObject(response.body());
        String token = stringField(json, "access_token");
        if (response.statusCode() != 200 || token.isEmpty()) {
            // The error body carries error codes and messages only, never a token.
            throw new IOException("Azure AD token endpoint " + tokenEndpoint + " returned HTTP "
                    + response.statusCode() + ": " + stringField(json, "error") + " "
                    + stringField(json, "error_description"));
        }
        String tokenType = stringField(json, "token_type");
        if (!"Bearer".equalsIgnoreCase(tokenType)) {
            // jclouds sends the token as "Authorization: Bearer"; any other token type would be rejected by storage.
            throw new IOException("Azure AD token endpoint " + tokenEndpoint + " returned token type '" + tokenType
                    + "', expected Bearer");
        }
        Instant issuedAt = clock.instant();
        long expiresIn = longField(json, "expires_in");
        if (expiresIn <= 0) {
            throw new IOException("Azure AD token endpoint " + tokenEndpoint + " returned no expires_in");
        }
        accessToken = token;
        expiresAt = issuedAt.plusSeconds(expiresIn);
        log.info("Obtained an Azure workload identity token for storage account {} (client id {}), valid until {}",
                accountName, clientId, expiresAt);
    }

    // A proxy or gateway can answer with HTML or an empty body; treat that as "no fields" so the
    // error message still reports the HTTP status.
    private static JsonObject parseObject(String body) {
        try {
            JsonElement element = JsonParser.parseString(body);
            return element.isJsonObject() ? element.getAsJsonObject() : new JsonObject();
        } catch (JsonParseException e) {
            return new JsonObject();
        }
    }

    private static String stringField(JsonObject json, String name) {
        JsonElement value = json.get(name);
        return value == null || !value.isJsonPrimitive() ? "" : value.getAsString();
    }

    private static long longField(JsonObject json, String name) {
        try {
            String value = stringField(json, name);
            return value.isEmpty() ? 0 : Long.parseLong(value);
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
