package sdktestgo

import (
	"context"
	"testing"
	"time"

	"github.com/oracle/oci-go-sdk/v65/common"
	"github.com/oracle/oci-go-sdk/v65/core"
	"github.com/oracle/oci-go-sdk/v65/identity"
	"github.com/stretchr/testify/require"
)

func computeClient(t *testing.T) core.ComputeClient {
	client, err := core.NewComputeClientWithConfigurationProvider(configProvider(t))
	require.NoError(t, err)
	client.Host = getEndpoint()
	return client
}

func waitForInstance(t *testing.T, client core.ComputeClient, id *string, state core.InstanceLifecycleStateEnum) core.Instance {
	ctx := context.Background()
	deadline := time.Now().Add(10 * time.Minute)
	for {
		got, err := client.GetInstance(ctx, core.GetInstanceRequest{InstanceId: id})
		require.NoError(t, err)
		if got.LifecycleState == state || time.Now().After(deadline) {
			return got.Instance
		}
		time.Sleep(2 * time.Second)
	}
}

func TestComputeImagesAndShapes(t *testing.T) {
	client := computeClient(t)
	ctx := context.Background()
	images, err := client.ListImages(ctx, core.ListImagesRequest{
		CompartmentId:          common.String(tenancy()),
		OperatingSystem:        common.String("Oracle Linux"),
		OperatingSystemVersion: common.String("9"),
	})
	require.NoError(t, err)
	require.Len(t, images.Items, 1)
	shapes, err := client.ListShapes(ctx, core.ListShapesRequest{CompartmentId: common.String(tenancy())})
	require.NoError(t, err)
	names := []string{}
	for _, shape := range shapes.Items {
		names = append(names, *shape.Shape)
	}
	require.Contains(t, names, "VM.Standard.E4.Flex")
}

func TestComputeInstanceLifecycle(t *testing.T) {
	_, subnetId := testNetwork(t, unique("go-compute"))
	client := computeClient(t)
	ctx := context.Background()

	identityClient, err := identity.NewIdentityClientWithConfigurationProvider(configProvider(t))
	require.NoError(t, err)
	identityClient.Host = getEndpoint()
	ads, err := identityClient.ListAvailabilityDomains(ctx, identity.ListAvailabilityDomainsRequest{
		CompartmentId: common.String(tenancy()),
	})
	require.NoError(t, err)
	images, err := client.ListImages(ctx, core.ListImagesRequest{
		CompartmentId:          common.String(tenancy()),
		OperatingSystem:        common.String("Oracle Linux"),
		OperatingSystemVersion: common.String("9"),
	})
	require.NoError(t, err)

	launched, err := client.LaunchInstance(ctx, core.LaunchInstanceRequest{
		LaunchInstanceDetails: core.LaunchInstanceDetails{
			CompartmentId:      common.String(tenancy()),
			AvailabilityDomain: ads.Items[0].Name,
			DisplayName:        common.String("go-sdk-instance"),
			Shape:              common.String("VM.Standard.E4.Flex"),
			ShapeConfig: &core.LaunchInstanceShapeConfigDetails{
				Ocpus:       common.Float32(1),
				MemoryInGBs: common.Float32(2),
			},
			SourceDetails: core.InstanceSourceViaImageDetails{ImageId: images.Items[0].Id},
			CreateVnicDetails: &core.CreateVnicDetails{
				SubnetId:       common.String(subnetId),
				AssignPublicIp: common.Bool(false),
			},
			Metadata: map[string]string{"role": "go"},
		},
	})
	require.NoError(t, err)
	require.NotNil(t, launched.Etag)
	require.NotNil(t, launched.OpcWorkRequestId)
	id := launched.Id
	// Registered after the network's cleanup, so it runs first: the subnet cannot be deleted
	// while the instance's VNIC is on it.
	t.Cleanup(func() {
		_, _ = client.TerminateInstance(ctx, core.TerminateInstanceRequest{InstanceId: id})
		waitForInstance(t, client, id, core.InstanceLifecycleStateTerminated)
	})

	running := waitForInstance(t, client, id, core.InstanceLifecycleStateRunning)
	require.Equal(t, core.InstanceLifecycleStateRunning, running.LifecycleState)
	require.Equal(t, "go", running.Metadata["role"])

	attachments, err := client.ListVnicAttachments(ctx, core.ListVnicAttachmentsRequest{
		CompartmentId: common.String(tenancy()),
		InstanceId:    id,
	})
	require.NoError(t, err)
	require.Len(t, attachments.Items, 1)
	require.Equal(t, core.VnicAttachmentLifecycleStateAttached, attachments.Items[0].LifecycleState)

	_, err = client.InstanceAction(ctx, core.InstanceActionRequest{InstanceId: id, Action: core.InstanceActionActionStop})
	require.NoError(t, err)
	require.Equal(t, core.InstanceLifecycleStateStopped,
		waitForInstance(t, client, id, core.InstanceLifecycleStateStopped).LifecycleState)

	terminated, err := client.TerminateInstance(ctx, core.TerminateInstanceRequest{InstanceId: id})
	require.NoError(t, err)
	require.NotNil(t, terminated.OpcWorkRequestId)
	require.Equal(t, core.InstanceLifecycleStateTerminated,
		waitForInstance(t, client, id, core.InstanceLifecycleStateTerminated).LifecycleState)
}
