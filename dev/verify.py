"""Exercise the isolated preview with real MySQL, AgentGate, MCP and DeepSeek."""
import json
import os
import sys
import uuid
from datetime import date, timedelta
from pathlib import Path

import httpx

site = os.getenv("PARTS_WEB_URL", "http://127.0.0.1:3001")
gate = os.getenv("PARTS_GATE_URL", "http://127.0.0.1:18081")
root_path = Path(__file__).resolve().parents[1]
env_file = root_path / ".env"
settings = dict(line.split("=", 1) for line in env_file.read_text(encoding="utf-8").splitlines()
                if line and not line.startswith("#") and "=" in line) if env_file.exists() else {}
if settings:
    site = os.getenv("PARTS_WEB_URL", f"http://127.0.0.1:{settings.get('PARTS_WEB_PORT', '3001')}")
    gate = os.getenv("PARTS_GATE_URL", f"http://127.0.0.1:{settings.get('PARTS_GATE_PORT', '18081')}")
admin = os.getenv("AG_ADMIN") or settings.get("AG_ADMIN")
if not admin:
    raise SystemExit("Provide AG_ADMIN in the process environment or the local .env file.")
os.umask(0o077)
client = httpx.Client(timeout=120, trust_env=False)
suffix = uuid.uuid4().hex[:8]
next_week = (date.today() + timedelta(days=10)).isoformat()


def expect(response, code=200):
    if response.status_code != code:
        try:
            details = response.json().get("message", "")
        except ValueError:
            details = ""
        raise AssertionError(f"{response.request.method} {response.request.url.path}: {response.status_code} != {code} {details}")
    return response.json()


def manage(data):
    return expect(client.post(gate+"/admin/identity", json=data, headers={"Authorization":"Bearer "+admin}))


def identity(role):
    uid = "parts_" + role + "_" + uuid.uuid4().hex[:12]
    name = {"warehouse": "仓库管理员", "buyer": "采购员", "supervisor": "采购主管", "sysadmin":"权限管理员"}[role]
    manage({"action": "create", "id": uid, "name": name, "role": role})
    credential = manage({"action": "issue", "id": uid, "days": 1})["secret"]
    result=expect(client.post(gate+"/identity/login",headers={"X-ERP-User":uid,"Authorization":"Bearer "+credential}))
    return {"Authorization":"Bearer "+result["session"]},uid


tools=["part_search","part_query","part_page","inventory_warning","inventory_page","inventory_get","replenishment_suggest"]
role_tools = {
    "warehouse": tools + ["pr_submissions", "pr_receipt", "pr_preview"],
    "buyer": tools + ["quote_compare", "po_preview"],
    "supervisor": tools + ["approval_inbox", "quote_compare"],
    "sysadmin": [],
}
for role in ["warehouse","buyer","supervisor","sysadmin"]:
    manage({"action":"role","id":role,"tenant":"parts","tools":role_tools[role]})
wh, warehouse_id=identity("warehouse")
buyer,buyer_id=identity("buyer")
supervisor,_=identity("supervisor")
root=site+"/erp-api/v1"


def post(user,path,data,key=None,code=200):
    return expect(client.post(root+path,json=data,headers={**user,"Idempotency-Key":key or uuid.uuid4().hex}),code)


def get(user,path,code=200):
    return expect(client.get(root+path,headers=user),code)


name="前轮刹车片"+suffix
part=post(wh,"/parts",{"partCode":"BP-"+suffix,"name":name,"unit":"件","spec":"陶瓷","category":"制动","referencePrice":"35.00","warning":50,"target":100,"initial":45})
pid=part["id"]
line=lambda q,price="35.00": {"partId":pid,"quantity":q,"unitPrice":price}
find_stock=lambda: next(x for x in get(wh,"/inventory") if x["id"]==pid)
post(wh,"/sales-issues",{"reference":"S-"+suffix,"lines":[line(15)]})
post(wh,"/sales-issues",{"lines":[line(31)]},code=422)
assert find_stock()["currentQuantity"]==30 and find_stock()["suggestedQty"]==70
assert len(get(wh,f"/inventory/{pid}/ledger"))==2

supplier=post(buyer,"/suppliers",{"code":"C-"+suffix,"name":"远行配件 "+suffix})
post(buyer,f"/suppliers/{supplier['id']}/quotes",{"partId":pid,"unitPrice":"32.00","leadDays":4,"quotedOn":date.today().isoformat()})
get(wh,"/quotes",403)

# Verify the real AgentGate -> FastMCP -> Java read path and model chat.
mcp=expect(client.post(gate+"/mcp",headers=wh,json={"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"part_search","arguments":{"name":name}}}))
assert part["partCode"] in json.dumps(mcp,ensure_ascii=False)
if "--permissions" in sys.argv:
    # Isolated tenant only. Ensure both policies are restored even on failure.
    from concurrent.futures import ThreadPoolExecutor
    sysadmin,_=identity("sysadmin")
    get(wh,"/permissions",403)
    def policy(role):
        return next(r for r in get(sysadmin,"/permissions") if r["role"]==role)
    def save(row,permissions,code=200):
        return post(sysadmin,"/permissions",{"role":row["role"],"revision":row["revision"],"permissions":permissions},code=code)
    def tool(user,name,args):
        return client.post(gate+"/mcp",headers=user,json={"jsonrpc":"2.0","id":1,"method":"tools/call",
            "params":{"name":name,"arguments":args}})
    def allowed(user,name="inventory_get",args=None):
        body=expect(tool(user,name,{"id":pid} if args is None else args))
        result=body["result"]
        if result.get("isError"):
            assert "权限" in result["content"][0]["text"]
            return False
        assert json.loads(result["content"][0]["text"])["code"]==200
        return True
    for name_,params in zip(tools,[{"name":name},{"id":pid},{},{},{},{"id":pid},{"part_id":pid}]):
        assert allowed(wh,name_,params),name_
    original=policy("warehouse")
    grants=original["permissions"]
    assert "inventory" in grants
    save(original,grants+["approve"],422)
    changed=save(original,[x for x in grants if x!="inventory"])
    try:
        save(original,grants,409)
        get(wh,"/inventory",403)
        get(wh,f"/inventory/{pid}/ledger",403)
        assert get(wh,"/dashboard")["warnings"] is None
        assert allowed(wh,"part_query",{"id":pid})
        assert not allowed(wh)
        assert not allowed(wh,"replenishment_suggest",{"part_id":pid})
        with ThreadPoolExecutor(8) as pool:
            assert list(pool.map(allowed,[wh,buyer]*12))==[False,True]*12
    finally:
        save(changed,grants)
    assert allowed(wh)
    assert find_stock()["currentQuantity"]==30
    try:
        manage({"action":"role","id":"warehouse","tenant":"parts","tools":[t for t in role_tools["warehouse"] if t!="inventory_get"]})
        expect(tool(wh,"inventory_get",{"id":pid}),403)
        assert find_stock()["currentQuantity"]==30
    finally:
        manage({"action":"role","id":"warehouse","tenant":"parts","tools":role_tools["warehouse"]})
    assert allowed(wh)
    print("POLICY PASS: 7 base queries, ERP revoke/restore, 24 mixed calls, stale edit, AI-only denial and restore",flush=True)
if "--skip-model" not in sys.argv:
    chat=client.post(site+"/api/chat/stream",headers=wh,json={
        "user_id":warehouse_id,"thread_id":uuid.uuid4().hex,
        "message":f"调用 part_search 查询精确物料名称 {name}。使用工具结果，输出第一条记录的名称和 partCode。"
    })
    assert chat.status_code==200 and "event: error" not in chat.text, f"model stream status={chat.status_code}"
    events=[block.split("\ndata: ",1) for block in chat.text.replace("\r\n","\n").split("\n\n") if "\ndata: " in block]
    answer="".join(json.loads(data).get("content","") for event,data in events if event=="event: token")
    assert any(event=="event: tool_result" and part["partCode"] in data for event,data in events),"model did not retrieve MySQL part"
    assert "event: done" in chat.text and part["partCode"] in answer and name in answer,"model answer mismatch"
    print("MODEL PASS: DeepSeek streamed exact new MySQL part name and code through AgentGate and FastMCP",flush=True)

proposal={"action":"SUBMIT_PR","payload":{"reason":"自动化联调补货","dueDate":next_week,"lines":[line(70)]}}
def mcp_data(actor, name, **params):
    response=expect(client.post(gate+"/mcp",headers=actor,json={
        "jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":name,"arguments":params}}))
    result=response["result"]
    assert not result.get("isError"),name
    value=json.loads(result["content"][0]["text"])
    assert value["code"]==200,(name,value.get("message"))
    return value["data"]


for actor,role in [(wh,"warehouse"),(buyer,"buyer"),(supervisor,"supervisor")]:
    listing=expect(client.post(gate+"/mcp",headers=actor,json={
        "jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}))
    assert {x["name"] for x in listing["result"]["tools"]}==set(role_tools[role])
for forbidden in ("approval_inbox","po_preview","confirm","assistant-approve"):
    expect(client.post(gate+"/mcp",headers=wh,json={"jsonrpc":"2.0","id":1,"method":"tools/call",
        "params":{"name":forbidden,"arguments":{}}}),403)
post(wh,"/previews",proposal,code=404)
def model_tools(actor, uid, prompt, required):
    # Real streamed chat. No tool names in the prompts, no browser card callbacks.
    response = client.post(site+"/api/chat/stream", headers=actor, json={
        "user_id":uid, "thread_id":uuid.uuid4().hex, "message":prompt})
    assert response.status_code == 200 and "event: done" in response.text
    assert "event: error" not in response.text and "event: interrupt" not in response.text
    selected = []
    results = {}
    for block in response.text.replace("\r\n","\n").split("\n\n"):
        if not block.startswith("event: tool_result\ndata: "):
            continue
        event = json.loads(block.split("\ndata: ",1)[1])
        tool = event["name"]
        selected.append(tool)
        if tool in required:
            try:
                # LangChain also emits a Python repr of a list of MCP text blocks.
                raw = event["content"]
                if raw.startswith("["):
                    import ast
                    raw = ast.literal_eval(raw)[0]["text"]
                value = json.loads(raw)
            except (ValueError, SyntaxError, KeyError, TypeError, IndexError):
                continue
            if isinstance(value, dict) and value.get("code")==200:
                results[tool] = value["data"]
    print("DeepSeek selected:", ", ".join(selected), flush=True)
    assert set(required)<=set(results), set(required)-set(results)
    return results


before_ids=mcp_data(wh,"pr_submissions")
if "--model-tiers" in sys.argv:
    assert "--skip-model" not in sys.argv
    selected = model_tools(wh, warehouse_id,
        f"物料 {name} 的 ID 是 {pid}。请先查当前库存和建议补货量，再实际生成一份临时采购申请预览，"
        f"补货70件，单价35元，原因库存补货，需求日期{next_week}。只返回预览编号和金额，不提交。",
        ["replenishment_suggest","pr_preview"])
    draft = selected["pr_preview"]
    assert draft["id"] and float(draft["summary"]["total"])==2450
    assert draft["summary"]["lines"][0]["partId"]==pid
    assert mcp_data(wh,"pr_submissions")==before_ids
    print("MODEL PR PASS: temporary preview, no submission",flush=True)
preview=mcp_data(wh,"pr_preview",reason="自动化联调补货",due_date=next_week,lines=[line(70)])
assert mcp_data(wh,"pr_submissions")==before_ids
confirm=f"/previews/{preview['id']}/confirm"
post(wh,confirm,{},code=422)
if "--permissions" in sys.argv:
    original=policy("warehouse")
    changed=save(original,[x for x in original["permissions"] if x!="request"])
    try:
        post(wh,confirm,{"confirmed":True},code=403)
        assert not allowed(wh,"pr_preview",{"reason":"test","due_date":next_week,"lines":[line(1)]})
    finally:
        save(changed,original["permissions"])
post(buyer,confirm,{"confirmed":True},code=403)
pr=post(wh,confirm,{"confirmed":True},key="pr-"+suffix)
assert post(wh,confirm,{"confirmed":True},key="again-"+suffix)["id"]==pr["id"]
path=f"/requisitions/{pr['id']}"
post(wh,path+"/approve",{"version":pr["version"]},code=403)
post(wh,path+"/assistant-approve",{"version":pr["version"]},code=403)
get(wh,"/requisitions/approval-inbox",403)
get(supervisor,path+"/submission-status",403)
assert get(wh,path+"/submission-status")["status"]=="PENDING"
assert pr["id"] in get(wh,"/requisitions/my-submissions")
assert pr["id"] not in get(supervisor,"/requisitions/my-submissions")
assert any(row["id"]==pr["id"] for row in get(supervisor,"/requisitions/approval-inbox"))
if "--permissions" in sys.argv:
    original=policy("supervisor")
    changed=save(original,[x for x in original["permissions"] if x!="approve"])
    try:
        get(supervisor,"/requisitions/approval-inbox",403)
        post(supervisor,path+"/assistant-approve",{"version":pr["version"]},code=403)
        post(supervisor,path+"/approve",{"version":pr["version"]},code=403)
        assert get(wh,path+"/submission-status")["status"]=="PENDING"
    finally:
        save(changed,original["permissions"])
    print("APPROVAL PASS: denied both approval paths while disabled, PR unchanged",flush=True)
assert mcp_data(wh,"pr_receipt",pr_id=pr["id"])["status"]=="PENDING"
assert any(x["id"]==pr["id"] for x in mcp_data(supervisor,"approval_inbox"))
before_review=pr["version"]
post(supervisor,path+"/assistant-approve",{"version":before_review},code=422)
pr=post(supervisor,path+"/assistant-approve",{"confirmed":True,"version":before_review,"note":"库存与预算已核对"})
assert get(wh,path+"/submission-status")=={"id":pr["id"],"status":"APPROVED","decisionNote":"库存与预算已核对"}
assert all(row["id"]!=pr["id"] for row in get(supervisor,"/requisitions/approval-inbox"))
post(supervisor,path+"/assistant-approve",{"confirmed":True,"version":before_review},code=409)
assert any(event["source"]=="assistant" and event["action"]=="approve"
           for event in get(supervisor,path+"/history"))
assert get(buyer,path+"/comparison")[0]["eligible"]
order={"prId":pr["id"],"version":pr["version"],"supplierId":supplier["id"],
       "deliveryDate":next_week,"lines":[line(70,"32.00")]}
post(buyer,path+"/order",{**order,"lines":[line(71,"32.00")]},code=422)
assert mcp_data(buyer,"quote_compare",pr_id=pr["id"])["choices"][0]["eligible"]
if "--model-tiers" in sys.argv:
    selected = model_tools(buyer, buyer_id,
        f"已批准的采购申请编号 {pr['id']}，版本 {pr['version']}。先查本申请的供应商比价，"
        f"再按供应商 {supplier['id']}、物料 {pid}、70件、单价32元、交货日期{next_week}实际生成临时订单预览。"
        "只返回预览编号和金额，不提交订单。", ["quote_compare","po_preview"])
    draft = selected["po_preview"]
    assert draft["id"] and float(draft["summary"]["total"])==2240
    assert draft["summary"]["prId"]==pr["id"]
    assert mcp_data(wh,"pr_receipt",pr_id=pr["id"])["status"]=="APPROVED"
    print("MODEL PO PASS: temporary preview, PR remains approved",flush=True)
poreview=mcp_data(buyer,"po_preview",pr_id=pr["id"],version=pr["version"],supplier_id=supplier["id"],
    delivery_date=next_week,lines=order["lines"])
assert mcp_data(wh,"pr_receipt",pr_id=pr["id"])["status"]=="APPROVED"
print("MCP PASS: role discovery, 11 reads + 2 previews, no commit tool, explicit confirmation and ownership",flush=True)
po=post(buyer,f"/previews/{poreview['id']}/confirm",{"confirmed":True})
post(buyer,path+"/order",order,code=409)
url=f"/orders/{po['id']}"
post(wh,url+"/receipts",{"version":po["version"],"reference":"EARLY","lines":[line(1)]},code=409)
po=post(buyer,url+"/recheck",{"version":po["version"]})
po=post(buyer,url+"/place",{"version":po["version"],"reference":"EXT-"+suffix})
assert find_stock()["confirmedOpenQty"]==0
po=post(buyer,url+"/supplier-confirm",{"version":po["version"],"promisedDate":next_week})
assert find_stock()["confirmedOpenQty"]==70
receipt={"version":po["version"],"reference":"R1-"+suffix,"lines":[line(30)]}
first=post(wh,url+"/receipts",receipt,key="r1-"+suffix)
assert post(wh,url+"/receipts",receipt,key="r1-"+suffix)["id"]==first["id"]
assert find_stock()["currentQuantity"]==60 and find_stock()["confirmedOpenQty"]==40
receipt={"version":first["order"]["version"],"reference":"R2-"+suffix,"lines":[line(40)]}
finished=post(wh,url+"/receipts",receipt)
assert finished["order"]["status"]=="COMPLETED"
assert find_stock()["currentQuantity"]==100 and find_stock()["confirmedOpenQty"]==0
assert len(get(wh,f"/inventory/{pid}/ledger"))==4
assert any(e["source"]=="assistant" for e in get(buyer,url+"/history"))
assert "total" not in next(x for x in get(wh,"/orders") if x["id"]==po["id"])
print("BUSINESS PASS: 45 -> 30 -> 60 -> 100; purchase 70, receipts 30 + 40; replay, oversell and RBAC checked",flush=True)


# A new application is approved, frozen on re-review, and revises the same PO.
from concurrent.futures import ThreadPoolExecutor

pr=post(wh,"/requisitions",{"submit":True,"reason":"重审测试","dueDate":next_week,"lines":[line(10)]})
prpath=f"/requisitions/{pr['id']}"
pr=post(supervisor,prpath+"/approve",{"version":pr["version"]})
params={"supplierId":supplier["id"],"deliveryDate":next_week,"lines":[line(10,"32.00")]}
po=post(buyer,prpath+"/order",{**params,"version":pr["version"]})
popath=f"/orders/{po['id']}"
po=post(buyer,popath+"/return-for-approval",{"version":po["version"],"note":"调整批准数量"})
pr=next(x for x in get(wh,"/requisitions") if x["id"]==pr["id"])
pr=post(wh,prpath+"/submit",{"version":pr["version"],"reason":"调整为十二件","dueDate":next_week,"lines":[line(12)]})
pr=post(supervisor,prpath+"/approve",{"version":pr["version"]})
po2=post(buyer,popath+"/revise",{**params,"lines":[line(12,"32.00")],
    "version":po["version"],"prVersion":pr["version"]})
assert po2["id"]==po["id"] and po2["prRevision"]==2
po2=post(buyer,popath+"/recheck",{"version":po2["version"],"note":"演示订单，为新增订货需求"})
po2=post(buyer,popath+"/place",{"version":po2["version"],"reference":"REVIEW-"+suffix})
po2=post(buyer,popath+"/supplier-confirm",{"version":po2["version"],"promisedDate":next_week})
partial=post(wh,popath+"/receipts",{"version":po2["version"],"reference":"PARTIAL-"+suffix,"lines":[line(3)]})
closed=post(buyer,popath+"/close",{"version":partial["order"]["version"],"note":"供应商取消余量","reference":"CANCEL-"+suffix})
assert closed["status"]=="CLOSED" and find_stock()["confirmedOpenQty"]==0 and find_stock()["currentQuantity"]==103

def competing_issue(_):
    return client.post(root+"/sales-issues",headers={**wh,"Idempotency-Key":uuid.uuid4().hex},json={"lines":[line(80)]}).status_code
with ThreadPoolExecutor(2) as pool:
    assert sorted(pool.map(competing_issue,range(2)))==[200,422]
assert find_stock()["currentQuantity"]==23
assert find_stock()["suggestedQty"]==77
print("EDGE PASS: reapproval preserves the PO; close releases unreceived quantity; concurrent 80/80 sale allows one",flush=True)

temporary, temp_user=identity("warehouse")
assert get(temporary,"/profile")["role"]=="warehouse"
state=expect(client.get(gate+"/admin/identity",headers={"Authorization":"Bearer "+admin}))
cid=next(item["id"] for item in state["credentials"] if item["user_id"]==temp_user)
manage({"action":"revoke","id":cid})
get(temporary,"/profile",401)
expect(client.post(gate+"/mcp",headers=temporary,json={"jsonrpc":"2.0","id":1,"method":"ping"}),401)
print("IDENTITY PASS: first Java and MCP requests after revocation return 401",flush=True)
