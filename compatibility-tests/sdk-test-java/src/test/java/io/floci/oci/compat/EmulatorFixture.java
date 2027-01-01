package io.floci.oci.compat;

import com.oracle.bmc.Region;
import com.oracle.bmc.apigateway.DeploymentClient;
import com.oracle.bmc.apigateway.GatewayClient;
import com.oracle.bmc.auth.SimpleAuthenticationDetailsProvider;
import com.oracle.bmc.containerengine.ContainerEngineClient;
import com.oracle.bmc.containerinstances.ContainerInstanceClient;
import com.oracle.bmc.core.ComputeClient;
import com.oracle.bmc.core.VirtualNetworkClient;
import com.oracle.bmc.database.DatabaseClient;
import com.oracle.bmc.functions.FunctionsManagementClient;
import com.oracle.bmc.functions.WorkRequestManagementClient;
import com.oracle.bmc.governancerulescontrolplane.GovernanceRuleClient;
import com.oracle.bmc.identity.IdentityClient;
import com.oracle.bmc.integration.IntegrationInstanceClient;
import com.oracle.bmc.keymanagement.KmsCryptoClient;
import com.oracle.bmc.keymanagement.KmsManagementClient;
import com.oracle.bmc.keymanagement.KmsVaultClient;
import com.oracle.bmc.loadbalancer.LoadBalancerClient;
import com.oracle.bmc.logging.LoggingManagementClient;
import com.oracle.bmc.loggingingestion.LoggingClient;
import com.oracle.bmc.loggingsearch.LogSearchClient;
import com.oracle.bmc.monitoring.MonitoringClient;
import com.oracle.bmc.mysql.DbSystemClient;
import com.oracle.bmc.mysql.MysqlaasClient;
import com.oracle.bmc.mysql.WorkRequestsClient;
import com.oracle.bmc.nosql.NosqlClient;
import com.oracle.bmc.objectstorage.ObjectStorageClient;
import com.oracle.bmc.ons.NotificationControlPlaneClient;
import com.oracle.bmc.ons.NotificationDataPlaneClient;
import com.oracle.bmc.psql.PostgresqlClient;
import com.oracle.bmc.queue.QueueAdminClient;
import com.oracle.bmc.queue.QueueClient;
import com.oracle.bmc.recovery.DatabaseRecoveryClient;
import com.oracle.bmc.redis.RedisClusterClient;
import com.oracle.bmc.secrets.SecretsClient;
import com.oracle.bmc.streaming.StreamAdminClient;
import com.oracle.bmc.streaming.StreamClient;
import com.oracle.bmc.tenantmanagercontrolplane.DomainClient;
import com.oracle.bmc.tenantmanagercontrolplane.DomainGovernanceClient;
import com.oracle.bmc.tenantmanagercontrolplane.LinkClient;
import com.oracle.bmc.tenantmanagercontrolplane.OrganizationClient;
import com.oracle.bmc.tenantmanagercontrolplane.RecipientInvitationClient;
import com.oracle.bmc.tenantmanagercontrolplane.SenderInvitationClient;
import com.oracle.bmc.tenantmanagercontrolplane.SubscriptionClient;
import com.oracle.bmc.tenantmanagercontrolplane.WorkRequestClient;
import com.oracle.bmc.vault.VaultsClient;
import oracle.nosql.driver.NoSQLHandle;
import oracle.nosql.driver.NoSQLHandleConfig;
import oracle.nosql.driver.NoSQLHandleFactory;
import oracle.nosql.driver.iam.SignatureProvider;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;

/**
 * Shared client factory for the compat suite. By default it builds a SimpleAuthenticationDetailsProvider
 * from a locally generated RSA key and a placeholder fingerprint: the emulator's default
 * {@code signature-verification=off} parses the signature but never verifies it, so any key works.
 *
 * <p>The strict leg ({@code make compat-docker-strict}) sets {@code FLOCI_OCI_KEY_FILE} to a PKCS#8 PEM
 * private key and {@code FLOCI_OCI_KEY_FINGERPRINT} to its fingerprint. The emulator lists the public
 * half in {@code trusted-public-keys}, so every client signs with that key and verifies in
 * {@code strict} mode, whatever tenancy it names.
 */
public final class EmulatorFixture {

    public static final String ENDPOINT =
            System.getenv().getOrDefault("FLOCI_OCI_ENDPOINT", "http://localhost:4599");
    public static final String TENANCY = System.getenv().getOrDefault("FLOCI_OCI_TENANCY",
            "ocid1.tenancy.oc1..flocilocaltenancy0000000000000000000000000000000000000000");
    public static final String NAMESPACE =
            System.getenv().getOrDefault("FLOCI_OCI_NAMESPACE", "floci-local");
    public static final String USER =
            "ocid1.user.oc1..compattestuser000000000000000000000000000000000000000000000";
    /** The suite's private key file in the strict leg, or null when the emulator verifies nothing. */
    public static final String KEY_FILE = System.getenv("FLOCI_OCI_KEY_FILE");
    public static final String FINGERPRINT = KEY_FILE == null
            ? "aa:bb:cc:dd:ee:ff:00:11:22:33:44:55:66:77:88:99"
            : System.getenv("FLOCI_OCI_KEY_FINGERPRINT");

    private static final SimpleAuthenticationDetailsProvider AUTH = buildAuth(TENANCY);

    private EmulatorFixture() {
    }

    public static IdentityClient identity() {
        IdentityClient client = IdentityClient.builder()
                .region(Region.US_ASHBURN_1)
                .build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    /** An Identity client signing as {@code tenancyId}, e.g. a child tenancy. */
    public static IdentityClient identityAs(String tenancyId) {
        IdentityClient client = IdentityClient.builder()
                .region(Region.US_ASHBURN_1)
                .build(buildAuth(tenancyId));
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static OrganizationClient organization() {
        OrganizationClient client = OrganizationClient.builder()
                .region(Region.US_ASHBURN_1).build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static LinkClient link() {
        LinkClient client = LinkClient.builder()
                .region(Region.US_ASHBURN_1).build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static SubscriptionClient subscriptionsAs(String tenancyId) {
        SubscriptionClient client = SubscriptionClient.builder()
                .region(Region.US_ASHBURN_1).build(buildAuth(tenancyId));
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static DomainClient domainsAs(String tenancyId) {
        DomainClient client = DomainClient.builder()
                .region(Region.US_ASHBURN_1).build(buildAuth(tenancyId));
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static DomainGovernanceClient domainGovernancesAs(String tenancyId) {
        DomainGovernanceClient client = DomainGovernanceClient.builder()
                .region(Region.US_ASHBURN_1).build(buildAuth(tenancyId));
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static SenderInvitationClient senderInvitationsAs(String tenancyId) {
        SenderInvitationClient client = SenderInvitationClient.builder()
                .region(Region.US_ASHBURN_1).build(buildAuth(tenancyId));
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static RecipientInvitationClient recipientInvitationsAs(String tenancyId) {
        RecipientInvitationClient client = RecipientInvitationClient.builder()
                .region(Region.US_ASHBURN_1).build(buildAuth(tenancyId));
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static GovernanceRuleClient governanceRulesAs(String tenancyId) {
        GovernanceRuleClient client = GovernanceRuleClient.builder()
                .region(Region.US_ASHBURN_1).build(buildAuth(tenancyId));
        client.setEndpoint(ENDPOINT);
        return client;
    }

    // Qualified: tenantmanagercontrolplane.WorkRequestClient (imported) has the same simple name.
    public static com.oracle.bmc.governancerulescontrolplane.WorkRequestClient governanceWorkRequestsAs(
            String tenancyId) {
        com.oracle.bmc.governancerulescontrolplane.WorkRequestClient client =
                com.oracle.bmc.governancerulescontrolplane.WorkRequestClient.builder()
                        .region(Region.US_ASHBURN_1).build(buildAuth(tenancyId));
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static WorkRequestClient organizationsWorkRequests() {
        WorkRequestClient client = WorkRequestClient.builder()
                .region(Region.US_ASHBURN_1).build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static LoggingManagementClient loggingManagement() {
        LoggingManagementClient client = LoggingManagementClient.builder()
                .region(Region.US_ASHBURN_1).build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static LoggingClient loggingIngestion() {
        LoggingClient client = LoggingClient.builder()
                .region(Region.US_ASHBURN_1).build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static LogSearchClient logSearch() {
        LogSearchClient client = LogSearchClient.builder()
                .region(Region.US_ASHBURN_1).build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static NosqlClient nosql() {
        NosqlClient client = NosqlClient.builder()
                .region(Region.US_ASHBURN_1).build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    /** An Oracle NoSQL driver handle on the native protocol, signing requests like the cloud service expects. */
    public static NoSQLHandle nosqlDriver() {
        try {
            NoSQLHandleConfig config = new NoSQLHandleConfig(ENDPOINT);
            config.setAuthorizationProvider(new SignatureProvider(TENANCY, USER, FINGERPRINT,
                    privateKeyPem(), null));
            config.setRequestTimeout(30_000);
            return NoSQLHandleFactory.createNoSQLHandle(config);
        } catch (NoSuchAlgorithmException | IOException e) {
            throw new IllegalStateException("Failed to load the test key", e);
        }
    }

    public static MonitoringClient monitoring() {
        MonitoringClient client = MonitoringClient.builder()
                .region(Region.US_ASHBURN_1).build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static NotificationControlPlaneClient notificationControlPlane() {
        NotificationControlPlaneClient client = NotificationControlPlaneClient.builder()
                .region(Region.US_ASHBURN_1).build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static NotificationDataPlaneClient notificationDataPlane() {
        NotificationDataPlaneClient client = NotificationDataPlaneClient.builder()
                .region(Region.US_ASHBURN_1).build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static QueueAdminClient queueAdmin() {
        QueueAdminClient client = QueueAdminClient.builder()
                .region(Region.US_ASHBURN_1).build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static QueueClient queueData() {
        QueueClient client = QueueClient.builder()
                .region(Region.US_ASHBURN_1).build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static KmsVaultClient kmsVault() {
        KmsVaultClient client = KmsVaultClient.builder()
                .region(Region.US_ASHBURN_1).build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static LoadBalancerClient loadBalancer() {
        LoadBalancerClient client = LoadBalancerClient.builder()
                .region(Region.US_ASHBURN_1).build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static DatabaseRecoveryClient recovery() {
        DatabaseRecoveryClient client = DatabaseRecoveryClient.builder()
                .region(Region.US_ASHBURN_1).build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static IntegrationInstanceClient integration() {
        IntegrationInstanceClient client = IntegrationInstanceClient.builder()
                .region(Region.US_ASHBURN_1).build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static DbSystemClient mysqlDbSystems() {
        DbSystemClient client = DbSystemClient.builder()
                .region(Region.US_ASHBURN_1).build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static MysqlaasClient mysqlCatalog() {
        MysqlaasClient client = MysqlaasClient.builder()
                .region(Region.US_ASHBURN_1).build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static RedisClusterClient redisClusters() {
        RedisClusterClient client = RedisClusterClient.builder()
                .region(Region.US_ASHBURN_1).build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static DatabaseClient database() {
        DatabaseClient client = DatabaseClient.builder()
                .region(Region.US_ASHBURN_1).build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    /**
     * The core work-request client (oci-java-sdk-workrequests), which Database work requests are
     * polled on. Qualified because tenantmanagercontrolplane.WorkRequestClient is the imported one.
     */
    public static com.oracle.bmc.workrequests.WorkRequestClient coreWorkRequests() {
        com.oracle.bmc.workrequests.WorkRequestClient client = com.oracle.bmc.workrequests.WorkRequestClient.builder()
                .region(Region.US_ASHBURN_1).build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static WorkRequestsClient mysqlWorkRequests() {
        WorkRequestsClient client = WorkRequestsClient.builder()
                .region(Region.US_ASHBURN_1).build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static PostgresqlClient postgresql() {
        PostgresqlClient client = PostgresqlClient.builder()
                .region(Region.US_ASHBURN_1).build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static ContainerInstanceClient containerInstances() {
        ContainerInstanceClient client = ContainerInstanceClient.builder()
                .region(Region.US_ASHBURN_1).build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static GatewayClient apiGateways() {
        GatewayClient client = GatewayClient.builder()
                .region(Region.US_ASHBURN_1).build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static DeploymentClient apiDeployments() {
        DeploymentClient client = DeploymentClient.builder()
                .region(Region.US_ASHBURN_1).build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    // Qualified: com.oracle.bmc.mysql.WorkRequestsClient is imported for mysqlWorkRequests().
    public static com.oracle.bmc.apigateway.WorkRequestsClient apiGatewayWorkRequests() {
        com.oracle.bmc.apigateway.WorkRequestsClient client = com.oracle.bmc.apigateway.WorkRequestsClient.builder()
                .region(Region.US_ASHBURN_1).build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static ComputeClient compute() {
        ComputeClient client = ComputeClient.builder()
                .region(Region.US_ASHBURN_1).build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static VirtualNetworkClient virtualNetwork() {
        VirtualNetworkClient client = VirtualNetworkClient.builder()
                .region(Region.US_ASHBURN_1).build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static ContainerEngineClient containerEngine() {
        ContainerEngineClient client = ContainerEngineClient.builder()
                .region(Region.US_ASHBURN_1).build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static KmsManagementClient kmsManagement(String endpoint) {
        return KmsManagementClient.builder()
                .endpoint(endpoint).build(AUTH);
    }

    public static KmsCryptoClient kmsCrypto(String endpoint) {
        return KmsCryptoClient.builder()
                .endpoint(endpoint).build(AUTH);
    }

    public static VaultsClient vaults() {
        VaultsClient client = VaultsClient.builder()
                .region(Region.US_ASHBURN_1).build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static SecretsClient secrets() {
        SecretsClient client = SecretsClient.builder()
                .region(Region.US_ASHBURN_1).build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static StreamAdminClient streamAdmin() {
        StreamAdminClient client = StreamAdminClient.builder()
                .region(Region.US_ASHBURN_1).build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static StreamClient streamData(String endpoint) {
        return StreamClient.builder().endpoint(endpoint).build(AUTH);
    }

    public static FunctionsManagementClient functionsManagement() {
        FunctionsManagementClient client = FunctionsManagementClient.builder()
                .region(Region.US_ASHBURN_1).build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static WorkRequestManagementClient functionsWorkRequests() {
        WorkRequestManagementClient client = WorkRequestManagementClient.builder()
                .region(Region.US_ASHBURN_1).build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    public static ObjectStorageClient objectStorage() {
        ObjectStorageClient client = ObjectStorageClient.builder()
                .region(Region.US_ASHBURN_1)
                .build(AUTH);
        client.setEndpoint(ENDPOINT);
        return client;
    }

    private static SimpleAuthenticationDetailsProvider buildAuth(String tenancyId) {
        try {
            return authFor(tenancyId, USER, FINGERPRINT, privateKeyPem());
        } catch (Exception e) {
            throw new IllegalStateException("Failed to load the test key", e);
        }
    }

    /** A provider signing as {@code userId} with {@code privateKeyPem} under {@code fingerprint}. */
    public static SimpleAuthenticationDetailsProvider authFor(String tenancyId, String userId, String fingerprint,
                                                              String privateKeyPem) {
        return SimpleAuthenticationDetailsProvider.builder()
                .tenantId(tenancyId)
                .userId(userId)
                .fingerprint(fingerprint)
                .privateKeySupplier(() -> new ByteArrayInputStream(privateKeyPem.getBytes(StandardCharsets.US_ASCII)))
                .region(Region.US_ASHBURN_1)
                .build();
    }

    /** The strict leg's key, or a fresh one the emulator never checks. */
    private static String privateKeyPem() throws IOException, NoSuchAlgorithmException {
        if (KEY_FILE != null) {
            return Files.readString(Path.of(KEY_FILE), StandardCharsets.US_ASCII);
        }
        return toPem(newKeyPair());
    }

    public static KeyPair newKeyPair() throws NoSuchAlgorithmException {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    public static String toPem(KeyPair pair) {
        StringWriter writer = new StringWriter();
        writer.write("-----BEGIN PRIVATE KEY-----\n");
        String base64 = Base64.getMimeEncoder(64, "\n".getBytes())
                .encodeToString(pair.getPrivate().getEncoded());
        writer.write(base64);
        writer.write("\n-----END PRIVATE KEY-----\n");
        return writer.toString();
    }
}
