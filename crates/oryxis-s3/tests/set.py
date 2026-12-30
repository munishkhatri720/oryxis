"""Changes a setting of a bucket, for the tests: set.py address bucket what body

With nothing but Python itself, as another opinion on how to sign.
"""
import base64, datetime, hashlib, hmac, sys, urllib.request

address, bucket, what, body = sys.argv[1:]
body, key = body.encode(), "minioadmin"
host, now = address.split("//")[1], datetime.datetime.now(datetime.timezone.utc)
stamp, day = now.strftime("%Y%m%dT%H%M%SZ"), now.strftime("%Y%m%d")
digest = hashlib.sha256(body).hexdigest()
headers = {"content-md5": base64.b64encode(hashlib.md5(body).digest()).decode(), "host": host,
           "x-amz-content-sha256": digest, "x-amz-date": stamp}
names, scope = ";".join(headers), f"{day}/us-east-1/s3/aws4_request"
request = "\n".join(["PUT", f"/{bucket}/", f"{what}=", *(f"{k}:{v}" for k, v in headers.items()), "", names, digest])
text = "\n".join(["AWS4-HMAC-SHA256", stamp, scope, hashlib.sha256(request.encode()).hexdigest()])
sign = ("AWS4" + key).encode()
for part in scope.split("/") + [text]:
    sign = hmac.new(sign, part.encode(), hashlib.sha256).digest()
headers["authorization"] = f"AWS4-HMAC-SHA256 Credential={key}/{scope},SignedHeaders={names},Signature={sign.hex()}"
urllib.request.build_opener(urllib.request.ProxyHandler({})).open(
    urllib.request.Request(f"{address}/{bucket}/?{what}=", body, headers, method="PUT")).read()
