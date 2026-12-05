import io
import json
import os

import oci
from fdk import response


def handler(ctx, data: io.BytesIO = None):
    # Signs as the function's resource principal (OCI_RESOURCE_PRINCIPAL_VERSION=2.2) and reads the
    # function's own compartment from the emulator named in the function's config.
    try:
        signer = oci.auth.signers.get_resource_principals_signer()
        identity = oci.identity.IdentityClient(config={}, signer=signer,
                                               service_endpoint=os.environ["FLOCI_ENDPOINT"])
        compartment = identity.get_compartment(signer.compartment_id).data
        result = {"tenancy": signer.tenancy_id, "compartment": compartment.id, "name": compartment.name}
    except Exception as e:
        result = {"error": type(e).__name__ + ": " + str(e)}
    return response.Response(ctx, response_data=json.dumps(result),
                             headers={"Content-Type": "application/json"})
