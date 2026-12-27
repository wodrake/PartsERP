"""Create local PartsERP roles and users through AgentGate, never print credentials."""
import json
import os
import urllib.request
from pathlib import Path

root = Path(__file__).resolve().parents[1]
local = root / ".local"
os.umask(0o077)
local.mkdir(exist_ok=True)
target = local / "demo-accounts.json"
if target.exists():
    raise SystemExit("Demo accounts already saved in .local/demo-accounts.json.")
settings = dict(line.split("=", 1) for line in (root / ".env").read_text(encoding="utf-8").splitlines()
                if line and not line.startswith("#") and "=" in line)
gateway = f"http://127.0.0.1:{settings.get('PARTS_GATE_PORT', '18081')}"
tools = ["part_search", "part_query", "part_page", "inventory_warning", "inventory_page", "inventory_get", "replenishment_suggest"]


def manage(payload):
    request = urllib.request.Request(gateway + "/admin/identity", data=json.dumps(payload).encode(),
                                     headers={"Authorization": "Bearer " + settings["AG_ADMIN"],
                                              "Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=15) as response:
        return json.load(response)


accounts = {}
for role in ("warehouse", "buyer", "supervisor", "sysadmin"):
    manage({"action": "role", "id": role, "tenant": "parts", "tools": tools if role != "sysadmin" else []})
    if role == "sysadmin":
        continue
    uid = "demo_" + role
    manage({"action": "create", "id": uid, "name": "Demo " + role, "role": role})
    secret = manage({"action": "issue", "id": uid, "days": 7})["secret"]
    accounts[role] = {"user": uid, "credential": secret}
    with target.open("w", encoding="utf-8") as output:
        json.dump(accounts, output, ensure_ascii=False, indent=2)
print("Created warehouse, buyer and supervisor accounts in .local/demo-accounts.json.")
