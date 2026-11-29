package io.floci.oci.services.streaming;

import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.testing.TestCompartments;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.SaslAuthenticationException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@code signature-verification=strict}: a stream pool's Kafka endpoint takes SASL/PLAIN with the
 * username {@code <tenancyName>/<username>/<streamPoolId>} and an Identity auth token, as OCI documents
 * (Streaming/Tasks/kafkacompatibility_topic-Configuration.htm), through a real kafka-clients producer
 * and consumer against a real Redpanda broker. Skipped when Docker is not available. The last test
 * deletes the pool, so nothing is left running.
 */
@QuarkusTest
@TestProfile(StreamingKafkaSaslDockerTest.StrictRealStreamingProfile.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class StreamingKafkaSaslDockerTest {

    private static final Duration READY_TIMEOUT = Duration.ofSeconds(180);

    @Inject
    StreamPoolKafkaManager kafka;

    @Inject
    EmulatorConfig config;

    private String poolId;
    private String streamId;
    private String streamName;
    private String bootstrapServers;
    private String userId;
    private String userName;
    private String tokenId;
    private String token;
    private String saslUsername;

    @BeforeAll
    void requireDocker() {
        boolean dockerAvailable = false;
        try {
            Process ping = new ProcessBuilder("docker", "info").redirectErrorStream(true).start();
            dockerAvailable = ping.waitFor(5, TimeUnit.SECONDS) && ping.exitValue() == 0;
        } catch (Exception expected) {
            // No docker CLI or engine: dockerAvailable stays false and the class is skipped.
        }
        assumeTrue(dockerAvailable, "Docker engine not responding, skipping the real Redpanda SASL test");
    }

    @Test
    @Order(1)
    void aPoolAndStreamBecomeActiveBehindTheSaslFront() throws InterruptedException {
        String compartment = TestCompartments.create("streamingsasldockercompartment");
        poolId = given().contentType("application/json")
                .body(Map.of("name", "sasl-pool", "compartmentId", compartment))
            .when().post("/20180418/streampools")
            .then().statusCode(200).extract().path("id");
        awaitState("/20180418/streampools/" + poolId, "ACTIVE");
        bootstrapServers = given().when().get("/20180418/streampools/" + poolId)
            .then().statusCode(200)
                .body("kafkaSettings.bootstrapServers", startsWith("localhost:"))
                .extract().path("kafkaSettings.bootstrapServers");

        streamName = "sasl-stream-" + System.nanoTime();
        streamId = given().contentType("application/json")
                .body(Map.of("name", streamName, "partitions", 1, "streamPoolId", poolId))
            .when().post("/20180418/streams")
            .then().statusCode(200).extract().path("id");
        awaitState("/20180418/streams/" + streamId, "ACTIVE");

        String tenancyId = config.defaultTenancyId();
        String tenancyName = given().when().get("/20160918/tenancies/" + tenancyId)
            .then().statusCode(200).extract().path("name");
        userName = "kafka-" + System.nanoTime();
        userId = given().contentType("application/json")
                .body(Map.of("compartmentId", tenancyId, "name", userName, "description", "kafka"))
            .when().post("/20160918/users")
            .then().statusCode(200).extract().path("id");
        Response created = given().contentType("application/json").body(Map.of("description", "kafka"))
            .when().post("/20160918/users/{userId}/authTokens", userId)
            .then().statusCode(200).extract().response();
        tokenId = created.path("id");
        token = created.path("token");
        saslUsername = tenancyName + "/" + userName + "/" + poolId;
    }

    @Test
    @Order(2)
    void aValidAuthTokenProducesAndConsumes() throws Exception {
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(producerProperties(saslUsername, token))) {
            RecordMetadata sent = producer.send(new ProducerRecord<>(streamName, "k1", "hello"))
                    .get(60, TimeUnit.SECONDS);
            assertEquals(0, sent.offset());
        }
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(consumerProperties(saslUsername, token))) {
            assertEquals(List.of("hello"), consume(consumer, 1));
        }
    }

    @Test
    @Order(3)
    void theDomainFormOfTheUsernameWorksToo() {
        String withDomain = saslUsername.replaceFirst("/", "/Default/");
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(consumerProperties(withDomain, token))) {
            assertTrue(consumer.listTopics(Duration.ofSeconds(60)).containsKey(streamName));
        }
    }

    @Test
    @Order(4)
    void aWrongTokenIsRefused() {
        try (KafkaConsumer<String, String> consumer =
                     new KafkaConsumer<>(consumerProperties(saslUsername, token + "x"))) {
            SaslAuthenticationException refused = assertThrows(SaslAuthenticationException.class,
                    () -> consumer.listTopics(Duration.ofSeconds(60)));
            assertTrue(refused.getMessage().contains(KafkaSaslFront.AUTHENTICATION_FAILED), refused.getMessage());
        }
    }

    @Test
    @Order(5)
    void anotherPoolsOcidIsRefused() {
        String otherPool = saslUsername.substring(0, saslUsername.lastIndexOf('/') + 1)
                + "ocid1.streampool.oc1.us-ashburn-1.notthispool";
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(consumerProperties(otherPool, token))) {
            assertThrows(SaslAuthenticationException.class, () -> consumer.listTopics(Duration.ofSeconds(60)));
        }
    }

    @Test
    @Order(6)
    void aDeletedTokenStopsWorking() {
        given().when().delete("/20160918/users/{userId}/authTokens/{authTokenId}", userId, tokenId)
            .then().statusCode(204);
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(consumerProperties(saslUsername, token))) {
            assertThrows(SaslAuthenticationException.class, () -> consumer.listTopics(Duration.ofSeconds(60)));
        }
    }

    @Test
    @Order(7)
    void deletingThePoolRemovesTheBroker() throws Exception {
        given().when().delete("/20180418/streams/" + streamId).then().statusCode(202);
        Instant streamDeadline = Instant.now().plus(READY_TIMEOUT);
        int status = 200;
        while (status != 404 && Instant.now().isBefore(streamDeadline)) {
            status = given().when().get("/20180418/streams/" + streamId).then().extract().statusCode();
            if (status != 404) {
                Thread.sleep(500);
            }
        }
        assertEquals(404, status, "the stream is gone once its topic is deleted");
        given().when().delete("/20180418/streampools/" + poolId).then().statusCode(202);

        Instant deadline = Instant.now().plusSeconds(60);
        boolean gone = false;
        while (!gone && Instant.now().isBefore(deadline)) {
            Process inspect = new ProcessBuilder("docker", "inspect", kafka.containerName(poolId))
                    .redirectErrorStream(true).start();
            gone = inspect.waitFor(10, TimeUnit.SECONDS) && inspect.exitValue() != 0;
            if (!gone) {
                Thread.sleep(500);
            }
        }
        assertTrue(gone, "the broker container is removed");
    }

    private Properties producerProperties(String username, String password) {
        Properties properties = saslProperties(username, password);
        properties.put("key.serializer", StringSerializer.class.getName());
        properties.put("value.serializer", StringSerializer.class.getName());
        properties.put("max.block.ms", "60000");
        return properties;
    }

    private Properties consumerProperties(String username, String password) {
        Properties properties = saslProperties(username, password);
        properties.put("key.deserializer", StringDeserializer.class.getName());
        properties.put("value.deserializer", StringDeserializer.class.getName());
        properties.put("enable.auto.commit", "false");
        return properties;
    }

    /** The settings OCI documents for the Java client, with SASL_PLAINTEXT for SASL_SSL. */
    private Properties saslProperties(String username, String password) {
        Properties properties = new Properties();
        properties.put("bootstrap.servers", bootstrapServers);
        properties.put("security.protocol", "SASL_PLAINTEXT");
        properties.put("sasl.mechanism", "PLAIN");
        properties.put("sasl.jaas.config", "org.apache.kafka.common.security.plain.PlainLoginModule required"
                + " username=\"" + username + "\" password=\"" + password + "\";");
        return properties;
    }

    private List<String> consume(KafkaConsumer<String, String> consumer, int count) {
        TopicPartition partition = new TopicPartition(streamName, 0);
        consumer.assign(List.of(partition));
        consumer.seekToBeginning(List.of(partition));
        List<String> values = new ArrayList<>();
        Instant deadline = Instant.now().plusSeconds(60);
        while (values.size() < count && Instant.now().isBefore(deadline)) {
            ConsumerRecords<String, String> records = consumer.poll(Duration.ofSeconds(1));
            for (ConsumerRecord<String, String> record : records) {
                values.add(record.value());
            }
        }
        return values;
    }

    private static void awaitState(String path, String expected) throws InterruptedException {
        Instant deadline = Instant.now().plus(READY_TIMEOUT);
        String state = null;
        while (Instant.now().isBefore(deadline)) {
            state = given().when().get(path).then().statusCode(200).extract().path("lifecycleState");
            if (expected.equals(state)) {
                return;
            }
            assertTrue(!"FAILED".equals(state), path + " FAILED: "
                    + given().when().get(path).then().extract().path("lifecycleStateDetails"));
            Thread.sleep(500);
        }
        assertEquals(expected, state, path + " did not reach " + expected);
    }

    public static class StrictRealStreamingProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci-oci.services.streaming.mock", "false",
                    "floci-oci.auth.signature-verification", "strict");
        }
    }
}
