"""把本机 keystore 写进私有仓库的 Actions secrets（SealedBox 加密，不回显任何明文）。"""
import base64
import json
import os
import sys
import urllib.request

from nacl import encoding, public

REPO = "shinnaluo/Mishka"
TOKEN = os.environ["GH_TOKEN"]
KEYSTORE = os.environ["KS_PATH"]
PASS = os.environ["KS_PASS"]
ALIAS = os.environ.get("KS_ALIAS", "mishka")


def api(path, method="GET", payload=None):
    data = json.dumps(payload).encode() if payload is not None else None
    req = urllib.request.Request(
        f"https://api.github.com{path}",
        method=method,
        data=data,
        headers={
            "Authorization": f"Bearer {TOKEN}",
            "Accept": "application/vnd.github+json",
            "X-GitHub-Api-Version": "2022-11-28",
            "Content-Type": "application/json",
            "User-Agent": "mishka-signing-setup",
        },
    )
    with urllib.request.urlopen(req, timeout=30) as resp:
        body = resp.read()
        return json.loads(body) if body.strip() else {}


def main():
    with open(KEYSTORE, "rb") as fh:
        keystore_b64 = base64.b64encode(fh.read()).decode()

    pub = api(f"/repos/{REPO}/actions/secrets/public-key")
    sealed_box = public.SealedBox(public.PublicKey(pub["key"].encode(), encoding.Base64Encoder()))

    def put_secret(name, value):
        encrypted = sealed_box.encrypt(value.encode())
        api(
            f"/repos/{REPO}/actions/secrets/{name}",
            "PUT",
            {
                "encrypted_value": base64.b64encode(encrypted).decode(),
                "key_id": pub["key_id"],
            },
        )
        print(f"secret {name}: ok")

    put_secret("SIGNING_KEY", keystore_b64)
    put_secret("KEY_STORE_PASSWORD", PASS)
    put_secret("KEY_PASSWORD", PASS)
    put_secret("ALIAS", ALIAS)

    listing = api(f"/repos/{REPO}/actions/secrets")
    print("existing secrets:", ", ".join(s["name"] for s in listing.get("secrets", [])))


if __name__ == "__main__":
    sys.exit(main())