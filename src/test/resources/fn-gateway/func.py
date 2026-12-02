import io
import json

from fdk import response


def authorize(ctx, request):
    # API Gateway authorizer contract: {"type": "TOKEN", "token": ...} in, {"active": ...} out.
    token = request.get("token") or request.get("data", {}).get("token")
    if token == "let-me-in":
        answer = {"active": True, "scope": ["read:greet"], "context": {"user": "floci"}}
    else:
        answer = {"active": False, "wwwAuthenticate": "Bearer realm=\"fn-gateway\""}
    return response.Response(ctx, response_data=json.dumps(answer),
                             headers={"Content-Type": "application/json"})


def handler(ctx, data: io.BytesIO = None):
    payload = data.getvalue().decode("utf-8") if data else ""
    try:
        request = json.loads(payload)
    except ValueError:
        request = None
    if isinstance(request, dict) and request.get("type") in ("TOKEN", "USER_DEFINED"):
        return authorize(ctx, request)
    # Behind API Gateway the FDK hands over an HTTP context: the caller's method, URL and headers.
    body = {
        "method": ctx.Method(),
        "url": ctx.RequestURL(),
        "tenant": ctx.HTTPHeaders().get("x-tenant"),
        "payload": payload,
    }
    return response.Response(
        ctx,
        response_data=json.dumps(body),
        headers={"Content-Type": "application/json", "X-Fn": "gateway"},
        status_code=201,
    )
