"""Creates the load-test users: a Keycloak login, a KZT account and a starting balance for each.

Run it once before load-test.js. The tokens it saves in users.json last 8 hours.
Python 3.9 or newer, no packages needed:

    python3 load-test/prepare.py
"""
import json
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

KEYCLOAK = os.getenv("KEYCLOAK_URL", "http://localhost:9090")
GATEWAY = os.getenv("GATEWAY_URL", "http://localhost:8085")
ADMIN = os.getenv("KEYCLOAK_ADMIN", "admin")
ADMIN_PASSWORD = os.getenv("KEYCLOAK_ADMIN_PASSWORD", "admin")
# One user may send 5 transfers a minute, so a fast test needs many senders.
USERS = int(os.getenv("USERS", "4000"))

CLIENT = "load-test"
PASSWORD = "load-test-password"
REALM_ADMIN = f"{KEYCLOAK}/admin/realms/fincore"


def call(method, url, token=None, body=None, form=None):
    headers = {}
    data = None
    if token:
        headers["Authorization"] = f"Bearer {token}"
    if body is not None:
        data = json.dumps(body).encode()
        headers["Content-Type"] = "application/json"
    if form is not None:
        data = urllib.parse.urlencode(form).encode()
    request = urllib.request.Request(url, data, headers, method=method)
    with urllib.request.urlopen(request, timeout=60) as response:
        content = response.read()
    return json.loads(content) if content else None


def login(realm, client, username, password, **extra):
    form = {"grant_type": "password", "client_id": client, "username": username, "password": password, **extra}
    return call("POST", f"{KEYCLOAK}/realms/{realm}/protocol/openid-connect/token", form=form)["access_token"]


def admin_token():
    return login("master", "admin-cli", ADMIN, ADMIN_PASSWORD)


def create_client():
    client = {
        "clientId": CLIENT,
        "publicClient": True,
        "standardFlowEnabled": False,
        "directAccessGrantsEnabled": True,
        # A transfer sends a real email to the address in the token. Here the address is only
        # included on request, so the saved tokens don't have one and the load test sends no email.
        "defaultClientScopes": ["basic", "roles"],
        "optionalClientScopes": ["email"],
        "attributes": {"access.token.lifespan": str(8 * 3600)},
    }
    try:
        call("POST", f"{REALM_ADMIN}/clients", admin_token(), client)
    except urllib.error.HTTPError as error:
        if error.code != 409:  # 409: the client is there from an earlier run
            raise


def username(number):
    return f"load-test-{number:05d}"


def import_users(numbers):
    users = [{
        "username": username(n),
        "email": f"{username(n)}@example.com",
        "firstName": "Load",
        "lastName": "Test",
        "enabled": True,
        "emailVerified": True,
        "realmRoles": ["user"],
        "credentials": [{"type": "password", "value": PASSWORD}],
    } for n in numbers]
    call("POST", f"{REALM_ADMIN}/partialImport", admin_token(), {"ifResourceExists": "SKIP", "users": users})


def open_account(number):
    token = login("fincore", CLIENT, username(number), PASSWORD)
    try:
        account = call("GET", f"{GATEWAY}/account/my", token)
    except urllib.error.HTTPError as error:
        if error.code != 404:
            raise
        # opening an account does need an email address
        token_with_email = login("fincore", CLIENT, username(number), PASSWORD, scope="email")
        account = call("POST", f"{GATEWAY}/account", token_with_email, {"currency": "KZT"})
    call("POST", f"{GATEWAY}/account/my/balance", token, {"amount": 100000, "currencyType": "KZT"})
    return {"token": token, "account": account["result"]["accountNumber"]}


def main():
    started = time.time()
    create_client()
    with ThreadPoolExecutor(8) as pool:
        batches = [range(i, min(i + 50, USERS)) for i in range(0, USERS, 50)]
        list(pool.map(import_users, batches))
        print(f"{USERS} users in Keycloak after {time.time() - started:.0f} s, opening their accounts...")
        users = list(pool.map(open_account, range(USERS)))

    target = Path(__file__).with_name("users.json")
    target.write_text(json.dumps(users))
    print(f"Done in {time.time() - started:.0f} s: {target}")


if __name__ == "__main__":
    try:
        main()
    except urllib.error.HTTPError as error:
        sys.exit(f"{error.url} answered {error.code}: {error.read().decode()}")
    except urllib.error.URLError as error:
        sys.exit(f"Can't reach {KEYCLOAK} or {GATEWAY}: {error.reason}")
