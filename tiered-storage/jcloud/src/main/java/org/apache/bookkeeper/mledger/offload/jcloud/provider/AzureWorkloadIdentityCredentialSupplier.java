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

import com.google.gson.JsonObject;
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
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;
import org.apache.commons.lang3.StringUtils;

/**
 * Supplies Azure Storage credentials obtained through Azure AD (Microsoft Entra ID) Workload Identity.
 * <p>
 * The Azure Workload Identity webhook injects AZURE_CLIENT_ID, AZURE_TENANT_ID, AZURE_FEDERATED_TOKEN_FILE and
 * AZURE_AUTHORITY_HOST into pods whose service account is annotated with a managed identity client id. This
 * supplier exchanges the projected Kubernetes service account token for an Azure AD access token scoped to
 * Azure Storage, and returns it as the credential of a jclouds Credentials whose identity is the storage account
 * name. jclouds sends it as a bearer token when the azureblob provider runs in AZURE_AD mode.
 * </p>
 * <p>
 * Two tokens are involved. The input is the pod's projected Kubernetes service account token, read from
 * AZURE_FEDERATED_TOKEN_FILE: a JWT issued and signed by the cluster's OIDC issuer, with this pod's service account
 * as its subject. The output is the Azure AD access token for Azure Storage. The managed identity has a federated
 * credential that trusts that issuer and subject, so Azure AD accepts the service account token in place of a
 * client secret (the OAuth 2.0 client credentials grant with a client assertion, RFC 7523). This is what
 * azure-identity's WorkloadIdentityCredential does.
 * </p>
 * <p>
 * The token file is re-read on every refresh, because the kubelet rotates it. Caching, refresh and response
 * checks shared with other clouds are in {@link RefreshingTokenCredentialSupplier}.
 * </p>
 */
public class AzureWorkloadIdentityCredentialSupplier extends RefreshingTokenCredentialSupplier {

    static final String ENV_CLIENT_ID = "AZURE_CLIENT_ID";
    static final String ENV_TENANT_ID = "AZURE_TENANT_ID";
    static final String ENV_FEDERATED_TOKEN_FILE = "AZURE_FEDERATED_TOKEN_FILE";
    static final String ENV_AUTHORITY_HOST = "AZURE_AUTHORITY_HOST";
    static final String DEFAULT_AUTHORITY_HOST = "https://login.microsoftonline.com/";
    static final String STORAGE_SCOPE = "https://storage.azure.com/.default";
    // Fixed value defined by RFC 7523 section 2.2: tells Azure AD that client_assertion is a JWT that authenticates
    // the client. It is not a secret and does not identify the server.
    static final String CLIENT_ASSERTION_TYPE = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer";

    private final String accountName;
    private final String clientId;
    private final String tenantId;
    private final Path tokenFile;
    private final URI tokenEndpoint;
    private final HttpClient httpClient;

    AzureWorkloadIdentityCredentialSupplier(String accountName, String clientId, String tenantId, Path tokenFile,
                                            String authorityHost, HttpClient httpClient, Clock clock) {
        super(clock);
        this.accountName = accountName;
        this.clientId = clientId;
        this.tenantId = tenantId;
        this.tokenFile = tokenFile;
        String host = StringUtils.isBlank(authorityHost) ? DEFAULT_AUTHORITY_HOST : authorityHost;
        this.tokenEndpoint = URI.create(StringUtils.appendIfMissing(host, "/") + tenantId + "/oauth2/v2.0/token");
        this.httpClient = httpClient;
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
    protected String describe() {
        return "an Azure workload identity token for storage account " + accountName + " (client id " + clientId
                + ")";
    }

    @Override
    protected Token fetchToken() throws IOException, InterruptedException {
        // The Kubernetes service account token is our proof of identity to Azure AD (the client assertion). It is
        // not the token we are asking for. Read it on every request: the kubelet rotates the file.
        String serviceAccountToken = Files.readString(tokenFile, StandardCharsets.UTF_8).trim();
        if (serviceAccountToken.isEmpty()) {
            throw new IOException("The Kubernetes service account token file " + tokenFile
                    + " (AZURE_FEDERATED_TOKEN_FILE) is empty, so there is no client assertion for Azure AD");
        }
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "client_credentials");
        form.put("client_id", clientId);
        form.put("scope", STORAGE_SCOPE);
        form.put("client_assertion_type", CLIENT_ASSERTION_TYPE);
        form.put("client_assertion", serviceAccountToken);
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
        String source = "Azure AD token endpoint " + tokenEndpoint;
        if (response.statusCode() != 200) {
            // Only the error code and description of the error body are reported; error bodies carry no token.
            JsonObject error = parseErrorResponse(response.body());
            throw new IOException(source + " returned HTTP " + response.statusCode() + ": "
                    + optionalString(error, "error") + " " + optionalString(error, "error_description"));
        }
        JsonObject json = parseTokenResponse(response.body(), source);
        return new Token(accountName, requiredString(json, "token_type", source),
                requiredString(json, "access_token", source), requiredLong(json, "expires_in", source));
    }
}
