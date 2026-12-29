"""Operation-bound decisions, price reconciliation and irreversible call boundaries."""
import json
from pathlib import Path
import sys
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch
from uuid import uuid4

sys.path.insert(0, str(Path(__file__).resolve().parents[3]))
from deployment import acceptance, business
from deployment.common import Problem, canonical, digest


class Decisions(unittest.TestCase):
    def setUp(self):
        self.cfg = SimpleNamespace(id="preview", identity={"tag":"v5.5.0","payload":"d"*64},
            models={"native-model":"flash","playground-model":"pro","channel":"remote-a"},
            member={"user-id":"smoke","group":"lab"},standing={})
        self.prior = dict(operationId="old")
        self.inputs = business.plan(self.cfg,self.prior,None,True)["inputTemplate"]
        self.inputs["acceptance"]["authorized"] = True

    def test_explicit_authority_is_exact_and_never_carries_forward(self):
        check = lambda doc: business.plan(self.cfg,self.prior,doc,True)
        self.assertTrue(check(self.inputs)["ready"])
        for change in (dict(deploymentId="other"),dict(sourceOperationId="new"),
                       dict(targetPayload="wrong"),dict(wallet={"fund":"1"})):
            with self.subTest(change=change), self.assertRaises(Problem):
                check(dict(self.inputs, **change))
        for change in (dict(authorized=1),dict(userId="other"),dict(group="admin"),
                       dict(channel="commercial"),dict(requests=[]),dict(authorized=False)):
            with self.assertRaisesRegex(Problem,"CALL_AUTHORIZATION"):
                check(dict(self.inputs,acceptance=dict(self.inputs["acceptance"],**change)))
        op = dict(inputs=self.inputs, inputSha256=digest(canonical(self.inputs)),policy=business.policies(self.cfg))
        business.check_decisions(op,None,self.cfg)
        with self.assertRaisesRegex(Problem,"INPUT_DRIFT"):
            business.check_decisions(op,dict(self.inputs,sourceOperationId="changed"),self.cfg)

    def test_legacy_prices_must_be_explicit_and_cover_only_the_old_checks(self):
        batch = dict(common={},checks={"demo":dict(unitPrice=20)})
        required = business.plan(self.cfg,self.prior,None,False,batch)
        self.assertFalse(required["ready"])
        doc = required["inputTemplate"]
        for price in [0,"0","0.0000001","9007199254.740992","1e4",None]:
            doc["batchChecks"]["pricesUsd"]["demo"] = price
            with self.assertRaisesRegex(Problem,"BATCH_PRICE"):
                business.plan(self.cfg,self.prior,doc,False,batch)
        doc["batchChecks"]["pricesUsd"]["demo"] = "0.000001"
        self.assertTrue(business.plan(self.cfg,self.prior,doc,False,batch)["ready"])
        batch["checks"]["demo"]["unitPrice"] = 99
        with self.assertRaisesRegex(Problem,"BATCH_PRICE_SCOPE"):
            business.plan(self.cfg,self.prior,doc,False,batch)

    def test_save_response_loss_and_live_activation(self):
        old = dict(common={},checks={"x":{"unitPriceUsd":"","label":"fixed"}})
        op = dict(batchShape=business.shape(old),inputs={"batchChecks":{"pricesUsd":{"x":"0.000001"}}})
        view = {"saved":{"configuration":old,"fingerprint":"old"},"effective":{"fingerprint":"old"}}
        actions = []
        def api(svc, path, body=None, **kw):
            if path.endswith("catalog"):
                return {"checks":[{"checkId":"x","unitPriceUsd":"0.000001"}]}
            if kw.get("method")=="PUT":
                actions.append("save")
                self.assertEqual(body["expectedFingerprint"],"old")
                view["saved"]={"configuration":body["configuration"],"fingerprint":"new"}
                raise TimeoutError
            if path.endswith(":activate"):
                self.assertEqual(body["expectedFingerprint"],"new")
                actions.append("activate")
                view["effective"]=view["saved"]
            return view
        with patch.object(business,"api",api):
            with self.assertRaises(TimeoutError):
                business.apply_prices(None,op,Mock())
            business.apply_prices(None,op,Mock())
            business.apply_prices(None,op,Mock())
        self.assertEqual(actions,["save","activate"])
        self.assertEqual(view["saved"]["configuration"]["checks"]["x"]["label"],"fixed")
        with self.assertRaisesRegex(Problem,"BATCH_EFFECTIVE"):
            business.check_catalog(view, {"checks":[dict(checkId="x",unitPriceUsd="1")]})

    def test_send_intent_survives_client_death_and_no_receipt_never_replays(self):
        state = {"keyId":"123","calls":{}}
        selection = self.inputs["acceptance"]
        svc = Mock()
        svc.request.side_effect = KeyboardInterrupt
        args = (svc,selection,state,selection["requests"][0],"2025-01-01T00:00:00Z",Mock(),"login","personal")
        with self.assertRaises(KeyboardInterrupt):
            acceptance.call(*args)
        self.assertEqual(state["calls"]["native"]["status"],"sent_or_unknown")
        with patch.object(acceptance,"wait_for",lambda fn,_:fn()), \
             patch.object(acceptance,"api",return_value={"rows":[]}):
            with self.assertRaisesRegex(Problem,"BUSINESS_EVIDENCE"):
                acceptance.call(*args)
        self.assertEqual(1,svc.request.call_count)
        self.assertNotIn("personal",json.dumps(state))
        with patch.object(acceptance,"wait_for",lambda fn,_:fn()), \
             patch.object(acceptance,"api",return_value={"rows":[dict(call=dict(entrypoint="native"))]*2}):
            with self.assertRaisesRegex(Problem,"CALL_AMBIGUOUS"):
                acceptance.call(*args)
        self.assertEqual(1,svc.request.call_count)

    def test_resume_exact_completed_receipt_and_reject_wrong_identity(self):
        selection=self.inputs["acceptance"]
        state=dict(keyId="id",calls={"native":dict(status="sent_or_unknown")},upstream={"flash":"out"},
                   definitionRevision=1)
        row=dict(entrypoint="native",userId="smoke",consumptionKeyId="id",requestedApiProvider="remote-a",
                 actualApiProvider="remote-a",app="chat",model="flash",upstreamModel="out",upstreamRequestModel="out",
                 appliedDefinitionRevision=1,provider="a",workerId="1",startedAt=10,finishedAt=20,outcome="completed",
                 gatewayStatus=200,upstreamStatus=200,writeFailed=False,submitted=True,terminalWritten=True,
                 receiptVerified=True,streaming=False,tokens={"input":1,"output":2},messageId="mid")
        line=dict(callId=str(uuid4()),debitStatus="observation_only",debitedUsd="0",call=row)
        request=selection["requests"][0]
        since="1970-01-01T00:00:00Z"
        for change in (dict(userId="notme"),dict(receiptVerified=False),dict(consumptionKeyId="replaced"),
                       dict(actualApiProvider="remote-b"),dict(terminalWritten=False)):
            with self.assertRaisesRegex(Problem,"CALL_MISMATCH"):
                acceptance.verify_row(dict(line,call=dict(row,**change)), request,selection,state,since)
        with patch.object(acceptance,"api",return_value={"rows":[line]}) as api:
            for _ in range(2):
                self.assertEqual(line["callId"],acceptance.call(None,selection,state,request,since,Mock(),"",""))
            self.assertEqual(api.call_count,1)

    def test_worker_sample_at_limit_cannot_prove_complete_inventory(self):
        rows=[dict(workerId=str(i),workerGroupId="java",endpointManagerId="runtime-websocket") for i in range(1000)]
        def api(_,path,data):
            if path.endswith(":preview"):
                return dict(workers=rows,sampledCount=len(rows),unreadableCount=0)
            self.assertLessEqual(len(data),100)
            state="connected" if path.endswith("network-observe") else "held-hot"
            return {"statesByWorkerId":dict.fromkeys(data,state)}
        with patch.object(business,"api",api):
            summary=business.standing(None,{"java":950})
            self.assertEqual("sample_limit",summary["java"]["coverage"])
            rows[-1]["workerId"]="replacement"
            with self.assertRaisesRegex(Problem,"WORKER_DRIFT"):
                business.standing(None,{"java":950},summary)


if __name__=="__main__":
    unittest.main()
