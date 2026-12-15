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

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.expectThrows;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jclouds.blobstore.BlobStore;
import org.jclouds.domain.Credentials;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

public class AzureWorkloadIdentityCredentialSupplierTest {

    private static final String TENANT = "tenant-1";
    private static final String CLIENT = "client-1";
    private static final String ACCOUNT = "offloadaccount";

    private HttpServer server;
    private String authorityHost;
    private Path tokenFile;
    private MutableClock clock;
    private final AtomicInteger tokenCalls = new AtomicInteger();
    private final List<Map<String, String>> tokenForms = new CopyOnWriteArrayList<>();
    private final List<String> storageAuthHeaders = new CopyOnWriteArrayList<>();
    private volatile int tokenStatus;
    private volatile long expiresIn;
    private volatile String tokenBodyOverride;
    private CountDownLatch releaseSlowToken;

    @BeforeMethod
    public void setUp() throws IOException {
        tokenCalls.set(0);
        tokenForms.clear();
        storageAuthHeaders.clear();
        tokenStatus = 200;
        expiresIn = 3600;
        tokenBodyOverride = null;
        releaseSlowToken = new CountDownLatch(1);
        clock = new MutableClock(Instant.parse("2026-12-09T00:00:00Z"));
        tokenFile = Files.createTempFile("azure-identity-token", "");
        Files.writeString(tokenFile, "k8s-sa-token-1\n");

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/" + TENANT + "/oauth2/v2.0/token", this::handleToken);
        // Never answers until the test ends, so a token request stays in flight.
        server.createContext("/slow-tenant/oauth2/v2.0/token", exchange -> {
            try {
                releaseSlowToken.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            send(exchange, 503, "");
        });
        // Anything else is a storage request made by jclouds.
        server.createContext("/", this::handleStorage);
        server.start();
        authorityHost = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
    }

    @AfterMethod(alwaysRun = true)
    public void tearDown() throws IOException {
        releaseSlowToken.countDown();
        server.stop(0);
        Files.deleteIfExists(tokenFile);
        System.clearProperty("jclouds.endpoint");
    }

    private void handleToken(HttpExchange exchange) throws IOException {
        int call = tokenCalls.incrementAndGet();
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        Map<String, String> form = new HashMap<>();
        for (String pair : body.split("&")) {
            String[] kv = pair.split("=", 2);
            form.put(URLDecoder.decode(kv[0], StandardCharsets.UTF_8),
                    URLDecoder.decode(kv[1], StandardCharsets.UTF_8));
        }
        tokenForms.add(form);
        String response = tokenBodyOverride != null ? tokenBodyOverride : tokenStatus == 200
                ? "{\"token_type\":\"Bearer\",\"expires_in\":" + expiresIn
                        + ",\"access_token\":\"aad-token-" + call + "\"}"
                : "{\"error\":\"invalid_client\",\"error_description\":\"AADSTS700016: application not found\"}";
        send(exchange, tokenStatus, response);
    }

    private void handleStorage(HttpExchange exchange) throws IOException {
        storageAuthHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
        exchange.getResponseHeaders().add("ETag", "\"0x1\"");
        exchange.getResponseHeaders().add("Last-Modified", "Wed, 09 Dec 2026 00:00:00 GMT");
        send(exchange, 200, "");
    }

    private static void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        }
        exchange.close();
    }

    private AzureWorkloadIdentityCredentialSupplier newSupplier() {
        return new AzureWorkloadIdentityCredentialSupplier(ACCOUNT, CLIENT, TENANT, tokenFile, authorityHost,
                HttpClient.newHttpClient(), clock);
    }

    @Test
    public void exchangesFederatedTokenForStorageToken() {
        Credentials credentials = newSupplier().get();

        assertEquals(credentials.identity, ACCOUNT);
        assertEquals(credentials.credential, "aad-token-1");
        Map<String, String> form = tokenForms.get(0);
        assertEquals(form.get("grant_type"), "client_credentials");
        assertEquals(form.get("client_id"), CLIENT);
        assertEquals(form.get("scope"), "https://storage.azure.com/.default");
        assertEquals(form.get("client_assertion_type"), "urn:ietf:params:oauth:client-assertion-type:jwt-bearer");
        assertEquals(form.get("client_assertion"), "k8s-sa-token-1");
    }

    @Test
    public void cachesTokenUntilRefreshMargin() throws IOException {
        AzureWorkloadIdentityCredentialSupplier supplier = newSupplier();
        assertEquals(supplier.get().credential, "aad-token-1");

        // expires_in 3600: the refresh margin starts at 55 minutes.
        clock.advance(Duration.ofMinutes(55));
        assertEquals(supplier.get().credential, "aad-token-1");
        assertEquals(tokenCalls.get(), 1);

        // Inside the 5 minute margin: refresh, re-reading the rotated token file.
        Files.writeString(tokenFile, "k8s-sa-token-2");
        clock.advance(Duration.ofSeconds(1));
        assertEquals(supplier.get().credential, "aad-token-2");
        assertEquals(tokenCalls.get(), 2);
        assertEquals(tokenForms.get(1).get("client_assertion"), "k8s-sa-token-2");
    }

    @Test
    public void keepsValidTokenWhenRefreshFails() {
        AzureWorkloadIdentityCredentialSupplier supplier = newSupplier();
        assertEquals(supplier.get().credential, "aad-token-1");

        tokenStatus = 400;
        clock.advance(Duration.ofMinutes(57));
        assertEquals(supplier.get().credential, "aad-token-1");

        // Once the token has expired, a failed refresh must fail the request.
        clock.advance(Duration.ofMinutes(4));
        IllegalStateException e = expectThrows(IllegalStateException.class, supplier::get);
        assertTrue(e.getCause().getMessage().contains("AADSTS700016"), e.getCause().getMessage());
    }

    @Test
    public void waitsBetweenFailedRefreshAttemptsWhileTokenIsValid() {
        AzureWorkloadIdentityCredentialSupplier supplier = newSupplier();
        assertEquals(supplier.get().credential, "aad-token-1");

        tokenStatus = 503;
        clock.advance(Duration.ofMinutes(56));
        assertEquals(supplier.get().credential, "aad-token-1");
        assertEquals(tokenCalls.get(), 2);

        // Within 30 seconds of the failed attempt: no new token request.
        clock.advance(Duration.ofSeconds(29));
        assertEquals(supplier.get().credential, "aad-token-1");
        assertEquals(tokenCalls.get(), 2);

        // After 30 seconds: retry, and pick up the new token once Entra ID recovers.
        tokenStatus = 200;
        clock.advance(Duration.ofSeconds(2));
        assertEquals(supplier.get().credential, "aad-token-3");
        assertEquals(tokenCalls.get(), 3);
    }

    @Test
    public void rejectsNonBearerTokenType() {
        tokenBodyOverride = "{\"token_type\":\"pop\",\"expires_in\":3600,\"access_token\":\"aad-token-x\"}";
        IllegalStateException e = expectThrows(IllegalStateException.class, newSupplier()::get);
        assertTrue(e.getCause().getMessage().contains("expected Bearer"), e.getCause().getMessage());
    }

    @Test
    public void rejectsSuccessResponseThatIsNotJsonWithoutEchoingIt() {
        tokenBodyOverride = "access_token=aad-token-x&expires_in=3600";
        IllegalStateException e = expectThrows(IllegalStateException.class, newSupplier()::get);
        assertTrue(e.getCause().getMessage().contains("not a JSON object"), e.getCause().getMessage());
        assertFalse(e.getCause().getMessage().contains("aad-token-x"), e.getCause().getMessage());
    }

    @Test
    public void rejectsResponseWithoutExpiresIn() {
        tokenBodyOverride = "{\"token_type\":\"Bearer\",\"access_token\":\"aad-token-x\"}";
        IllegalStateException e = expectThrows(IllegalStateException.class, newSupplier()::get);
        assertTrue(e.getCause().getMessage().contains("without expires_in"), e.getCause().getMessage());
    }

    @Test
    public void rejectsNonNumericExpiresIn() {
        tokenBodyOverride = "{\"token_type\":\"Bearer\",\"expires_in\":\"soon\",\"access_token\":\"t\"}";
        IllegalStateException e = expectThrows(IllegalStateException.class, newSupplier()::get);
        assertTrue(e.getCause().getMessage().contains("non-numeric expires_in"), e.getCause().getMessage());
    }

    @Test
    public void expiresInIsSecondsFromNowNotAnEpoch() {
        expiresIn = 600;
        AzureWorkloadIdentityCredentialSupplier supplier = newSupplier();
        assertEquals(supplier.get().credential, "aad-token-1");
        // 600 seconds, minus the 5 minute refresh margin: cached for 5 minutes, refreshed just after.
        clock.advance(Duration.ofMinutes(5));
        assertEquals(supplier.get().credential, "aad-token-1");
        clock.advance(Duration.ofSeconds(1));
        assertEquals(supplier.get().credential, "aad-token-2");
    }

    @Test
    public void credentialsToStringDoesNotExposeToken() {
        Credentials credentials = newSupplier().get();
        assertEquals(credentials.credential, "aad-token-1");
        assertFalse(credentials.toString().contains("aad-token-1"), credentials.toString());
        assertTrue(credentials.toString().contains(ACCOUNT), credentials.toString());
    }

    @Test
    public void failsOnEmptyTokenFile() throws IOException {
        Files.writeString(tokenFile, "\n");
        IllegalStateException e = expectThrows(IllegalStateException.class, newSupplier()::get);
        assertTrue(e.getCause().getMessage().contains("is empty"), e.getCause().getMessage());
        assertEquals(tokenCalls.get(), 0);
    }

    @Test
    public void failsWhenFirstTokenRequestFails() {
        tokenStatus = 401;
        expectThrows(IllegalStateException.class, newSupplier()::get);
    }

    @Test
    public void reportsHttpStatusWhenErrorBodyIsNotJson() {
        tokenStatus = 502;
        tokenBodyOverride = "<html><body>Bad Gateway</body></html>";
        IllegalStateException e = expectThrows(IllegalStateException.class, newSupplier()::get);
        assertTrue(e.getCause().getMessage().endsWith("returned HTTP 502"), e.getCause().getMessage());
    }

    @Test
    public void reportsHttpStatusWhenErrorBodyIsJsonButNotAnObject() {
        tokenStatus = 503;
        tokenBodyOverride = "[\"Service Unavailable\"]";
        IllegalStateException e = expectThrows(IllegalStateException.class, newSupplier()::get);
        assertTrue(e.getCause().getMessage().endsWith("returned HTTP 503"), e.getCause().getMessage());
    }

    @Test
    public void restoresInterruptFlagWhenInterrupted() {
        AzureWorkloadIdentityCredentialSupplier supplier = new AzureWorkloadIdentityCredentialSupplier(ACCOUNT,
                CLIENT, "slow-tenant", tokenFile, authorityHost, HttpClient.newHttpClient(), clock);
        Thread.currentThread().interrupt();
        try {
            IllegalStateException e = expectThrows(IllegalStateException.class, supplier::get);
            assertTrue(e.getCause() instanceof InterruptedException, String.valueOf(e.getCause()));
            assertTrue(Thread.currentThread().isInterrupted(), "interrupt flag must be restored");
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    public void fromEnvironmentRequiresAllWebhookVariables() {
        Map<String, String> env = new HashMap<>();
        env.put("AZURE_CLIENT_ID", CLIENT);
        env.put("AZURE_TENANT_ID", TENANT);
        assertNull(AzureWorkloadIdentityCredentialSupplier.fromEnvironment(ACCOUNT, env));

        env.put("AZURE_FEDERATED_TOKEN_FILE", tokenFile.toString());
        AzureWorkloadIdentityCredentialSupplier supplier =
                AzureWorkloadIdentityCredentialSupplier.fromEnvironment(ACCOUNT, env);
        assertEquals(supplier.getTenantId(), TENANT);
        assertEquals(supplier.getAccountName(), ACCOUNT);
    }

    @Test
    public void credentialBuilderPrefersAccountKey() {
        TieredStorageConfiguration config = azureConfig();
        Map<String, String> env = workloadIdentityEnv();
        env.put("AZURE_STORAGE_ACCESS_KEY", "account-key");

        JCloudBlobStoreProvider.AZURE_CREDENTIAL_BUILDER.buildCredentials(config, env);

        Credentials credentials = config.getProviderCredentials().get();
        assertEquals(credentials.identity, ACCOUNT);
        assertEquals(credentials.credential, "account-key");
        assertEquals(tokenCalls.get(), 0);
    }

    @Test
    public void credentialBuilderUsesWorkloadIdentityWithoutAccountKey() {
        TieredStorageConfiguration config = azureConfig();

        JCloudBlobStoreProvider.AZURE_CREDENTIAL_BUILDER.buildCredentials(config, workloadIdentityEnv());

        assertTrue(config.getProviderCredentials() instanceof AzureWorkloadIdentityCredentialSupplier);
    }

    @Test
    public void credentialBuilderFailsWithoutKeyOrWorkloadIdentity() {
        Map<String, String> env = new HashMap<>();
        env.put("AZURE_STORAGE_ACCOUNT", ACCOUNT);
        IllegalArgumentException e = expectThrows(IllegalArgumentException.class,
                () -> JCloudBlobStoreProvider.AZURE_CREDENTIAL_BUILDER.buildCredentials(azureConfig(), env));
        assertTrue(e.getMessage().contains("workload identity is not configured"), e.getMessage());
    }

    /**
     * End to end through jclouds: the azureblob blob store built in workload identity mode must send the Azure AD
     * token as a bearer token, and must pick up a refreshed token without rebuilding the blob store.
     */
    @Test
    public void blobStoreSendsBearerTokenAndPicksUpRefresh() {
        System.setProperty("jclouds.endpoint", authorityHost);
        TieredStorageConfiguration config = azureConfig();
        AzureWorkloadIdentityCredentialSupplier supplier = newSupplier();
        config.setProviderCredentials(supplier);

        BlobStore blobStore = JCloudBlobStoreProvider.AZURE_BLOB.getBlobStore(config);
        assertTrue(blobStore.containerExists("offload-bucket"));
        assertEquals(storageAuthHeaders.get(storageAuthHeaders.size() - 1), "Bearer aad-token-1");

        clock.advance(Duration.ofMinutes(56));
        assertTrue(blobStore.containerExists("offload-bucket"));
        assertEquals(storageAuthHeaders.get(storageAuthHeaders.size() - 1), "Bearer aad-token-2");
        assertSame(config.getProviderCredentials(), supplier);
    }

    private Map<String, String> workloadIdentityEnv() {
        Map<String, String> env = new HashMap<>();
        env.put("AZURE_STORAGE_ACCOUNT", ACCOUNT);
        env.put("AZURE_CLIENT_ID", CLIENT);
        env.put("AZURE_TENANT_ID", TENANT);
        env.put("AZURE_FEDERATED_TOKEN_FILE", tokenFile.toString());
        env.put("AZURE_AUTHORITY_HOST", authorityHost);
        return env;
    }

    private static TieredStorageConfiguration azureConfig() {
        Map<String, String> map = new HashMap<>();
        map.put(TieredStorageConfiguration.BLOB_STORE_PROVIDER_KEY, JCloudBlobStoreProvider.AZURE_BLOB.getDriver());
        map.put("managedLedgerOffloadBucket", "offload-bucket");
        map.put("managedLedgerOffloadServiceEndpoint", "https://" + ACCOUNT + ".blob.core.windows.net");
        return new TieredStorageConfiguration(map);
    }

    private static final class MutableClock extends Clock {
        private volatile Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
