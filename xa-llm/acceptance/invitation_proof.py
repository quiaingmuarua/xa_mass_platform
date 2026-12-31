"""Invited first use against the packaged server, real wallets, test identity providers and Java Hosts."""
from concurrent.futures import ThreadPoolExecutor
from decimal import Decimal
import json
import uuid

from archives import require
from operator_journey.browser import click

BASE = "/api/v1/llm"
LINKS = BASE + "/invitations"
JOIN = "/api/v1/projects/chat/invitations/"
ACCOUNTS = "/api/v1/credits/accounts/"


def verify_invitations(fixture, ui, run, http, policy, ready, *, fixed=False):
    def user(uid, role="member"):
        http("/api/v1/users", dict(userId=uid, displayName=uid.title(), role=role,
                                   projectIds=["chat"] if role == "agent" else ["messages"]))
        return http("/api/v1/users/"+uid+"/access-key", {})["accessKey"]

    def grant(uid, amount):
        http(ACCOUNTS+uid+"/adjustments", dict(kind="grant", requestId=str(uuid.uuid4()), amountPoints=amount,
                                               reason="isolated invitation test"))

    def funds(uid):
        return Decimal(http(ACCOUNTS+uid)["availablePoints"])

    for group, rate in (("intro", "1"), ("trial", "0")):
        policy(group=dict(id=group, name=group.title(), enabled=True, revision=0, description="",
                          recommended=False, chargeCredits=True, userConcurrency=4,
                          defaults={"general":"remote-b"},
                          channels={"remote-b":dict(scope="selected", models=["flash"], multiplier=rate)}))
    agent = user("promoter","agent")
    grant("promoter","100")
    require(not http(LINKS,key=agent)["options"],"Agent without offers could issue an invitation")
    offers = BASE+"/agents/promoter/offers"

    def permit(groups):
        http(offers, dict(revision=http(offers)["revision"], groups=groups))

    permit(["intro"])
    sponsor = ui.login(agent)
    click(sponsor,"邀请客户")
    dialog = sponsor.get_by_role("dialog",name="邀请客户")
    dialog.get_by_label("开放方案").select_option("intro")
    dialog.get_by_label("每位新客户赠送").fill("1")
    dialog.get_by_label("累计赠送预算").fill("3")
    dialog.get_by_label("累计开户人数上限").fill("5")
    click(dialog,"创建并启用")
    address = dialog.locator(".address code").inner_text()
    link = http(LINKS,key=agent)["invitation"]
    require(address == run.url+"/llm/invite#"+link["token"], "Agent invitation link is not the current public link")
    sponsor.context.close()
    require(funds("promoter")==100,"Creating an invitation reserved or sent funds")
    http(BASE+"/credits",key=agent,expected=403)
    direct = http(LINKS)
    option = next(x for x in direct["options"] if x["id"]=="trial")
    draft = dict(revision=0,group="trial",authorization=option["authorization"],giftPoints="0")
    http(LINKS,dict(draft,giftPoints="1"),expected=403)
    public = http(LINKS,draft)["invitation"]

    def first_use(invitation, provider, paid, *, defer_key=False):
        fixture.subject += 1
        ctx = ui.browser.new_context(viewport={"width":1360,"height":920}, locale="zh-CN")
        page = ctx.new_page()
        page.set_default_timeout(16000)
        fixture.intercept(page,run.url)
        page.goto(run.url+"/llm/invite#"+invitation["token"])
        click(page,"使用 "+provider+" 继续")
        page.get_by_label("显示名称").fill("Invited "+provider)
        require("#" not in page.url and "?" not in page.url,"Invitation or callback parameters remained in address bar")
        with page.expect_response(lambda r:r.url.endswith("/invitations/activate")) as activation:
            click(page,"确认开通")
        response=activation.value
        require(response.status==200,"Invited activation returned HTTP "+str(response.status))
        result=response.json()
        receipt=result["receipt"]
        uid=receipt["userId"]
        require(result["signedIn"] and receipt["giftPoints"]==("1" if paid else "0") and funds(uid)==int(paid),
                "First login or grant mismatch")
        profile=next(v for v in http("/api/v1/users") if v["userId"]==uid)
        require(profile["enabled"] and profile["role"]=="member" and profile["projectIds"]==["chat"]
                and profile["loginProviders"]==[provider.lower()] and not profile["hasAccessKey"],
                "Invited member gained unintended credentials or permissions")
        if defer_key:
            click(page,"稍后创建，进入工作台")
            page.wait_for_url(run.url+"/llm/")
            page.locator(".gateway main.llm").wait_for()
            ctx.close()
            for table in ("personal_keys", "usage_calls"):
                require(run.postgres.sql(f"SELECT count(*) FROM llm.{table} WHERE user_id='{uid}'").strip()=="0",
                        "Skipping first use unexpectedly created a Key or a call")
            return uid
        click(page,"创建第一把个人 Key")
        click(page,"签发并显示一次")
        click(page,"我已保存，继续试用")
        page.get_by_label("消息", exact=True).fill("isolated first-use proof")
        with page.expect_response(lambda r:r.url.endswith("/playground/messages")) as sent:
            click(page,"发送")
        require(sent.value.status==200,"First Playground call was rejected")
        page.get_by_role("link",name="查看本次调用").first.wait_for()
        if paid:
            # Keep another real way in, unlink the original provider, and attempt to collect again.
            click(page,"登录方式")
            click(page,"绑定 Google")
            click(page,"确认绑定")
            page.get_by_role("dialog",name="登录方式").get_by_text("Google · ",exact=False).first.wait_for()
            click(page,"关闭")
            status=page.evaluate("""async()=>{
              const login=await (await fetch('/api/v1/auth/session')).json();
              return (await fetch('/api/v1/me/identities/github',{method:'DELETE',
                  headers:{'X-XA-Login':login.instance,'X-XA-CSRF':login.csrf}})).status;
            }""")
            require(status==200,"Failed to unlink the original provider")
        ctx.close()
        sql=run.postgres.sql
        run.wait_for(lambda: sql("SELECT count(*) FROM llm.usage_calls WHERE user_id='"+uid+"' AND outcome='completed'").strip()=="1",
                     10,"first successful committed call")
        debit=Decimal(sql("SELECT coalesce(debited,0) FROM llm.usage_calls WHERE user_id='"+uid+"'").strip())/10**16
        spent=Decimal(sql("SELECT total_debited FROM llm.key_spend WHERE user_id='"+uid+"'").strip())/10**16
        require((debit>0)==paid and spent==debit and funds(uid)==int(paid)-debit,
                "First use did not reconcile with shared wallet and Key spend")
        owner=sql("SELECT agent_user_id FROM llm.customer_agents WHERE customer_user_id='"+uid+"'").strip()
        require(owner==("promoter" if paid else ""),"Wrong customer ownership")
        if paid:
            if fixed:
                require(debit==Decimal("0.20") and funds(uid)==Decimal("0.80"),"Fixed first-call debit mismatch")
            rows=http(BASE+"/customers/history?user="+uid,key=agent)["rows"]
            require(len(rows)==1 and Decimal(rows[0]["debitedPoints"])==debit and "balance" not in rows[0],
                    "Agent could not verify the customer's first usage")
        else:
            http(BASE+"/customers/history?user="+uid,key=agent,expected=404)
        return uid

    alice=first_use(link,"GitHub",True)
    require(funds("promoter")==99,"Agent grant was not posted exactly once")
    total=len(http("/api/v1/users"))
    ctx=ui.browser.new_context()
    duplicate=ctx.new_page()
    duplicate.set_default_timeout(15000)
    fixture.intercept(duplicate,run.url)
    duplicate.goto(address)
    click(duplicate,"使用 GitHub 继续")
    with duplicate.expect_response(lambda r:r.url.endswith("/invitations/activate")) as replay:
        click(duplicate,"确认开通")
    require(replay.value.status==409 and len(http("/api/v1/users"))==total and funds("promoter")==99,
            "Relinking a rewarded subject created another account or transfer")
    ctx.close()
    bob=first_use(public,"Google",False)
    first_use(public,"Google",False,defer_key=True)
    print("PASS deferred Key creation opens the model workspace without a Key or call",flush=True)
    require(funds("promoter")==99,"Direct invitation affected agent balance")
    print("PASS agent invitation and direct trial, verified identity, first Key and actual Playground settlement",flush=True)

    def application(uid, current=link):
        return dict(userId=uid,displayName=uid.title(),token=current["token"],
                    requestId=str(uuid.uuid4()),revision=current["revision"])

    def submit(key, body, expected=200):
        return http(JOIN+"activate",body,key=key,expected=expected)

    existing=user("prejoin")
    grant("prejoin","2.75")
    body=application("prejoin")
    result=submit(existing,body)
    require(submit(existing,body)==result and funds("prejoin")==Decimal("3.75") and funds("promoter")==98,
            "Duplicate request changed the original grant")
    require(http(JOIN+"status",dict(requestId=body["requestId"]),key=existing)==result["receipt"],
            "Original grant receipt not recoverable")
    require(set(http("/api/v1/me",key=existing)["projectIds"])=={"messages","chat"},"Previous Project grant lost")
    submit(existing,dict(body,displayName="Changed"),409)
    submit(existing,application("prejoin",public),409)
    candidates=[(user(uid),application(uid)) for uid in ("simone","simtwo")]

    def register(item):
        key, data=item
        status,_,_=run.management.gate.request("localhost","POST",JOIN+"activate",key,
                    headers={"Content-Type":"application/json"},body=json.dumps(data))
        return status

    with ThreadPoolExecutor(2) as pool:
        statuses=list(pool.map(register,candidates))
    require(sorted(statuses)==[200,409],"Last dollar of budget did not serialize")
    key, candidate=candidates[statuses.index(409)]
    current=http(LINKS,key=agent)["invitation"]
    require(current["enrolled"]==3 and current["grantedPoints"]=="3" and current["status"]=="budget"
            and funds("promoter")==97 and funds(candidate["userId"])==0
            and http("/api/v1/me",key=key)["projectIds"]==["messages"], "Rejected signup left partial state")
    summary=http(offers)["invitation"]
    require(summary==dict(enabled=True,enrolled=3,giftPoints="1",grantedPoints="3"),
            "Project manager saw the wrong totals or private link data")
    rotated=http(LINKS+"/rotate",{"revision":link["revision"]},key=agent)["invitation"]
    require(rotated["token"]!=link["token"] and rotated["grantedPoints"]=="3","Rotation reset totals")
    http(JOIN+"preview",dict(token=link["token"]),expected=404)
    edit=dict(group="intro",authorization=http(LINKS,key=agent)["options"][0]["authorization"],
              revision=rotated["revision"],giftPoints="1",maxEnrollments=3)
    capped=http(LINKS,edit,key=agent)["invitation"]
    require(capped["status"]=="full","Cumulative registration cap lost")
    open_link=http(LINKS,dict(edit,maxEnrollments=4,revision=capped["revision"]),key=agent)["invitation"]
    stale=application(candidate["userId"],open_link)
    unfunded=http(LINKS,dict(edit,maxEnrollments=4,revision=open_link["revision"],giftPoints="98"),key=agent)["invitation"]
    submit(key,stale,409)
    submit(key,application(candidate["userId"],unfunded),409)
    require(funds("promoter")==97 and funds(candidate["userId"])==0 and
            http(LINKS,key=agent)["invitation"]["enrolled"]==3,"Insufficient funds changed balances or enrollment")
    open_link=http(LINKS,dict(edit,maxEnrollments=4,revision=unfunded["revision"]),key=agent)["invitation"]
    stale=application(candidate["userId"],open_link)
    paused=http(LINKS+"/enabled",dict(revision=open_link["revision"],enabled=False),key=agent)["invitation"]
    submit(key,stale,409)
    renewed=http(LINKS+"/enabled",dict(revision=paused["revision"],enabled=True),key=agent)["invitation"]
    repeat=application(candidate["userId"],renewed)
    http("/api/v1/users/promoter/enabled",dict(enabled=False))
    submit(key,repeat,404)
    agent=http("/api/v1/users/promoter/access-key",{})["accessKey"]
    permit([])
    permit(["intro"])
    submit(key,application(candidate["userId"],renewed),409)
    require(funds("promoter")==97 and http(LINKS,key=agent)["invitation"]["status"]=="offer_changed",
            "Authorization replacement restored the old link")
    run.restart()
    run.wait_for(ready,60,"supply after invitation restart")
    require(funds("promoter")==97 and funds("prejoin")==Decimal("3.75") and funds(alice)>0 and funds(bob)==0
            and http(JOIN+"status",dict(requestId=body["requestId"]),key=existing)==result["receipt"],
            "Restart lost a balance or receipt")
    report = "/api/v1/credits/reconciliation"
    http(report, key=agent, expected=403)
    outgoing = http(report+"/promoter")["account"]["amounts"]
    scope = http(report)
    require(outgoing["sourcesPoints"]["transfer_out"]=="-3" and outgoing["discrepancyDays"]==0
            and scope["totals"]["sourcesPoints"]["transfer_in"]=="3"
            and scope["totals"]["sourcesPoints"]["transfer_out"]=="-3"
            and scope["discrepancies"]==0, "Wallet transfers or source receipts did not reconcile after restart")
    print("PASS repeat claims, existing account, concurrent last budget, link rotation, quotas, revoked offer and restart",flush=True)
