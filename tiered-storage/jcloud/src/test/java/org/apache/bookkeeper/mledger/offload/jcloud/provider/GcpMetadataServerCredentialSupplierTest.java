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
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.expectThrows;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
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
import java.util.concurrent.atomic.AtomicInteger;
import org.jclouds.blobstore.BlobStore;
import org.jclouds.domain.Credentials;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

public class GcpMetadataServerCredentialSupplierTest {

    private static final String SA_PATH = GcpMetadataServerCredentialSupplier.SERVICE_ACCOUNT_PATH;
    private static final String EMAIL = "pulsar-offload@my-project.iam.gserviceaccount.com";

    private HttpServer server;
    private String metadataHost;
    private MutableClock clock;
    private final AtomicInteger tokenCalls = new AtomicInteger();
    private final AtomicInteger emailCalls = new AtomicInteger();
    private final AtomicInteger emailFailuresLeft = new AtomicInteger();
    private final List<String> metadataFlavorHeaders = new CopyOnWriteArrayList<>();
    private final List<String> storageAuthHeaders = new CopyOnWriteArrayList<>();
    private volatile int tokenStatus;
    private volatile String tokenBodyOverride;
    private volatile String email;

    @BeforeMethod
    public void setUp() throws IOException {
        tokenCalls.set(0);
        emailCalls.set(0);
        emailFailuresLeft.set(0);
        metadataFlavorHeaders.clear();
        storageAuthHeaders.clear();
        tokenStatus = 200;
        tokenBodyOverride = null;
        email = EMAIL;
        clock = new MutableClock(Instant.parse("2026-12-11T00:00:00Z"));

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(SA_PATH + "email", exchange -> {
            emailCalls.incrementAndGet();
            metadataFlavorHeaders.add(exchange.getRequestHeaders().getFirst("Metadata-Flavor"));
            if (emailFailuresLeft.getAndDecrement() > 0) {
                send(exchange, 503, "Metadata server is not ready");
            } else {
                send(exchange, 200, email);
            }
        });
        server.createContext(SA_PATH + "token", exchange -> {
            int call = tokenCalls.incrementAndGet();
            metadataFlavorHeaders.add(exchange.getRequestHeaders().getFirst("Metadata-Flavor"));
            if (tokenBodyOverride != null) {
                send(exchange, tokenStatus, tokenBodyOverride);
            } else if (tokenStatus == 200) {
                send(exchange, 200, "{\"access_token\":\"gcp-token-" + call
                        + "\",\"expires_in\":3599,\"token_type\":\"Bearer\"}");
            } else {
                send(exchange, tokenStatus, "Unable to generate access token; IAM returned 403 Forbidden");
            }
        });
        // Anything else is a storage request made by jclouds.
        server.createContext("/", this::handleStorage);
        server.start();
        metadataHost = "127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterMethod(alwaysRun = true)
    public void tearDown() {
        server.stop(0);
    }

    private void handleStorage(HttpExchange exchange) throws IOException {
        storageAuthHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        send(exchange, 200, "{\"kind\":\"storage#bucket\",\"id\":\"offload-bucket\",\"name\":\"offload-bucket\"}");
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

    private GcpMetadataServerCredentialSupplier newSupplier() {
        return new GcpMetadataServerCredentialSupplier(metadataHost, HttpClient.newHttpClient(), clock,
                GcpMetadataServerCredentialSupplier.EMAIL_ATTEMPTS, Duration.ofMillis(1));
    }

    @Test
    public void readsEmailOnceWhenCreated() {
        GcpMetadataServerCredentialSupplier supplier = newSupplier();
        assertEquals(emailCalls.get(), 1);
        assertEquals(tokenCalls.get(), 0);

        supplier.get();
        assertEquals(emailCalls.get(), 1);
        assertEquals(tokenCalls.get(), 1);
    }

    @Test
    public void retriesEmailWhileMetadataServerIsNotReady() {
        emailFailuresLeft.set(GcpMetadataServerCredentialSupplier.EMAIL_ATTEMPTS - 1);

        assertEquals(newSupplier().get().identity, EMAIL);
        assertEquals(emailCalls.get(), GcpMetadataServerCredentialSupplier.EMAIL_ATTEMPTS);
    }

    @Test
    public void failsWhenEmailCannotBeReadAfterRetries() {
        emailFailuresLeft.set(Integer.MAX_VALUE);

        IllegalStateException e = expectThrows(IllegalStateException.class, this::newSupplier);
        assertTrue(e.getMessage().contains("after " + GcpMetadataServerCredentialSupplier.EMAIL_ATTEMPTS
                + " attempts"), e.getMessage());
        assertTrue(e.getCause().getMessage().contains("HTTP 503"), e.getCause().getMessage());
        assertEquals(emailCalls.get(), GcpMetadataServerCredentialSupplier.EMAIL_ATTEMPTS);
        assertEquals(tokenCalls.get(), 0);
    }

    @Test
    public void failsOnEmptyEmail() {
        email = "";
        IllegalStateException e = expectThrows(IllegalStateException.class, this::newSupplier);
        assertTrue(e.getCause().getMessage().contains("empty service account"), e.getCause().getMessage());
    }

    @Test
    public void returnsServiceAccountEmailAndToken() {
        Credentials credentials = newSupplier().get();

        assertEquals(credentials.identity, EMAIL);
        assertEquals(credentials.credential, "gcp-token-1");
        assertEquals(metadataFlavorHeaders, List.of("Google", "Google"));
    }

    @Test
    public void cachesTokenUntilRefreshMarginAndFetchesEmailOnce() {
        GcpMetadataServerCredentialSupplier supplier = newSupplier();
        assertEquals(supplier.get().credential, "gcp-token-1");

        clock.advance(Duration.ofMinutes(54));
        assertEquals(supplier.get().credential, "gcp-token-1");
        assertEquals(tokenCalls.get(), 1);

        clock.advance(Duration.ofMinutes(1));
        Credentials refreshed = supplier.get();
        assertEquals(refreshed.credential, "gcp-token-2");
        assertEquals(refreshed.identity, EMAIL);
        assertEquals(tokenCalls.get(), 2);
        assertEquals(emailCalls.get(), 1);
    }

    @Test
    public void keepsValidTokenWhenRefreshFailsAndFailsOnceExpired() {
        GcpMetadataServerCredentialSupplier supplier = newSupplier();
        assertEquals(supplier.get().credential, "gcp-token-1");

        tokenStatus = 500;
        clock.advance(Duration.ofMinutes(56));
        assertEquals(supplier.get().credential, "gcp-token-1");

        clock.advance(Duration.ofMinutes(4));
        IllegalStateException e = expectThrows(IllegalStateException.class, supplier::get);
        assertTrue(e.getCause().getMessage().contains("HTTP 500"), e.getCause().getMessage());
        assertTrue(e.getCause().getMessage().contains("IAM returned 403"), e.getCause().getMessage());
    }

    @Test
    public void rejectsTokenResponseThatIsNotJsonWithoutEchoingIt() {
        tokenBodyOverride = "<html>gcp-token-x</html>";
        IllegalStateException e = expectThrows(IllegalStateException.class, newSupplier()::get);
        assertTrue(e.getCause().getMessage().contains("not a JSON object"), e.getCause().getMessage());
        assertFalse(e.getCause().getMessage().contains("gcp-token-x"), e.getCause().getMessage());
    }

    @Test
    public void rejectsTokenResponseWithoutAccessToken() {
        tokenBodyOverride = "{\"expires_in\":3599,\"token_type\":\"Bearer\"}";
        IllegalStateException e = expectThrows(IllegalStateException.class, newSupplier()::get);
        assertTrue(e.getCause().getMessage().contains("without access_token"), e.getCause().getMessage());
    }

    @Test
    public void credentialsToStringDoesNotExposeToken() {
        Credentials credentials = newSupplier().get();
        assertEquals(credentials.credential, "gcp-token-1");
        assertFalse(credentials.toString().contains("gcp-token-1"), credentials.toString());
        assertTrue(credentials.toString().contains(EMAIL), credentials.toString());
    }

    @Test
    public void acceptsWorkloadIdentityPrincipalWithoutServiceAccount() {
        email = "my-project.svc.id.goog";
        assertEquals(newSupplier().get().identity, "my-project.svc.id.goog");
    }

    @Test
    public void metadataHostDefaultsAndCanBeOverridden() {
        assertEquals(GcpMetadataServerCredentialSupplier.serviceAccountUri(null, "token").toString(),
                "http://metadata.google.internal" + SA_PATH + "token");
        assertEquals(GcpMetadataServerCredentialSupplier.serviceAccountUri("169.254.169.254:8080/", "email")
                        .toString(), "http://169.254.169.254:8080" + SA_PATH + "email");

        GcpMetadataServerCredentialSupplier supplier =
                GcpMetadataServerCredentialSupplier.fromEnvironment(metadataEnv());
        assertEquals(supplier.getTokenUri().toString(), "http://" + metadataHost + SA_PATH + "token");
        assertEquals(supplier.get().identity, EMAIL);
    }

    private Map<String, String> metadataEnv() {
        Map<String, String> env = new HashMap<>();
        env.put(GcpMetadataServerCredentialSupplier.ENV_METADATA_HOST, metadataHost);
        return env;
    }

    @Test
    public void gcsCredentialsPreferKeyFile() throws IOException {
        Path keyFile = Files.createTempFile("gcs-key", ".json");
        try {
            Files.writeString(keyFile, "{}");
            TieredStorageConfiguration config = gcsConfig(keyFile.toString());

            JCloudBlobStoreProvider.GCS_CREDENTIAL_BUILDER.buildCredentials(config, metadataEnv());

            assertFalse(config.getProviderCredentials() instanceof GcpMetadataServerCredentialSupplier);
            assertEquals(emailCalls.get(), 0);
            assertEquals(tokenCalls.get(), 0);
        } finally {
            Files.deleteIfExists(keyFile);
        }
    }

    @Test
    public void gcsCredentialsUseMetadataServerWithoutKeyFile() {
        TieredStorageConfiguration config = gcsConfig(null);

        JCloudBlobStoreProvider.GCS_CREDENTIAL_BUILDER.buildCredentials(config, metadataEnv());

        assertTrue(config.getProviderCredentials() instanceof GcpMetadataServerCredentialSupplier);
        assertEquals(emailCalls.get(), 1);
    }

    @Test
    public void gcsCredentialsFailForMissingKeyFile() {
        TieredStorageConfiguration config = gcsConfig("/does/not/exist.json");
        expectThrows(IllegalArgumentException.class,
                () -> JCloudBlobStoreProvider.GCS_CREDENTIAL_BUILDER.buildCredentials(config, new HashMap<>()));
    }

    /**
     * End to end through jclouds: the google-cloud-storage blob store built with metadata server credentials must
     * send the token as a bearer token, and must pick up a refreshed token without rebuilding the blob store.
     */
    @Test
    public void blobStoreSendsBearerTokenAndPicksUpRefresh() {
        TieredStorageConfiguration config = gcsConfig(null);
        GcpMetadataServerCredentialSupplier supplier = newSupplier();
        config.setProviderCredentials(supplier);

        BlobStore blobStore = JCloudBlobStoreProvider.GOOGLE_CLOUD_STORAGE.getBlobStore(config);
        assertTrue(blobStore.containerExists("offload-bucket"));
        assertEquals(storageAuthHeaders.get(storageAuthHeaders.size() - 1), "Bearer gcp-token-1");

        clock.advance(Duration.ofMinutes(56));
        assertTrue(blobStore.containerExists("offload-bucket"));
        assertEquals(storageAuthHeaders.get(storageAuthHeaders.size() - 1), "Bearer gcp-token-2");
        assertSame(config.getProviderCredentials(), supplier);
    }

    private TieredStorageConfiguration gcsConfig(String keyFile) {
        Map<String, String> map = new HashMap<>();
        map.put(TieredStorageConfiguration.BLOB_STORE_PROVIDER_KEY,
                JCloudBlobStoreProvider.GOOGLE_CLOUD_STORAGE.getDriver());
        map.put("managedLedgerOffloadBucket", "offload-bucket");
        map.put("managedLedgerOffloadServiceEndpoint", "http://" + metadataHost);
        if (keyFile != null) {
            map.put(TieredStorageConfiguration.GCS_ACCOUNT_KEY_FILE_FIELD, keyFile);
        }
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
