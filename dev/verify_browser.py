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
        if os.getenv("TEST_REAL_CHAT"):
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
            tab.reload()
            def ask(page,text):
                page.get_by_label("采购问题").fill(text)
                page.get_by_text("发送",exact=True).click()
            ask(tab,f"请用 part_search 查询 {name}，物料 ID {part['id']}，再查补货建议，生成采购申请卡片，补 70 件。")
            tab.get_by_text("编辑申请方案").click(timeout=120000)
            tab.get_by_text("确认",exact=True).click()
            with tab.expect_response("**/confirm") as response:
                tab.get_by_text("确认提交").click()
            req=response.value.json()
            assert req["status"]=="PENDING"
            number="PR-%05d"%req["id"]
            ask(supervisor,"现在有哪些需要批准的 PR？")
            supervisor.get_by_text("审核 "+number,exact=True).click()
            supervisor.get_by_label("审批意见").fill("授权联调已核对")
            supervisor.get_by_text("确认批准",exact=True).click()
            supervisor.get_by_text(number+" 已批准。",exact=True).wait_for()
            warehouse.reload()
            warehouse.get_by_text("采购助手",exact=True).first.click()
            receipt=warehouse.get_by_label("提交回执 "+number)
            receipt.get_by_text("查看最新状态").click()
            receipt.get_by_text("审批意见：授权联调已核对").wait_for()
            print("PASS real model PR, supervisor approval, cross-page receipt",number)
        tab.locator(".erp-account summary").click()
        with tab.expect_response("**/identity/logout") as result:
            tab.get_by_text("退出登录").click()
        assert result.value.ok
        assert status(warehouse,"profile")==401
        print("PASS shared logout")
    browser.close()
