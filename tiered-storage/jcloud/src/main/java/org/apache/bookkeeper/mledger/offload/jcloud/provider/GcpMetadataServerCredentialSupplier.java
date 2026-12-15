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
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

/**
 * Supplies Google Cloud Storage credentials from the GCE/GKE metadata server.
 * <p>
 * With GKE Workload Identity, a pod whose Kubernetes service account is bound to a Google service account (the
 * {@code iam.gke.io/gcp-service-account} annotation) gets OAuth access tokens for that Google service account from
 * the metadata server, without any key file. This supplier returns the token as the credential of a jclouds
 * Credentials whose identity is the service account email. jclouds sends it as a bearer token when the
 * google-cloud-storage provider runs with bearer token credentials, and derives the GCP project from the email as
 * it does for a JSON key file.
 * </p>
 * <p>
 * The metadata host can be overridden with GCE_METADATA_HOST, the variable Google's client libraries use.
 * The service account email is read once, when the supplier is created; the offloader creates it when it first
 * builds a blob store. Caching and refresh of tokens are handled by {@link RefreshingTokenCredentialSupplier}.
 * </p>
 */
@Slf4j
public class GcpMetadataServerCredentialSupplier extends RefreshingTokenCredentialSupplier {

    static final String ENV_METADATA_HOST = "GCE_METADATA_HOST";
    static final String DEFAULT_METADATA_HOST = "metadata.google.internal";
    // Fixed path of the GCE/GKE metadata server API; the host is configurable through GCE_METADATA_HOST.
    static final String SERVICE_ACCOUNT_PATH = "/computeMetadata/v1/instance/service-accounts/default/"; // NOSONAR

    // The GKE metadata server can briefly fail right after a pod starts, so reading the email is retried a few
    // times (waiting 1s, then 2s) before giving up.
    static final int EMAIL_ATTEMPTS = 3;
    static final Duration EMAIL_RETRY_DELAY = Duration.ofSeconds(1);

    private final URI tokenUri;
    private final HttpClient httpClient;
    private final String email;

    GcpMetadataServerCredentialSupplier(String metadataHost, HttpClient httpClient, Clock clock) {
        this(metadataHost, httpClient, clock, EMAIL_ATTEMPTS, EMAIL_RETRY_DELAY);
    }

    GcpMetadataServerCredentialSupplier(String metadataHost, HttpClient httpClient, Clock clock, int emailAttempts,
                                        Duration emailRetryDelay) {
        super(clock);
        this.tokenUri = serviceAccountUri(metadataHost, "token");
        this.httpClient = httpClient;
        URI emailUri = serviceAccountUri(metadataHost, "email");
        try {
            this.email = fetchEmail(emailUri, emailAttempts, emailRetryDelay);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while getting the service account from GCP metadata server "
                    + emailUri, e);
        }
    }

    static URI serviceAccountUri(String metadataHost, String name) {
        String host = StringUtils.isBlank(metadataHost) ? DEFAULT_METADATA_HOST : metadataHost.trim();
        String base = StringUtils.removeEnd(host.contains("://") ? host : "http://" + host, "/");
        return URI.create(base + SERVICE_ACCOUNT_PATH + name);
    }

    static GcpMetadataServerCredentialSupplier fromEnvironment(Map<String, String> env) {
        return new GcpMetadataServerCredentialSupplier(env.get(ENV_METADATA_HOST),
                HttpClient.newBuilder().connectTimeout(HTTP_TIMEOUT).build(),
                Clock.systemUTC());
    }

    URI getTokenUri() {
        return tokenUri;
    }

    @Override
    protected String describe() {
        return "a GCP metadata server token for service account " + email;
    }

    /**
     * Reads the service account email, retrying transient failures, and fails with an IllegalStateException if it
     * cannot be read, so that a missing or broken workload identity binding fails offload with a clear error.
     */
    private String fetchEmail(URI emailUri, int attempts, Duration retryDelay) throws InterruptedException {
        Duration delay = retryDelay;
        for (int attempt = 1; ; attempt++) {
            try {
                String serviceAccount = get(emailUri).trim();
                if (serviceAccount.isEmpty()) {
                    throw new IOException("GCP metadata server " + emailUri + " returned an empty service account");
                }
                if (!serviceAccount.endsWith(".gserviceaccount.com")) {
                    // Workload Identity Federation without a Google service account returns
                    // "<project>.svc.id.goog". Blob reads and writes still work, but jclouds needs a service account
                    // email to derive the project, e.g. for creating a missing bucket.
                    log.warn("The GCP metadata server returned '{}', which is not a Google service account email. "
                            + "Bind the broker's Kubernetes service account to a Google service account "
                            + "(iam.gke.io/gcp-service-account) for full GCS offload support.", serviceAccount);
                }
                return serviceAccount;
            } catch (IOException e) {
                if (attempt >= attempts) {
                    throw new IllegalStateException("Failed to get the service account from GCP metadata server "
                            + emailUri + " after " + attempts + " attempts", e);
                }
                log.warn("Failed to get the service account from GCP metadata server {} (attempt {} of {}), "
                        + "retrying in {}: {}", emailUri, attempt, attempts, delay, e.getMessage());
            }
            Thread.sleep(delay.toMillis());
            delay = delay.multipliedBy(2);
        }
    }

    @Override
    protected Token fetchToken() throws IOException, InterruptedException {
        String source = "GCP metadata server " + tokenUri;
        JsonObject json = parseTokenResponse(get(tokenUri), source);
        return new Token(email, requiredString(json, "token_type", source),
                requiredString(json, "access_token", source), requiredLong(json, "expires_in", source));
    }

    private String get(URI uri) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(HTTP_TIMEOUT)
                .header("Metadata-Flavor", "Google")
                .GET()
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            // Error bodies from the metadata server are plain text messages, never tokens.
            throw new IOException("GCP metadata server " + uri + " returned HTTP " + response.statusCode() + ": "
                    + StringUtils.abbreviate(StringUtils.trimToEmpty(response.body()), 300));
        }
        return response.body();
    }
}
