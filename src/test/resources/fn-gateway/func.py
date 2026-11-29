import io
import json

from fdk import response


def handler(ctx, data: io.BytesIO = None):
    # Behind API Gateway the FDK hands over an HTTP context: the caller's method, URL and headers.
    body = {
        "method": ctx.Method(),
        "url": ctx.RequestURL(),
        "tenant": ctx.HTTPHeaders().get("x-tenant"),
        "payload": data.getvalue().decode("utf-8") if data else "",
    }
    return response.Response(
        ctx,
        response_data=json.dumps(body),
        headers={"Content-Type": "application/json", "X-Fn": "gateway"},
        status_code=201,
    )
