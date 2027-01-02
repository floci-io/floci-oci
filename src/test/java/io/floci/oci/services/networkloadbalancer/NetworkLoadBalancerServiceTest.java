package io.floci.oci.services.networkloadbalancer;

import io.floci.oci.services.networkloadbalancer.model.StoredNetworkLoadBalancer;
import io.floci.oci.services.networkloadbalancer.model.StoredNlbBackend;
import io.floci.oci.services.networkloadbalancer.model.StoredNlbHealthChecker;
import io.floci.oci.services.networkloadbalancer.model.StoredNlbListener;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static io.floci.oci.services.networkloadbalancer.NetworkLoadBalancerFixture.COMPARTMENT;
import static io.floci.oci.services.networkloadbalancer.NetworkLoadBalancerFixture.assertRefused;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NetworkLoadBalancerServiceTest {

    private static final String INSTANCE = "ocid1.instance.oc1.iad.web";

    private NetworkLoadBalancerFixture nlbs;
    private NetworkLoadBalancerService service;
    private String id;

    @BeforeEach
    void setUp() {
        nlbs = NetworkLoadBalancerFixture.mocked();
        service = nlbs.service;
        nlbs.targets.put(INSTANCE, "127.0.0.1");
        id = nlbs.create(Map.of());
    }

    private StoredNetworkLoadBalancer stored() {
        return service.get(id);
    }

    @Test
    void aNetworkLoadBalancerIsPrivateByDefaultAndReportsItsAddresses() {
        assertEquals(List.of(Map.of("ipAddress", "127.0.0.1", "isPublic", false, "ipVersion", "IPV4")),
                stored().toWire().get("ipAddresses"));

        id = nlbs.create(Map.of("isPrivate", false, "nlbIpVersion", "IPV4_AND_IPV6"));

        assertEquals(List.of(Map.of("ipAddress", "127.0.0.1", "isPublic", true, "ipVersion", "IPV4"),
                Map.of("ipAddress", "::1", "isPublic", true, "ipVersion", "IPV6")), stored().toWire().get("ipAddresses"));
    }

    @Test
    void fixedAddressesAreNotEmulated() {
        for (Map.Entry<String, Object> field : Map.<String, Object>of("reservedIps", List.of(Map.of("id", "x")),
                "assignedPrivateIpv4", "10.0.0.9", "assignedIpv6", "::2", "subnetIpv6Cidr", "::/64").entrySet()) {
            assertRefused(501, "MethodNotImplemented",
                    () -> nlbs.create(Map.of(field.getKey(), field.getValue())));
        }
        assertRefused(501, "MethodNotImplemented",
                () -> service.update(id, Map.of("reservedIpv6Id", "ocid1.ipv6.oc1.iad.x"), null));
        nlbs.create(Map.of("reservedIps", List.of(), "assignedIpv6", ""));
    }

    @Test
    void anUpdateChangesOnlyWhatItNames() {
        service.update(id, Map.of("freeformTags", Map.of("a", "b")), null);
        nlbs.clock.advance(Duration.ofMinutes(1));
        String etag = stored().getEtag();

        service.update(id, Map.of("displayName", "renamed"), etag);

        assertEquals("renamed", stored().getDisplayName());
        assertEquals(Map.of("a", "b"), stored().getFreeformTags());
        assertNotEquals(stored().getTimeCreated(), stored().getTimeUpdated());
        assertNotEquals(etag, stored().getEtag());
        assertRefused(412, "NoEtagMatch", () -> service.update(id, Map.of("displayName", "x"), etag));
    }

    @Test
    void aBackendSetGetsTheDefaultsOfTheModel() {
        nlbs.addBackendSet(id, "set", Map.of());

        assertEquals(Map.of("name", "set", "policy", "FIVE_TUPLE", "isPreserveSource", true, "isFailOpen", false,
                "isInstantFailoverEnabled", false, "isInstantFailoverTcpResetEnabled", true,
                "areOperationallyActiveBackendsPreferred", false, "ipVersion", "IPV4", "backends", List.of(),
                "healthChecker", Map.of("protocol", "TCP", "port", 0, "retries", 3, "timeoutInMillis", 3000,
                        "intervalInMillis", 10000)), service.backendSet(id, "set").toWire());
    }

    @Test
    void updatingABackendSetKeepsItsBackendsUnlessItNamesThem() {
        nlbs.addBackendSet(id, "set", Map.of());
        nlbs.addBackend(id, "set", "a", 80, Map.of("weight", 7));

        service.updateBackendSet(id, "set", Map.of("policy", "TWO_TUPLE", "isPreserveSource", false), null);
        assertEquals(7, service.backendSet(id, "set").backends().get("a").weight());
        assertEquals("TWO_TUPLE", service.backendSet(id, "set").policy());

        service.updateBackendSet(id, "set", Map.of("backends", List.of(Map.of("ipAddress", "10.0.0.4", "port", 81))),
                null);
        assertEquals(List.of("10.0.0.4:81"), List.copyOf(service.backendSet(id, "set").backends().keySet()));
        assertEquals("TWO_TUPLE", service.backendSet(id, "set").policy());
        assertFalse(service.backendSet(id, "set").preserveSource());
    }

    @Test
    void backendsAreNamedAfterTheirAddressOrTarget() {
        nlbs.addBackendSet(id, "set", Map.of());
        service.createBackend(id, "set", Map.of("ipAddress", "10.0.0.3", "port", 8080), null);
        service.createBackend(id, "set", Map.of("targetId", INSTANCE, "port", 8080), null);
        service.createBackend(id, "set", Map.of("name", "mine", "targetId", INSTANCE, "port", 8080), null);

        assertEquals(List.of("10.0.0.3:8080", INSTANCE + ":8080", "mine"),
                List.copyOf(service.backendSet(id, "set").backends().keySet()));
        assertRefused(409, "Conflict",
                () -> service.createBackend(id, "set", Map.of("ipAddress", "10.0.0.3", "port", 8080), null));
        assertRefused(400, "RelatedResourceNotAuthorizedOrNotFound", () -> service.createBackend(id, "set",
                Map.of("targetId", "ocid1.instance.oc1.iad.missing", "port", 8080), null));
        assertRefused(400, "MissingParameter", () -> service.createBackend(id, "set", Map.of("port", 8080), null));
    }

    @Test
    void aBackendSetUpdateChecksATargetThatChanges() {
        nlbs.addBackendSet(id, "set", Map.of());
        service.createBackend(id, "set", Map.of("name", "web", "targetId", INSTANCE, "port", 8080), null);
        nlbs.targets.remove(INSTANCE);

        assertRefused(400, "RelatedResourceNotAuthorizedOrNotFound", () -> service.updateBackendSet(id, "set",
                Map.of("backends", List.of(Map.of("name", "web", "targetId", "ocid1.instance.oc1.iad.missing",
                        "port", 8080))), null));
        assertEquals(INSTANCE, service.backendSet(id, "set").backends().get("web").targetId());
        service.updateBackendSet(id, "set", Map.of("backends", List.of(Map.of("name", "web", "targetId", INSTANCE,
                "port", 9090))), null);
        assertEquals(9090, service.backendSet(id, "set").backends().get("web").port());
    }

    @Test
    void updatingABackendKeepsWhereItIs() {
        nlbs.addBackendSet(id, "set", Map.of());
        nlbs.addBackend(id, "set", "a", 80, Map.of("isDrain", true));

        service.updateBackend(id, "set", "a", Map.of("weight", 100, "port", 99), null);

        assertEquals(new StoredNlbBackend("a", "127.0.0.1", null, 80, 100, true, false, false),
                service.backendSet(id, "set").backends().get("a"));
        assertRefused(400, "InvalidParameter", () -> service.updateBackend(id, "set", "a", Map.of("weight", 101), null));
        assertRefused(404, "NotAuthorizedOrNotFound", () -> service.updateBackend(id, "set", "b", Map.of(), null));
    }

    @Test
    void aHealthCheckerNeedsWhatItsProtocolUses() {
        String ping = Base64.getEncoder().encodeToString("ping".getBytes());
        nlbs.addBackendSet(id, "http", Map.of("healthChecker", Map.of("protocol", "HTTP")));
        nlbs.addBackendSet(id, "udp", Map.of("healthChecker", Map.of("protocol", "UDP", "requestData", ping,
                "responseData", ping)));
        nlbs.addBackendSet(id, "dns", Map.of("healthChecker", Map.of("protocol", "DNS", "dns",
                Map.of("domainName", "example.com"))));

        StoredNlbHealthChecker http = service.backendSet(id, "http").healthChecker();
        assertEquals("/", http.urlPath());
        assertEquals(200, http.returnCode());
        assertEquals(new StoredNlbHealthChecker.Dns("example.com", "UDP", "IN", "A", List.of("NOERROR")),
                service.backendSet(id, "dns").healthChecker().dns());
        for (Map<String, Object> checker : List.<Map<String, Object>>of(Map.of("protocol", "UDP"),
                Map.of("protocol", "UDP", "requestData", ping), Map.of("protocol", "DNS"), Map.of())) {
            assertRefused(400, "MissingParameter",
                    () -> nlbs.addBackendSet(id, "bad", Map.of("healthChecker", checker)));
        }
        for (Map<String, Object> checker : List.<Map<String, Object>>of(Map.of("protocol", "SMTP"),
                Map.of("protocol", "TCP", "requestData", "not base64!"),
                Map.of("protocol", "TCP", "requestData", Base64.getEncoder().encodeToString(new byte[1025])),
                Map.of("protocol", "TCP", "intervalInMillis", -1),
                Map.of("protocol", "TCP", "retries", 1.5),
                Map.of("protocol", "DNS", "dns", Map.of("domainName", "a..b")),
                Map.of("protocol", "DNS", "dns", Map.of("domainName", "a", "rcodes", List.of("YXDOMAIN"))))) {
            assertRefused(400, "InvalidParameter",
                    () -> nlbs.addBackendSet(id, "bad", Map.of("healthChecker", checker)));
        }
    }

    @Test
    void aHealthCheckerUpdateKeepsTheRestOnlyForTheSameProtocol() {
        nlbs.addBackendSet(id, "set", Map.of("healthChecker", Map.of("protocol", "HTTP", "urlPath", "/live",
                "returnCode", 204, "retries", 5)));

        service.updateHealthChecker(id, "set", Map.of("intervalInMillis", 1000), null);
        StoredNlbHealthChecker changed = service.backendSet(id, "set").healthChecker();
        assertEquals("/live", changed.urlPath());
        assertEquals(204, changed.returnCode());
        assertEquals(1000, changed.intervalInMillis());

        service.updateHealthChecker(id, "set", Map.of("protocol", "TCP"), null);
        StoredNlbHealthChecker tcp = service.backendSet(id, "set").healthChecker();
        assertNull(tcp.urlPath());
        assertNull(tcp.returnCode());
        assertEquals(5, tcp.retries());
    }

    @Test
    void aDnsCheckerUpdateChangesOnlyWhatItNames() {
        nlbs.addBackendSet(id, "set", Map.of("healthChecker", Map.of("protocol", "DNS", "dns", Map.of("domainName",
                "example.com", "transportProtocol", "TCP", "queryType", "TXT", "rcodes", List.of("NXDOMAIN")))));

        service.updateHealthChecker(id, "set", Map.of("dns", Map.of("domainName", "example.org")), null);
        assertEquals(new StoredNlbHealthChecker.Dns("example.org", "TCP", "IN", "TXT", List.of("NXDOMAIN")),
                service.backendSet(id, "set").healthChecker().dns());

        service.updateHealthChecker(id, "set", Map.of("dns", Map.of("queryType", "AAAA")), null);
        assertEquals(new StoredNlbHealthChecker.Dns("example.org", "TCP", "IN", "AAAA", List.of("NXDOMAIN")),
                service.backendSet(id, "set").healthChecker().dns());
    }

    @Test
    void listenersGetTheIdleTimeoutsOfTheirProtocol() {
        nlbs.addBackendSet(id, "set", Map.of());
        nlbs.addListener(id, "tcp", "set", "TCP", 1, Map.of());
        nlbs.addListener(id, "udp", "set", "UDP", 1, Map.of("udpIdleTimeout", 30));

        StoredNlbListener tcp = stored().getListeners().get("tcp");
        assertEquals(360, tcp.tcpIdleTimeout());
        assertNull(tcp.udpIdleTimeout());
        assertEquals(30, stored().getListeners().get("udp").udpIdleTimeout());

        service.updateListener(id, "tcp", Map.of("protocol", "TCP_AND_UDP", "port", 2), null);
        assertEquals(120, stored().getListeners().get("tcp").udpIdleTimeout());
        assertEquals(2, stored().getListeners().get("tcp").port());
    }

    @Test
    void listenersShareAPortOnlyForDifferentProtocols() {
        nlbs.addBackendSet(id, "set", Map.of());
        nlbs.addListener(id, "tcp", "set", "TCP", 53, Map.of());
        nlbs.addListener(id, "udp", "set", "UDP", 53, Map.of());

        assertRefused(409, "Conflict", () -> nlbs.addListener(id, "both", "set", "TCP_AND_UDP", 53, Map.of()));
        assertRefused(409, "Conflict", () -> nlbs.addListener(id, "tcp", "set", "TCP", 54, Map.of()));
        assertRefused(409, "Conflict", () -> service.updateListener(id, "udp", Map.of("protocol", "TCP"), null));
        assertEquals("UDP", stored().getListeners().get("udp").protocol());
    }

    @Test
    void aListenerNeedsABackendSetOfItsIpVersion() {
        nlbs.addBackendSet(id, "six", Map.of("ipVersion", "IPV6"));

        assertRefused(400, "InvalidParameter", () -> nlbs.addListener(id, "l", "none", "TCP", 1, Map.of()));
        assertRefused(400, "InvalidParameter", () -> nlbs.addListener(id, "l", "six", "TCP", 1, Map.of()));
        nlbs.addListener(id, "l", "six", "TCP", 1, Map.of("ipVersion", "IPV6"));
        assertRefused(409, "Conflict", () -> service.deleteBackendSet(id, "six", null));
        service.deleteListener(id, "l", null);
        service.deleteBackendSet(id, "six", null);
        assertTrue(stored().getBackendSets().isEmpty());
    }

    @Test
    void anL3IpListenerTakesEveryPortAndNoFiveTuple() {
        nlbs.addBackendSet(id, "five", Map.of());
        nlbs.addBackendSet(id, "two", Map.of("policy", "TWO_TUPLE", "healthChecker",
                Map.of("protocol", "TCP", "port", 22)));
        nlbs.addBackend(id, "two", "a", 0, Map.of());

        assertRefused(400, "InvalidParameter", () -> nlbs.addListener(id, "l", "five", "L3IP", 0, Map.of()));
        assertRefused(400, "InvalidParameter", () -> nlbs.addListener(id, "l", "two", "L3IP", 80, Map.of()));
        nlbs.addListener(id, "l", "two", "L3IP", 0, Map.of());
        assertEquals(120, stored().getListeners().get("l").l3IpIdleTimeout());
        assertRefused(409, "Conflict", () -> nlbs.addListener(id, "other", "two", "L3IP", 0, Map.of()));
        assertRefused(400, "InvalidParameter", () -> nlbs.addBackend(id, "two", "b", 80, Map.of()));
    }

    @Test
    void transparentModeIsPrivateAndKeepsTheSource() {
        assertRefused(400, "InvalidParameter",
                () -> nlbs.create(Map.of("isPrivate", false, "isPreserveSourceDestination", true)));
        assertRefused(400, "InvalidParameter", () -> service.update(id, Map.of("isSymmetricHashEnabled", true), null));
        service.update(id, Map.of("isPreserveSourceDestination", true, "isSymmetricHashEnabled", true), null);

        assertRefused(400, "InvalidParameter",
                () -> nlbs.addBackendSet(id, "set", Map.of("isPreserveSource", false)));
        nlbs.addBackendSet(id, "set", Map.of());
        assertRefused(400, "InvalidParameter", () -> nlbs.addBackend(id, "set", "ip", 80, Map.of()));
        service.createBackend(id, "set", Map.of("targetId", INSTANCE, "port", 80), null);
        assertRefused(400, "InvalidParameter",
                () -> nlbs.addListener(id, "l", "set", "TCP", 80, Map.of("isPpv2Enabled", true)));
    }

    @Test
    void aBackendForAnyPortNeedsAPortToCheck() {
        nlbs.addBackendSet(id, "set", Map.of());

        assertRefused(400, "InvalidParameter", () -> nlbs.addBackend(id, "set", "any", 0, Map.of()));
        service.updateHealthChecker(id, "set", Map.of("port", 22), null);
        nlbs.addBackend(id, "set", "any", 0, Map.of());
    }

    @Test
    void anActiveStandbySetHasTwoBackendsAndOneBackup() {
        nlbs.addBackendSet(id, "set", Map.of("areOperationallyActiveBackendsPreferred", true));
        nlbs.addBackend(id, "set", "a", 80, Map.of("isBackup", true));

        assertRefused(400, "InvalidParameter", () -> nlbs.addBackend(id, "set", "b", 80, Map.of("isBackup", true)));
        nlbs.addBackend(id, "set", "b", 80, Map.of());
        assertRefused(400, "InvalidParameter", () -> nlbs.addBackend(id, "set", "c", 80, Map.of()));
    }

    @Test
    void theDocumentedLimitsHold() {
        Map<String, Object> sets = new HashMap<>();
        IntStream.range(0, 50).forEach(i -> sets.put("set" + i, Map.of("healthChecker", Map.of("protocol", "TCP"))));
        String full = nlbs.create(Map.of("backendSets", sets));

        assertRefused(400, "LimitExceeded", () -> nlbs.addBackendSet(full, "one-more", Map.of()));
        List<Map<String, Object>> backends = IntStream.range(0, 513)
                .<Map<String, Object>>mapToObj(i -> Map.of("ipAddress", "10.0.0.1", "port", i + 1)).toList();
        assertRefused(400, "LimitExceeded",
                () -> service.updateBackendSet(full, "set0", Map.of("backends", backends), null));
        service.updateBackendSet(full, "set0", Map.of("backends", backends.subList(0, 512)), null);
        service.updateBackendSet(full, "set1", Map.of("backends", backends.subList(0, 512)), null);
        assertRefused(400, "LimitExceeded", () -> nlbs.addBackend(full, "set2", "x", 1, Map.of()));
    }

    @Test
    void invalidNamesAndValuesAreRefused() {
        assertRefused(400, "InvalidParameter", () -> nlbs.addBackendSet(id, "with space", Map.of()));
        assertRefused(400, "InvalidParameter", () -> nlbs.addBackendSet(id, "set", Map.of("policy", "ROUND_ROBIN")));
        assertRefused(400, "MissingParameter", () -> service.createBackendSet(id, Map.of("name", "set",
                "healthChecker", Map.of("protocol", "TCP")), null));
        assertRefused(400, "InvalidParameter", () -> nlbs.addBackendSet(id, "set", Map.of("isFailOpen", "yes")));
        nlbs.addBackendSet(id, "set", Map.of());
        assertRefused(409, "Conflict", () -> nlbs.addBackendSet(id, "set", Map.of()));
        assertRefused(400, "InvalidParameter", () -> nlbs.addListener(id, "l", "set", "HTTP", 80, Map.of()));
        assertRefused(400, "InvalidParameter", () -> nlbs.addListener(id, "l", "set", "TCP", 65536, Map.of()));
        assertRefused(400, "MissingParameter", () -> service.createListener(id, Map.of("name", "l",
                "defaultBackendSetName", "set", "protocol", "TCP"), null));
    }

    @Test
    void aDeletedOneStaysReadableWithoutItsParts() {
        nlbs.addBackendSet(id, "set", Map.of());

        service.delete(id, null);

        assertEquals("DELETED", stored().getLifecycleState());
        assertRefused(404, "NotAuthorizedOrNotFound", () -> service.backendSet(id, "set"));
        assertRefused(404, "NotAuthorizedOrNotFound", () -> service.health(id));
        assertRefused(404, "NotAuthorizedOrNotFound", () -> service.delete(id, null));
        assertEquals(List.of(), service.healths(COMPARTMENT, null, null));
        assertEquals(List.of(), service.resourcesIn("ocid1.tenancy.oc1..nlbtest", COMPARTMENT));
        assertEquals(List.of(), service.resourcesUsing(NetworkLoadBalancerFixture.SUBNET));
    }

    @Test
    void theSubnetAndCompartmentAreInUseUntilThen() {
        assertEquals(List.of("network load balancer " + id),
                service.resourcesIn("ocid1.tenancy.oc1..nlbtest", COMPARTMENT));
        assertEquals(List.of("network load balancer " + id),
                service.resourcesUsing(NetworkLoadBalancerFixture.SUBNET));
    }

    @Test
    void listsAreSortedByCreationOrName() {
        nlbs.clock.advance(Duration.ofMinutes(1));
        String second = nlbs.create(Map.of("displayName", "a-first-by-name"));

        assertEquals(List.of(second, id), ids(null, null));
        assertEquals(List.of(id, second), ids("timeCreated", "ASC"));
        assertEquals(List.of(second, id), ids("displayName", null));
        assertEquals(List.of(id, second), ids("displayName", "DESC"));
    }

    @Test
    void timesInTheSameSecondAreSortedAsTimes() {
        nlbs.clock.advance(Duration.ofMillis(1));
        String second = nlbs.create(Map.of());

        assertEquals(List.of(second, id), ids(null, null));
    }

    private List<String> ids(String sortBy, String sortOrder) {
        return service.list(COMPARTMENT, "ACTIVE", null, sortBy, sortOrder).stream()
                .map(StoredNetworkLoadBalancer::getId).toList();
    }

    @Test
    void healthIsUnknownWithoutADataPlane() {
        nlbs.addBackendSet(id, "set", Map.of());
        nlbs.addBackend(id, "set", "a", 80, Map.of());

        assertEquals(Map.of("status", "UNKNOWN", "warningStateBackendNames", List.of(), "criticalStateBackendNames",
                List.of(), "unknownStateBackendNames", List.of("a"), "totalBackendCount", 1),
                service.backendSetHealth(id, "set"));
        assertEquals(Map.of("status", "UNKNOWN", "healthCheckResults", List.of()),
                service.backendHealth(id, "set", "a"));
        assertEquals(Map.of("status", "UNKNOWN"), service.operationalStatus(id, "set", "a"));
    }
}
