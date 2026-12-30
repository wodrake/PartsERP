"""Run only on an isolated test tenant with demo accounts, toggles warehouse inventory."""
import json
import os
import uuid
from pathlib import Path
from playwright.sync_api import sync_playwright

site = os.environ.get("PARTS_WEB_URL", "http://127.0.0.1:3001")
accounts = json.loads(Path(os.environ["PARTS_TEST_ACCOUNTS"]).read_text(encoding="utf-8"))

def login(role, path):
    page = browser.new_context().new_page()
    page.set_default_timeout(12000)
    page.goto(site + path)
    page.locator('[name=user]').fill(accounts[role]["user"])
    page.locator('[name=credential]').fill(accounts[role]["credential"])
    with page.expect_response("**/identity/login") as response:
        page.get_by_text("进入工作台").click()
    result = response.value
    assert result.status == 200, result.status
    page.locator(".erp-account").wait_for()
    assert not page.evaluate("sessionStorage.getItem('erp.bearer')")
    assert any(k["name"]=="erp_session" and k["httpOnly"] and k["sameSite"]=="Strict" for k in page.context.cookies())
    return page

def status(page,path):
    return page.evaluate('''async path=>(await fetch("/erp-api/v1/"+path,{
      headers:{"X-ERP-Binding":sessionStorage.getItem("erp.binding")}})).status''',path)

with sync_playwright() as pw:
    browser = pw.chromium.launch(channel=os.getenv("CHROME_CHANNEL","chrome"))
    warehouse = login("warehouse","/parts-erp")
    assert status(warehouse,"inventory")==200
    assert status(warehouse,"permissions")==403
    assert warehouse.context.request.post(site+"/identity/logout",headers={"Origin":"https://foreign.invalid"}).status==403
    assert status(warehouse,"inventory")==200
    if os.getenv("ERP_ONLY"):
        warehouse.get_by_text("库存与补货",exact=True).first.wait_for()
        print("PASS ERP login and inventory without Python")
    else:
        tab=warehouse.context.new_page()
        tab.goto(site+"/")
        tab.locator(".erp-account").wait_for()
        assert status(tab,"profile")==200
        print("PASS shared HttpOnly session across tabs")
        supervisor=login("supervisor","/")
        assert status(supervisor,"requisitions/approval-inbox")==200
        assert status(tab,"requisitions/approval-inbox")==403
        admin=login("sysadmin","/parts-erp")
        def toggle():
            admin.get_by_label("仓库管理员 · 查询库存与补货建议").click()
            with admin.expect_response("**/erp-api/v1/permissions") as update:
                admin.get_by_text("保存仓库管理员权限").click()
            assert update.value.status==200,update.value.status
        toggle()
        try:
            assert status(warehouse,"inventory")==403
            assert status(tab,"inventory")==403
            assert status(supervisor,"inventory")==200
        finally:
            toggle()
        assert status(tab,"inventory")==200
        print("PASS revoke and restore business permission via admin UI, same session")
        if os.getenv("TEST_REAL_CHAT") or os.getenv("TEST_CARD_FLOW"):
            name="制动片"+uuid.uuid4().hex[:7]
            part=tab.evaluate("""async name=>{
                const r=await fetch("/erp-api/v1/parts",{method:"POST",
                    headers:{"X-ERP-Binding":sessionStorage.getItem("erp.binding"),
                      "Idempotency-Key":crypto.randomUUID(),"Content-Type":"application/json"},
                    body:JSON.stringify({partCode:name,name,unit:"件",spec:"陶瓷",category:"制动",
                      referencePrice:"35.00",warning:50,target:100,initial:30})});
                if(!r.ok)throw Error("create part "+r.status);
                return await r.json();
            }""",name)
            if os.getenv("TEST_CARD_FLOW"):
                # Only replace the chat stream. Session, gateway, tools, Java and databases stay real.
                def reply(page, action):
                    content="PARTS_ACTION "+json.dumps(action)
                    stream="event: token\ndata: "+json.dumps({"content":content})+"\n\n"
                    page.route("**/api/chat/stream",lambda route:route.fulfill(
                        status=200,content_type="text/event-stream",body=stream))
                reply(tab,{"action":"SUBMIT_PR","lines":[{"partId":part["id"],"quantity":70}],"reason":"库存补货"})
                reply(supervisor,{"action":"LIST_PENDING_APPROVALS"})
            buyer=login("buyer","/")
            buyer.evaluate("""async part=>{
              const save=async(path,body)=>{
                const r=await fetch("/erp-api/v1"+path,{method:"POST",headers:{"X-ERP-Binding":sessionStorage.getItem("erp.binding"),
                   "Idempotency-Key":crypto.randomUUID(),"Content-Type":"application/json"},body:JSON.stringify(body)});
                if(!r.ok)throw Error("fixture "+r.status);
                return await r.json();
              };
              const supplier=await save("/suppliers",{code:"S"+part.id,name:"Test "+part.id});
              await save("/suppliers/"+supplier.id+"/quotes",{partId:part.id,unitPrice:"32",leadDays:1,quotedOn:new Date().toISOString().slice(0,10)});
            }""",part)
            tab.reload()
            def ask(page,text):
                page.get_by_label("采购问题").fill(text)
                page.get_by_text("发送",exact=True).click()
            def rows(page, path):
                return page.evaluate("""async path=>{
                  const r=await fetch("/erp-api/v1/"+path,{headers:{"X-ERP-Binding":sessionStorage.getItem("erp.binding")}});
                  if(!r.ok)throw Error("read "+r.status);
                  return r.json();
                }""",path)
            before={r["id"] for r in rows(tab,"requisitions")}
            ask(tab,f"请查询 {name}，物料 ID {part['id']}，再查补货建议，生成采购申请卡片，补 70 件。")
            tab.get_by_text("编辑申请方案").click(timeout=120000)
            from datetime import date, timedelta
            tab.locator('[name="dueDate"]').fill((date.today()+timedelta(days=10)).isoformat())
            tab.get_by_text("确认",exact=True).click()
            tab.get_by_text("确认提交",exact=True).wait_for()
            assert {r["id"] for r in rows(tab,"requisitions")}==before
            with tab.expect_response("**/confirm") as response:
                tab.get_by_text("确认提交").click()
            req=response.value.json()
            assert req["status"]=="PENDING"
            number="PR-%05d"%req["id"]
            ask(supervisor,"现在有哪些需要批准的 PR？")
            supervisor.get_by_text("审核 "+number,exact=True).click()
            supervisor.get_by_label("审批意见").fill("授权联调已核对")
            assert rows(supervisor,"requisitions/"+str(req["id"]))["status"]=="PENDING"
            supervisor.get_by_text("确认批准",exact=True).click()
            supervisor.get_by_text(number+" 已批准。",exact=True).wait_for()
            warehouse.reload()
            warehouse.get_by_text("采购助手",exact=True).first.click()
            receipt=warehouse.get_by_label("提交回执 "+number)
            receipt.get_by_text("查看最新状态").click()
            receipt.get_by_text("审批意见：授权联调已核对").wait_for()
            if os.getenv("TEST_CARD_FLOW"):
                reply(buyer,{"action":"COMPARE_PR","prId":req["id"]})
            ask(buyer,f"请为已批准的 PR 编号 {req['id']} 比价，展示比价卡片，我自己确认。")
            buyer.get_by_text("编辑方案",exact=True).first.click(timeout=120000)
            buyer.get_by_text("确认",exact=True).click()
            buyer.get_by_text("确认提交",exact=True).wait_for()
            assert rows(buyer,"requisitions/"+str(req["id"]))["status"]=="APPROVED"
            assert not any(r["prId"]==req["id"] for r in rows(buyer,"orders"))
            with buyer.expect_response("**/confirm") as response:
                buyer.get_by_text("确认提交",exact=True).click()
            order=response.value.json()
            assert order["prId"]==req["id"] and order["status"]=="READY"
            print("PASS quote comparison, preview and buyer confirmation")
            print("PASS PR, supervisor approval, cross-page receipt",number,"fixture" if os.getenv("TEST_CARD_FLOW") else "live")
        tab.locator(".erp-account summary").click()
        with tab.expect_response("**/identity/logout") as result:
            tab.get_by_text("退出登录").click()
        assert result.value.ok
        assert status(warehouse,"profile")==401
        print("PASS shared logout")
    browser.close()
