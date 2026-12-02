package io.floci.oci.services.redis.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * An OCI Cache cluster (RedisCluster in oci-go-sdk/redis). The fields after {@code etag} are
 * emulator internals (the owning partition, the sidecar and the operation in flight) and never
 * reach the wire: controllers serialize through {@link #toWire()}, {@link #toSummaryWire()} and
 * {@link #nodesWire()}.
 */
@RegisterForReflection
public class StoredRedisCluster {

    private String id;
    private String displayName;
    private String compartmentId;
    private Integer nodeCount;
    private Double nodeMemoryInGBs;
    private String softwareVersion;
    private String subnetId;
    private List<String> nsgIds;
    private String clusterMode;
    private Integer shardCount;
    private String lifecycleState;
    private String lifecycleDetails;
    private String primaryFqdn;
    private String primaryEndpointIpAddress;
    private String replicasFqdn;
    private String replicasEndpointIpAddress;
    private String discoveryFqdn;
    private String discoveryEndpointIpAddress;
    private List<Node> nodes = new ArrayList<>();
    private String timeCreated;
    private String timeUpdated;
    private Map<String, String> freeformTags;
    private Map<String, Map<String, Object>> definedTags;
    private String etag;

    private String tenancyId;
    private String region;
    private int hostPort;
    private List<Integer> shardHostPorts = new ArrayList<>();
    private String containerName;
    private String workRequestId;

    /** One entry of {@code nodeCollection}: Node in oci-go-sdk/redis, plus its shard when sharded. */
    @RegisterForReflection
    public static class Node {
        private String displayName;
        private String privateEndpointFqdn;
        private String privateEndpointIpAddress;
        private Integer shardNumber;

        public Node() {
        }

        public Node(String displayName, String privateEndpointFqdn, String privateEndpointIpAddress,
                    Integer shardNumber) {
            this.displayName = displayName;
            this.privateEndpointFqdn = privateEndpointFqdn;
            this.privateEndpointIpAddress = privateEndpointIpAddress;
            this.shardNumber = shardNumber;
        }

        public String getDisplayName() {
            return displayName;
        }

        public void setDisplayName(String displayName) {
            this.displayName = displayName;
        }

        public String getPrivateEndpointFqdn() {
            return privateEndpointFqdn;
        }

        public void setPrivateEndpointFqdn(String privateEndpointFqdn) {
            this.privateEndpointFqdn = privateEndpointFqdn;
        }

        public String getPrivateEndpointIpAddress() {
            return privateEndpointIpAddress;
        }

        public void setPrivateEndpointIpAddress(String privateEndpointIpAddress) {
            this.privateEndpointIpAddress = privateEndpointIpAddress;
        }

        public Integer getShardNumber() {
            return shardNumber;
        }

        public void setShardNumber(Integer shardNumber) {
            this.shardNumber = shardNumber;
        }
    }

    /** The RedisCluster body: every mandatory field, and each optional one that has a value. */
    public Map<String, Object> toWire() {
        Map<String, Object> wire = common();
        wire.put("nodeCollection", Map.of("items", nodes.stream().map(node -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("privateEndpointFqdn", node.getPrivateEndpointFqdn());
            item.put("privateEndpointIpAddress", node.getPrivateEndpointIpAddress());
            item.put("displayName", node.getDisplayName());
            return item;
        }).toList()));
        return wire;
    }

    /** The RedisClusterSummary body returned by ListRedisClusters: the cluster without its nodes. */
    public Map<String, Object> toSummaryWire() {
        return common();
    }

    /** The NodeSummary items of ListRedisClusterNodes. */
    public List<Map<String, Object>> nodesWire() {
        return nodes.stream().map(node -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("privateEndpointFqdn", node.getPrivateEndpointFqdn());
            item.put("privateEndpointIpAddress", node.getPrivateEndpointIpAddress());
            item.put("displayName", node.getDisplayName());
            item.put("redisClusterId", id);
            if (node.getShardNumber() != null) {
                item.put("shardNumber", node.getShardNumber());
            }
            return item;
        }).toList();
    }

    private Map<String, Object> common() {
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("id", id);
        wire.put("displayName", displayName);
        wire.put("compartmentId", compartmentId);
        wire.put("nodeCount", nodeCount);
        wire.put("nodeMemoryInGBs", nodeMemoryInGBs);
        wire.put("primaryFqdn", primaryFqdn != null ? primaryFqdn : "");
        wire.put("primaryEndpointIpAddress", primaryEndpointIpAddress != null ? primaryEndpointIpAddress : "");
        wire.put("replicasFqdn", replicasFqdn != null ? replicasFqdn : "");
        wire.put("replicasEndpointIpAddress", replicasEndpointIpAddress != null ? replicasEndpointIpAddress : "");
        wire.put("softwareVersion", softwareVersion);
        wire.put("subnetId", subnetId);
        wire.put("lifecycleState", lifecycleState);
        if (discoveryFqdn != null) {
            wire.put("discoveryFqdn", discoveryFqdn);
        }
        if (discoveryEndpointIpAddress != null) {
            wire.put("discoveryEndpointIpAddress", discoveryEndpointIpAddress);
        }
        if (lifecycleDetails != null) {
            wire.put("lifecycleDetails", lifecycleDetails);
        }
        wire.put("timeCreated", timeCreated);
        wire.put("timeUpdated", timeUpdated);
        wire.put("clusterMode", clusterMode);
        if (shardCount != null) {
            wire.put("shardCount", shardCount);
        }
        wire.put("nsgIds", nsgIds != null ? nsgIds : List.of());
        wire.put("freeformTags", freeformTags != null ? freeformTags : Map.of());
        wire.put("definedTags", definedTags != null ? definedTags : Map.of());
        // Always present: Terraform treats a missing systemTags as a value still to be computed.
        wire.put("systemTags", Map.of());
        return wire;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getDisplayName() {
        return displayName;
    }

    public void setDisplayName(String displayName) {
        this.displayName = displayName;
    }

    public String getCompartmentId() {
        return compartmentId;
    }

    public void setCompartmentId(String compartmentId) {
        this.compartmentId = compartmentId;
    }

    public Integer getNodeCount() {
        return nodeCount;
    }

    public void setNodeCount(Integer nodeCount) {
        this.nodeCount = nodeCount;
    }

    public Double getNodeMemoryInGBs() {
        return nodeMemoryInGBs;
    }

    public void setNodeMemoryInGBs(Double nodeMemoryInGBs) {
        this.nodeMemoryInGBs = nodeMemoryInGBs;
    }

    public String getSoftwareVersion() {
        return softwareVersion;
    }

    public void setSoftwareVersion(String softwareVersion) {
        this.softwareVersion = softwareVersion;
    }

    public String getSubnetId() {
        return subnetId;
    }

    public void setSubnetId(String subnetId) {
        this.subnetId = subnetId;
    }

    public List<String> getNsgIds() {
        return nsgIds;
    }

    public void setNsgIds(List<String> nsgIds) {
        this.nsgIds = nsgIds;
    }

    public String getClusterMode() {
        return clusterMode;
    }

    public void setClusterMode(String clusterMode) {
        this.clusterMode = clusterMode;
    }

    public Integer getShardCount() {
        return shardCount;
    }

    public void setShardCount(Integer shardCount) {
        this.shardCount = shardCount;
    }

    public String getLifecycleState() {
        return lifecycleState;
    }

    public void setLifecycleState(String lifecycleState) {
        this.lifecycleState = lifecycleState;
    }

    public String getLifecycleDetails() {
        return lifecycleDetails;
    }

    public void setLifecycleDetails(String lifecycleDetails) {
        this.lifecycleDetails = lifecycleDetails;
    }

    public String getPrimaryFqdn() {
        return primaryFqdn;
    }

    public void setPrimaryFqdn(String primaryFqdn) {
        this.primaryFqdn = primaryFqdn;
    }

    public String getPrimaryEndpointIpAddress() {
        return primaryEndpointIpAddress;
    }

    public void setPrimaryEndpointIpAddress(String primaryEndpointIpAddress) {
        this.primaryEndpointIpAddress = primaryEndpointIpAddress;
    }

    public String getReplicasFqdn() {
        return replicasFqdn;
    }

    public void setReplicasFqdn(String replicasFqdn) {
        this.replicasFqdn = replicasFqdn;
    }

    public String getReplicasEndpointIpAddress() {
        return replicasEndpointIpAddress;
    }

    public void setReplicasEndpointIpAddress(String replicasEndpointIpAddress) {
        this.replicasEndpointIpAddress = replicasEndpointIpAddress;
    }

    public String getDiscoveryFqdn() {
        return discoveryFqdn;
    }

    public void setDiscoveryFqdn(String discoveryFqdn) {
        this.discoveryFqdn = discoveryFqdn;
    }

    public String getDiscoveryEndpointIpAddress() {
        return discoveryEndpointIpAddress;
    }

    public void setDiscoveryEndpointIpAddress(String discoveryEndpointIpAddress) {
        this.discoveryEndpointIpAddress = discoveryEndpointIpAddress;
    }

    public List<Node> getNodes() {
        return nodes;
    }

    public void setNodes(List<Node> nodes) {
        this.nodes = nodes != null ? nodes : new ArrayList<>();
    }

    public String getTimeCreated() {
        return timeCreated;
    }

    public void setTimeCreated(String timeCreated) {
        this.timeCreated = timeCreated;
    }

    public String getTimeUpdated() {
        return timeUpdated;
    }

    public void setTimeUpdated(String timeUpdated) {
        this.timeUpdated = timeUpdated;
    }

    public Map<String, String> getFreeformTags() {
        return freeformTags;
    }

    public void setFreeformTags(Map<String, String> freeformTags) {
        this.freeformTags = freeformTags;
    }

    public Map<String, Map<String, Object>> getDefinedTags() {
        return definedTags;
    }

    public void setDefinedTags(Map<String, Map<String, Object>> definedTags) {
        this.definedTags = definedTags;
    }

    public String getEtag() {
        return etag;
    }

    public void setEtag(String etag) {
        this.etag = etag;
    }

    public String getTenancyId() {
        return tenancyId;
    }

    public void setTenancyId(String tenancyId) {
        this.tenancyId = tenancyId;
    }

    public String getRegion() {
        return region;
    }

    public void setRegion(String region) {
        this.region = region;
    }

    public int getHostPort() {
        return hostPort;
    }

    public void setHostPort(int hostPort) {
        this.hostPort = hostPort;
    }

    /** The host port of each shard's container, in shard order; empty for a non-sharded cluster. */
    public List<Integer> getShardHostPorts() {
        return shardHostPorts;
    }

    public void setShardHostPorts(List<Integer> shardHostPorts) {
        this.shardHostPorts = shardHostPorts != null ? new ArrayList<>(shardHostPorts) : new ArrayList<>();
    }

    public String getContainerName() {
        return containerName;
    }

    public void setContainerName(String containerName) {
        this.containerName = containerName;
    }

    public String getWorkRequestId() {
        return workRequestId;
    }

    public void setWorkRequestId(String workRequestId) {
        this.workRequestId = workRequestId;
    }
}
