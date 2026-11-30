package sdktestgo

import (
	"context"
	"strings"
	"testing"
	"time"

	"github.com/oracle/oci-go-sdk/v65/common"
	"github.com/oracle/oci-go-sdk/v65/redis"
	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
)

func redisClient(t *testing.T) redis.RedisClusterClient {
	client, err := redis.NewRedisClusterClientWithConfigurationProvider(configProvider(t))
	require.NoError(t, err)
	client.Host = getEndpoint()
	return client
}

// awaitRedisWorkRequest polls until the work request carries timeFinished, as Terraform's wait does.
func awaitRedisWorkRequest(t *testing.T, client redis.RedisClusterClient, id *string) redis.WorkRequest {
	deadline := time.Now().Add(5 * time.Minute)
	for {
		response, err := client.GetWorkRequest(context.Background(), redis.GetWorkRequestRequest{WorkRequestId: id})
		require.NoError(t, err)
		if response.TimeFinished != nil || time.Now().After(deadline) {
			return response.WorkRequest
		}
		time.Sleep(time.Second)
	}
}

func TestRedisClusterLifecycle(t *testing.T) {
	client := redisClient(t)
	ctx := context.Background()
	_, subnetId := testNetwork(t, "go-redis")

	created, err := client.CreateRedisCluster(ctx, redis.CreateRedisClusterRequest{
		CreateRedisClusterDetails: redis.CreateRedisClusterDetails{
			DisplayName:     common.String(unique("go-cache")),
			CompartmentId:   common.String(tenancy()),
			NodeCount:       common.Int(1),
			SoftwareVersion: redis.RedisClusterSoftwareVersionValkey81,
			NodeMemoryInGBs: common.Float32(2),
			SubnetId:        common.String(subnetId),
		},
	})
	require.NoError(t, err)
	clusterId := created.Id
	deleted := false
	t.Cleanup(func() {
		if !deleted {
			_, _ = client.DeleteRedisCluster(context.Background(), redis.DeleteRedisClusterRequest{
				RedisClusterId: clusterId, RequestMetadata: noRetry()})
		}
	})
	require.NotNil(t, created.OpcWorkRequestId)
	require.NotNil(t, created.Etag)

	workRequest := awaitRedisWorkRequest(t, client, created.OpcWorkRequestId)
	assert.Equal(t, redis.OperationStatusSucceeded, workRequest.Status)
	require.NotEmpty(t, workRequest.Resources)
	assert.True(t, strings.Contains(strings.ToLower(*workRequest.Resources[0].EntityType), "cluster"))
	assert.Equal(t, redis.ActionTypeCreated, workRequest.Resources[0].ActionType)
	assert.Equal(t, *clusterId, *workRequest.Resources[0].Identifier)

	fetched, err := client.GetRedisCluster(ctx, redis.GetRedisClusterRequest{RedisClusterId: clusterId})
	require.NoError(t, err)
	assert.Equal(t, redis.RedisClusterLifecycleStateActive, fetched.LifecycleState)
	assert.Equal(t, redis.RedisClusterClusterModeNonsharded, fetched.ClusterMode)
	assert.NotEmpty(t, *fetched.PrimaryFqdn)
	assert.Len(t, fetched.NodeCollection.Items, 1)

	listed, err := client.ListRedisClusters(ctx, redis.ListRedisClustersRequest{
		CompartmentId: common.String(tenancy()), Id: clusterId})
	require.NoError(t, err)
	require.Len(t, listed.Items, 1)
	assert.Equal(t, *clusterId, *listed.Items[0].Id)

	removed, err := client.DeleteRedisCluster(ctx, redis.DeleteRedisClusterRequest{RedisClusterId: clusterId})
	require.NoError(t, err)
	assert.Equal(t, redis.OperationStatusSucceeded, awaitRedisWorkRequest(t, client, removed.OpcWorkRequestId).Status)
	deleted = true

	_, err = client.GetRedisCluster(ctx, redis.GetRedisClusterRequest{RedisClusterId: clusterId, RequestMetadata: noRetry()})
	requireServiceError(t, err, 404, "NotAuthorizedOrNotFound")
}
