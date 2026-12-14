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

import static org.apache.bookkeeper.mledger.offload.jcloud.provider.TieredStorageConfiguration.GCS_ACCOUNT_KEY_FILE_FIELD;
import static org.apache.bookkeeper.mledger.offload.jcloud.provider.TieredStorageConfiguration.S3_ID_FIELD;
import static org.apache.bookkeeper.mledger.offload.jcloud.provider.TieredStorageConfiguration.S3_ROLE_FIELD;
import static org.apache.bookkeeper.mledger.offload.jcloud.provider.TieredStorageConfiguration.S3_ROLE_SESSION_NAME_FIELD;
import static org.apache.bookkeeper.mledger.offload.jcloud.provider.TieredStorageConfiguration.S3_SECRET_FIELD;
import com.amazonaws.auth.AWSCredentials;
import com.amazonaws.auth.AWSCredentialsProvider;
import com.amazonaws.auth.AWSSessionCredentials;
import com.amazonaws.auth.AWSStaticCredentialsProvider;
import com.amazonaws.auth.BasicAWSCredentials;
import com.amazonaws.auth.DefaultAWSCredentialsProviderChain;
import com.amazonaws.auth.STSAssumeRoleSessionCredentialsProvider;
import com.google.common.base.Strings;
import com.google.common.io.Files;
import java.io.File;
import java.io.IOException;
import java.io.Serializable;
import java.nio.charset.Charset;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.apache.bookkeeper.mledger.offload.jcloud.provider.TieredStorageConfiguration.BlobStoreBuilder;
import org.apache.bookkeeper.mledger.offload.jcloud.provider.TieredStorageConfiguration.ConfigValidation;
import org.apache.bookkeeper.mledger.offload.jcloud.provider.TieredStorageConfiguration.CredentialBuilder;
import org.apache.commons.lang3.StringUtils;
import org.apache.pulsar.jclouds.ShadedJCloudsUtils;
import org.jclouds.ContextBuilder;
import org.jclouds.aws.domain.SessionCredentials;
import org.jclouds.aws.s3.AWSS3ProviderMetadata;
import org.jclouds.azure.storage.config.AuthType;
import org.jclouds.azure.storage.config.AzureStorageProperties;
import org.jclouds.azureblob.AzureBlobProviderMetadata;
import org.jclouds.blobstore.BlobStore;
import org.jclouds.blobstore.BlobStoreContext;
import org.jclouds.blobstore.TransientApiMetadata;
import org.jclouds.domain.Credentials;
import org.jclouds.domain.Location;
import org.jclouds.domain.LocationBuilder;
import org.jclouds.domain.LocationScope;
import org.jclouds.googlecloud.GoogleCredentialsFromJson;
import org.jclouds.googlecloudstorage.GoogleCloudStorageProviderMetadata;
import org.jclouds.oauth.v2.config.CredentialType;
import org.jclouds.oauth.v2.config.OAuthProperties;
import org.jclouds.providers.AnonymousProviderMetadata;
import org.jclouds.providers.ProviderMetadata;
import org.jclouds.s3.S3ApiMetadata;
import org.jclouds.s3.reference.S3Constants;

/**
 * Enumeration of the supported JCloud Blob Store Providers.
 * <p>
 * Each Enumeration is responsible for implementation of its own validation,
 * service authentication, and factory method for creating and instance of the
 * JClod BlobStore type.
 *
 * Additional enumerations can be added in the future support other JCloud Providers,
 * currently JClouds supports the following:
 *
 *   - providers=[aws-s3, azureblob, b2, google-cloud-storage, rackspace-cloudfiles-us, rackspace-cloudfiles-uk]
 *   - apis=[s3, sts, transient, atmos, openstack-swift, openstack-keystone, openstack-keystone-3,
 *           rackspace-cloudfiles, rackspace-cloudidentity, filesystem]
 *
 * Note: The driver name associated with each Enum MUST match one of the above vaules, as it is used to instantiate the
 * org.jclouds.ContextBuilder used to create the BlobStore.
 *</p>
 */
@Slf4j
public enum JCloudBlobStoreProvider implements Serializable, ConfigValidation, BlobStoreBuilder, CredentialBuilder  {

    AWS_S3("aws-s3", new AWSS3ProviderMetadata()) {
        @Override
        public void validate(TieredStorageConfiguration config) throws IllegalArgumentException {
            VALIDATION.validate(config);
        }

        @Override
        public BlobStore getBlobStore(TieredStorageConfiguration config) {
            return BLOB_STORE_BUILDER.getBlobStore(config);
        }

        @Override
        public void buildCredentials(TieredStorageConfiguration config) {
            AWS_CREDENTIAL_BUILDER.buildCredentials(config);
        }
    },

    GOOGLE_CLOUD_STORAGE("google-cloud-storage", new GoogleCloudStorageProviderMetadata()) {
        @Override
        public void validate(TieredStorageConfiguration config) throws IllegalArgumentException {
            VALIDATION.validate(config);
        }

        @Override
        public BlobStore getBlobStore(TieredStorageConfiguration config) {
            return BLOB_STORE_BUILDER.getBlobStore(config);
        }

        @Override
        public void buildCredentials(TieredStorageConfiguration config) {
            GCS_CREDENTIAL_BUILDER.buildCredentials(config, System.getenv());
        }
    },

    AZURE_BLOB("azureblob", new AzureBlobProviderMetadata()) {
        @Override
        public void validate(TieredStorageConfiguration config) throws IllegalArgumentException {
            VALIDATION.validate(config);
        }

        @Override
        public BlobStore getBlobStore(TieredStorageConfiguration config) {
            ContextBuilder contextBuilder = ContextBuilder.newBuilder(config.getProviderMetadata());
            ShadedJCloudsUtils.addStandardModules(contextBuilder);
            Properties overrides = config.getOverrides();

            Supplier<Credentials> providerCredentials = config.getProviderCredentials();
            if (providerCredentials instanceof AzureWorkloadIdentityCredentialSupplier) {
                // Azure AD (workload identity): jclouds sends the credential as a bearer token and asks the
                // supplier again for every request, so tokens refreshed by the supplier are picked up.
                AzureWorkloadIdentityCredentialSupplier workloadIdentity =
                        (AzureWorkloadIdentityCredentialSupplier) providerCredentials;
                overrides.setProperty(AzureStorageProperties.AUTH_TYPE, AuthType.AZURE_AD.toString());
                overrides.setProperty(AzureStorageProperties.ACCOUNT, workloadIdentity.getAccountName());
                overrides.setProperty(AzureStorageProperties.TENANT_ID, workloadIdentity.getTenantId());
                overrides.setProperty(OAuthProperties.CREDENTIAL_TYPE,
                        CredentialType.BEARER_TOKEN_CREDENTIALS.toString());
                return contextBuilder
                        .overrides(overrides)
                        .credentialsSupplier(workloadIdentity::get)
                        .buildView(BlobStoreContext.class)
                        .getBlobStore();
            }

            contextBuilder.overrides(overrides);
            if (providerCredentials != null) {
                Credentials credentials = providerCredentials.get();
                return contextBuilder
                        .credentials(credentials.identity, credentials.credential)
                        .buildView(BlobStoreContext.class)
                        .getBlobStore();
            } else {
                log.warn("The credentials is null. driver: {}, bucket: {}", config.getDriver(), config.getBucket());
                return contextBuilder
                        .buildView(BlobStoreContext.class)
                        .getBlobStore();
            }
        }

        @Override
        public void buildCredentials(TieredStorageConfiguration config) {
            AZURE_CREDENTIAL_BUILDER.buildCredentials(config, System.getenv());
        }
    },


    /**
     * Aliyun OSS is compatible with the S3 API.
     * https://www.alibabacloud.com/help/doc-detail/64919.htm
     */
    ALIYUN_OSS("aliyun-oss", new AnonymousProviderMetadata(new S3ApiMetadata(), "")) {
        @Override
        public void validate(TieredStorageConfiguration config) throws IllegalArgumentException {
            S3_VALIDATION.validate(config);
        }

        @Override
        public BlobStore getBlobStore(TieredStorageConfiguration config) {
            return S3_BLOB_STORE_BUILDER.getBlobStore(config);
        }

        @Override
        public void buildCredentials(TieredStorageConfiguration config) {
            S3_CREDENTIAL_BUILDER.buildCredentials(config);
        }
    },

    S3("S3", new AnonymousProviderMetadata(new S3ApiMetadata(), "")) {
        @Override
        public BlobStore getBlobStore(TieredStorageConfiguration config) {
            return S3_BLOB_STORE_BUILDER.getBlobStore(config);
        }

        @Override
        public void buildCredentials(TieredStorageConfiguration config) {
            S3_CREDENTIAL_BUILDER.buildCredentials(config);
        }

        @Override
        public void validate(TieredStorageConfiguration config) throws IllegalArgumentException {
            S3_VALIDATION.validate(config);
        }
    },

    TRANSIENT("transient", new AnonymousProviderMetadata(new TransientApiMetadata(), "")) {
        @Override
        public void validate(TieredStorageConfiguration config) throws IllegalArgumentException {
            if (Strings.isNullOrEmpty(config.getBucket())) {
                throw new IllegalArgumentException(
                    "Bucket cannot be empty for Local offload");
            }
        }

        @Override
        public BlobStore getBlobStore(TieredStorageConfiguration config) {

            ContextBuilder contextBuilder =  ContextBuilder.newBuilder("transient");
            ShadedJCloudsUtils.addStandardModules(contextBuilder);
            BlobStoreContext ctx = contextBuilder
                    .buildView(BlobStoreContext.class);

            BlobStore bs = ctx.getBlobStore();

            if (!bs.containerExists(config.getBucket())) {
                Location loc = new LocationBuilder()
                        .scope(LocationScope.HOST)
                        .id(UUID.randomUUID() + "")
                        .description("Transient " + config.getBucket())
                        .build();

                bs.createContainerInLocation(loc, config.getBucket());
            }
            System.out.println("Returning " + bs);
            return bs;
        }

        @Override
        public void buildCredentials(TieredStorageConfiguration config) {
            // No-op
        }
    };

    public static JCloudBlobStoreProvider getProvider(String driver) {
        if (StringUtils.isEmpty(driver)) {
            return null;
        }
        for (JCloudBlobStoreProvider provider : JCloudBlobStoreProvider.values()) {
            if (provider.driver.equalsIgnoreCase(driver)) {
                return provider;
            }
        }
        return null;
    }

    public static boolean driverSupported(String driverName) {
        for (JCloudBlobStoreProvider provider: JCloudBlobStoreProvider.values()) {
            if (provider.getDriver().equalsIgnoreCase(driverName)) {
                return true;
            }
        }
        return false;
    }

    private String driver;
    private ProviderMetadata providerMetadata;

    JCloudBlobStoreProvider(String s, ProviderMetadata providerMetadata) {
        this.driver = s;
        this.providerMetadata = providerMetadata;
    }

    public String getDriver() {
        return driver;
    }

    public ProviderMetadata getProviderMetadata() {
        return providerMetadata;
    }

    // Constants for reuse across AWS, GCS, and Azure, etc.
    static final ConfigValidation VALIDATION = (TieredStorageConfiguration config) -> {
        if (Strings.isNullOrEmpty(config.getRegion()) && Strings.isNullOrEmpty(config.getServiceEndpoint())) {
            throw new IllegalArgumentException(
                "Either Region or ServiceEndpoint must specified for " + config.getDriver() + " offload");
        }

        if (Strings.isNullOrEmpty(config.getBucket())) {
            throw new IllegalArgumentException(
                "Bucket cannot be empty for " + config.getDriver() + " offload");
        }

        if (config.getMaxBlockSizeInBytes() < (5 * 1024 * 1024)) {
            throw new IllegalArgumentException(
                "ManagedLedgerOffloadMaxBlockSizeInBytes cannot be less than 5MB for "
                + config.getDriver() + " offload");
        }
    };

    static final BlobStoreBuilder BLOB_STORE_BUILDER = (TieredStorageConfiguration config) -> {
        ContextBuilder contextBuilder = ContextBuilder.newBuilder(config.getProviderMetadata());
        ShadedJCloudsUtils.addStandardModules(contextBuilder);
        Properties overrides = config.getOverrides();
        if (config.getProviderCredentials() instanceof GcpMetadataServerCredentialSupplier) {
            // GKE workload identity: the supplier returns an OAuth access token, which jclouds must send as a
            // bearer token instead of signing a JWT with a service account private key.
            overrides.setProperty(OAuthProperties.CREDENTIAL_TYPE, CredentialType.BEARER_TOKEN_CREDENTIALS.toString());
        }
        contextBuilder.overrides(overrides);

        if (StringUtils.isNotEmpty(config.getServiceEndpoint())) {
            contextBuilder.endpoint(config.getServiceEndpoint());
        }

        if (config.getProviderCredentials() != null) {
                return contextBuilder
                        .credentialsSupplier(config.getCredentials()::get)
                        .buildView(BlobStoreContext.class)
                        .getBlobStore();
        } else {
            log.warn("The credentials is null. driver: {}, bucket: {}", config.getDriver(), config.getBucket());
            return contextBuilder
                    .buildView(BlobStoreContext.class)
                    .getBlobStore();
        }
    };

    /**
     * Builds credentials from the configuration and the process environment. The environment is a parameter so
     * that tests can supply it.
     */
    interface EnvironmentCredentialBuilder {
        void buildCredentials(TieredStorageConfiguration config, Map<String, String> env);
    }

    /**
     * Builds Google Cloud Storage credentials. A service account key file
     * (gcsManagedLedgerOffloadServiceAccountKeyFile) takes precedence, so existing deployments behave as before.
     * Without a key file, OAuth tokens come from the GCE/GKE metadata server, which serves the Google service
     * account bound through GKE workload identity.
     */
    static final EnvironmentCredentialBuilder GCS_CREDENTIAL_BUILDER = (config, env) -> {
        // getCredentials() is the plain getter (getProviderCredentials() builds on demand): non-null means the
        // credentials were already built or set, so there is nothing to do. This is the same guard the other
        // builders use; it says nothing about the key file.
        if (config.getCredentials() != null) {
            return;
        }
        String keyFile = config.getConfigProperty(GCS_ACCOUNT_KEY_FILE_FIELD);
        if (StringUtils.isBlank(keyFile)) {
            GcpMetadataServerCredentialSupplier metadataServer =
                    GcpMetadataServerCredentialSupplier.fromEnvironment(env);
            log.info("No {} configured, using GCP metadata server credentials (GKE workload identity) from {}",
                    GCS_ACCOUNT_KEY_FILE_FIELD, metadataServer.getTokenUri());
            config.setProviderCredentials(metadataServer);
            return;
        }
        try {
            String gcsKeyContent = Files.asCharSource(new File(keyFile), Charset.defaultCharset()).read();
            config.setProviderCredentials(() -> new GoogleCredentialsFromJson(gcsKeyContent).get());
        } catch (IOException ioe) {
            log.error("Cannot read GCS service account credentials file: {}", keyFile);
            throw new IllegalArgumentException(ioe);
        }
    };

    static final CredentialBuilder AWS_CREDENTIAL_BUILDER = (TieredStorageConfiguration config) -> {
        if (config.getCredentials() == null) {
            final AWSCredentialsProvider authChain;
            try {
                if (!Strings.isNullOrEmpty(config.getConfigProperty(S3_ID_FIELD))
                    && !Strings.isNullOrEmpty(config.getConfigProperty(S3_SECRET_FIELD))) {
                    AWSCredentials awsCredentials = new AWSCredentials() {
                        @Override
                        public String getAWSAccessKeyId() {
                            return config.getConfigProperty(S3_ID_FIELD);
                        }

                        @Override
                        public String getAWSSecretKey() {
                            return config.getConfigProperty(S3_SECRET_FIELD);
                        }
                    };
                    authChain = new AWSStaticCredentialsProvider(
                            new BasicAWSCredentials(
                                config.getConfigProperty(S3_ID_FIELD),
                                config.getConfigProperty(S3_SECRET_FIELD)));
                } else if (Strings.isNullOrEmpty(config.getConfigProperty(S3_ROLE_FIELD))) {
                    authChain = DefaultAWSCredentialsProviderChain.getInstance();
                } else {
                    authChain =
                            new STSAssumeRoleSessionCredentialsProvider.Builder(
                                    config.getConfigProperty(S3_ROLE_FIELD),
                                    config.getConfigProperty(S3_ROLE_SESSION_NAME_FIELD)
                            ).build();
                }

                // Important! Delay the building of actual credentials
                // until later to support tokens that may be refreshed
                // such as all session tokens
                config.setProviderCredentials(() -> {
                    AWSCredentials newCreds = authChain.getCredentials();
                    Credentials jcloudCred = null;

                    if (newCreds instanceof AWSSessionCredentials) {
                        // if we have session credentials, we need to send the session token
                        // this allows us to support EC2 metadata credentials
                        jcloudCred = SessionCredentials.builder()
                                .accessKeyId(newCreds.getAWSAccessKeyId())
                                .secretAccessKey(newCreds.getAWSSecretKey())
                                .sessionToken(((AWSSessionCredentials) newCreds).getSessionToken())
                                .build();
                    } else {
                        // in the event we hit this branch, we likely don't have expiring
                        // credentials, however, this still allows for the user to update
                        // profiles creds or some other mechanism
                        jcloudCred = new Credentials(
                                newCreds.getAWSAccessKeyId(), newCreds.getAWSSecretKey());
                    }
                    return jcloudCred;
                });
            } catch (Exception e) {
                // allowed, some mock s3 service do not need credential
                log.warn("Exception when get credentials for s3 ", e);
            }
        }
    };

    /**
     * Builds Azure Blob credentials from the environment. A storage account key (AZURE_STORAGE_ACCESS_KEY) takes
     * precedence, so existing deployments behave as before. Without a key, Azure workload identity is used when
     * the Azure Workload Identity webhook has injected its variables into the pod.
     */
    static final EnvironmentCredentialBuilder AZURE_CREDENTIAL_BUILDER = (config, env) -> {
        String accountName = env.get("AZURE_STORAGE_ACCOUNT");
        if (StringUtils.isEmpty(accountName)) {
            throw new IllegalArgumentException("Couldn't get the azure storage account.");
        }
        String accountKey = env.get("AZURE_STORAGE_ACCESS_KEY");
        if (StringUtils.isNotEmpty(accountKey)) {
            config.setProviderCredentials(() -> new Credentials(accountName, accountKey));
            return;
        }
        AzureWorkloadIdentityCredentialSupplier workloadIdentity =
                AzureWorkloadIdentityCredentialSupplier.fromEnvironment(accountName, env);
        if (workloadIdentity == null) {
            throw new IllegalArgumentException("Couldn't get the azure storage access key, and azure workload "
                    + "identity is not configured (AZURE_CLIENT_ID, AZURE_TENANT_ID and AZURE_FEDERATED_TOKEN_FILE "
                    + "must all be set).");
        }
        log.info("Using azure workload identity for storage account {}", accountName);
        config.setProviderCredentials(workloadIdentity);
    };

    static final BlobStoreBuilder S3_BLOB_STORE_BUILDER = (TieredStorageConfiguration config) -> {
        ContextBuilder contextBuilder = ContextBuilder.newBuilder(config.getProviderMetadata());
        ShadedJCloudsUtils.addStandardModules(contextBuilder);
        Properties overrides = config.getOverrides();
        if (ALIYUN_OSS.getDriver().equals(config.getDriver())) {
            // For security reasons, OSS supports only virtual hosted style access.
            overrides.setProperty(S3Constants.PROPERTY_S3_VIRTUAL_HOST_BUCKETS, "true");
        }
        contextBuilder.overrides(overrides);
        contextBuilder.endpoint(config.getServiceEndpoint());

        if (config.getProviderCredentials() != null) {
            return contextBuilder
                    .credentialsSupplier(config.getCredentials()::get)
                    .buildView(BlobStoreContext.class)
                    .getBlobStore();
        } else {
            log.warn("The credentials is null. driver: {}, bucket: {}", config.getDriver(), config.getBucket());
            return contextBuilder
                    .buildView(BlobStoreContext.class)
                    .getBlobStore();
        }
    };

    static final ConfigValidation S3_VALIDATION = (TieredStorageConfiguration config) -> {
        if (Strings.isNullOrEmpty(config.getServiceEndpoint())) {
            throw new IllegalArgumentException(
                    "ServiceEndpoint must specified for " + config.getDriver() + " offload");
        }

        if (Strings.isNullOrEmpty(config.getBucket())) {
            throw new IllegalArgumentException(
                    "Bucket cannot be empty for " + config.getDriver() + " offload");
        }

        if (config.getMaxBlockSizeInBytes() < (5 * 1024 * 1024)) {
            throw new IllegalArgumentException(
                    "ManagedLedgerOffloadMaxBlockSizeInBytes cannot be less than 5MB for "
                            + config.getDriver() + " offload");
        }
    };

    static final CredentialBuilder S3_CREDENTIAL_BUILDER = (TieredStorageConfiguration config) -> {
        if (config.getCredentials() != null) {
            return;
        }
        // Credentials provided in the tiered storage configuration take
        // precedence over the environment variables. Offload policies carry
        // credentials under the s3-prefixed keys for every S3-compatible
        // driver (see OffloadPoliciesImpl), so those are the keys accepted.
        String configId = config.getConfigProperty(S3_ID_FIELD);
        String configSecret = config.getConfigProperty(S3_SECRET_FIELD);
        if (StringUtils.isNotBlank(configId) || StringUtils.isNotBlank(configSecret)) {
            if (StringUtils.isBlank(configId) || StringUtils.isBlank(configSecret)) {
                throw new IllegalArgumentException(
                        "Both " + S3_ID_FIELD + " and " + S3_SECRET_FIELD
                                + " must be set when providing offload credentials in the configuration");
            }
            Credentials credentials = new Credentials(configId, configSecret);
            config.setProviderCredentials(() -> credentials);
            return;
        }
        String accountName = System.getenv().getOrDefault("ACCESS_KEY_ID", "");
        // For forward compatibility
        if (StringUtils.isEmpty(accountName.trim())) {
            accountName = System.getenv().getOrDefault("ALIYUN_OSS_ACCESS_KEY_ID", "");
        }
        if (StringUtils.isEmpty(accountName.trim())) {
            throw new IllegalArgumentException("Couldn't get the access key id.");
        }
        String accountKey = System.getenv().getOrDefault("ACCESS_KEY_SECRET", "");
        if (StringUtils.isEmpty(accountKey.trim())) {
            accountKey = System.getenv().getOrDefault("ALIYUN_OSS_ACCESS_KEY_SECRET", "");
        }
        if (StringUtils.isEmpty(accountKey.trim())) {
            throw new IllegalArgumentException("Couldn't get the access key secret.");
        }
        Credentials credentials = new Credentials(
                accountName, accountKey);
        config.setProviderCredentials(() -> credentials);
    };

}
