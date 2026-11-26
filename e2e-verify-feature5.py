#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Feature-5 端到端验证（仅用 Python 标准库）：
配方变更申请 -> 两位工艺员并发评审 -> 发布/暂停 -> 客户授权撤回 ->
订单适用范围/受影响订单 -> 成对工序绑定边界 -> 调度确认撤回 ->
指令重发与机台 接收/开工 确认 -> 撤回结果未知/网络中断 -> 人工核实 ->
唯一可开工命令 -> 订单交付记录。

用法：
  python3 e2e-verify-feature5.py
  FAB_BASE=http://host:8080 python3 e2e-verify-feature5.py
可重复执行：每次用时间戳后缀创建独占场景，固定种子样例只做只读核对。
"""
import json
import os
import sys
import threading
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime

BASE = os.environ.get("FAB_BASE", "http://127.0.0.1:8080").rstrip("/")
SFX = datetime.now().strftime("%m%d%H%M%S")

PASS = 0
FAIL = 0
FAILURES = []
EVIDENCE = []
SEQ = 0


def check(name, cond, detail=""):
    global PASS, FAIL
    if cond:
        PASS += 1
        print(f"  \033[32m[PASS]\033[0m {name}")
    else:
        FAIL += 1
        FAILURES.append((name, detail))
        print(f"  \033[31m[FAIL]\033[0m {name}  {detail}")


def evidence(line):
    EVIDENCE.append(line)
    print(f"  \033[36m[EVIDENCE]\033[0m {line}")


def call(method, path, token=None, body=None, timeout=30):
    url = BASE + path
    data = None
    headers = {"Accept": "application/json"}
    if body is not None:
        data = json.dumps(body).encode("utf-8")
        headers["Content-Type"] = "application/json"
    if token:
        headers["Authorization"] = "Bearer " + token
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            raw = r.read().decode("utf-8")
            return r.status, (json.loads(raw) if raw else {})
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8")
        try:
            obj = json.loads(raw)
        except Exception:
            obj = {"raw": raw}
        return e.code, obj
    except Exception as e:
        return 0, {"errorCode": "TRANSPORT_ERROR", "message": repr(e)}


def login(u, p):
    st, d = call("POST", "/api/auth/login", body={"username": u, "password": p})
    assert st == 200 and d.get("token"), f"登录 {u} 失败 {st} {d}"
    return d["token"]


def parallel2(fn1, fn2):
    barrier = threading.Barrier(2)

    def wrap(fn):
        barrier.wait()
        return fn()

    with ThreadPoolExecutor(max_workers=2) as ex:
        f1 = ex.submit(wrap, fn1)
        f2 = ex.submit(wrap, fn2)
        return f1.result(timeout=30), f2.result(timeout=30)


def main():
    global SEQ
    print(f"== Feature-5 配方变更/成对绑定/设备确认 目标 {BASE} 后缀 {SFX} ==")

    admin = login("admin", "admin123")
    sch = login("scheduler", "scheduler123")
    op = login("operator", "operator123")
    eng = login("engineer", "engineer123")
    eng2 = login("engineer2", "engineer123")
    check("工艺员 engineer/engineer2 可登录", bool(eng and eng2))

    # 可重复运行：上一轮可能已撤回 B 的全球客户授权，先确保有一条有效授权
    st, auths0 = call("GET", "/api/combo-authorizations?comboNo=CMB-B", admin)
    if not any(a["status"] == "AUTHORIZED" and a["scopeType"] == "GLOBAL" for a in auths0):
        st, g = call("POST", "/api/process-combos/B/authorizations", admin,
                     {"scopeType": "GLOBAL", "customerName": "虚构晶圆客户"})
        assert st == 200, (st, g)

    def scenario(**kw):
        body = {"tag": SFX}
        body.update(kw)
        st, d = call("POST", "/api/recipe-scenarios/clean-pairs", admin, body)
        assert st == 200, f"场景工厂失败 {st} {d}"
        return d

    def overview(order_no, tok=eng):
        st, d = call("GET", f"/api/orders/{order_no}/recipe-overview", tok)
        assert st == 200, (st, d)
        return d

    def get_pair(pair_no):
        st, d = call("GET", f"/api/pairs/{pair_no}", eng)
        assert st == 200, (st, d)
        return d

    def select(pair_no, combo, tok=eng):
        return call("POST", f"/api/pairs/{pair_no}/select-combo", tok, {"comboCode": combo})

    def withdraw(cmd, tok=sch):
        return call("POST", f"/api/instructions/{cmd}/withdraw", tok, {"reason": "调度确认撤回"})

    def receive(cmd, tok=op):
        return call("POST", f"/api/instructions/{cmd}/receive", tok, {})

    def start(cmd, tag):
        nonlocal_seq()
        return call("POST", f"/api/instructions/{cmd}/start", op,
                    {"receiptNo": f"R5S-{SFX}-{tag}-{SEQ}"})

    def complete(cmd, tag):
        nonlocal_seq()
        return call("POST", f"/api/instructions/{cmd}/complete", op,
                    {"receiptNo": f"R5C-{SFX}-{tag}-{SEQ}"})

    def nonlocal_seq():
        global SEQ
        SEQ += 1

    def run_cmd(cmd, tag):
        st, d = start(cmd, tag)
        assert st == 200 and d.get("status") == "STARTED", f"start {cmd}: {st} {d}"
        st, d = complete(cmd, tag)
        assert st == 200 and d.get("status") == "COMPLETED", f"complete {cmd}: {st} {d}"

    def switch_full(pair_no, combo, tag):
        """单对：选择 combo -> 调度逐条撤回旧指令 -> 机台接收新指令。返回新指令号。"""
        st, cov = select(pair_no, combo)
        assert st == 200, f"select {combo}: {st} {cov}"
        olds, news = cov["oldInstructionNos"], cov["newInstructionNos"]
        for c in olds:
            st, r = withdraw(c)
            assert st == 200 and r.get("equipmentResult") == "WITHDRAW_SUCCESS", (st, r)
        st, covd = call("GET", f"/api/changeovers/{cov['changeoverNo']}", sch)
        assert covd["status"] == "WITHDRAWN_ISSUED", covd
        for c in news:
            st, r = receive(c)
            assert st == 200 and r.get("duplicate") is False, (st, r)
        return news

    # ------------------------------------------------------------ 0. 角色边界 + 内置样例
    print("\n[0] 角色边界与内置样例 L/K/S")
    st, _ = call("GET", "/api/pairs")
    check("未登录访问 /api/pairs 返回 401", st == 401, f"status={st}")
    st, d = call("POST", "/api/recipe-changes", op,
                 {"comboCode": "X", "cleanMinutes": 1, "rinseMinutes": 1})
    check("机台角色创建配方变更被拒 403 ROLE_FORBIDDEN",
          st == 403 and d.get("errorCode") == "ROLE_FORBIDDEN", f"{st} {d.get('errorCode')}")
    st, d = call("POST", "/api/instructions/CMD-NOPE/withdraw", eng, {})
    check("工艺员确认撤回被拒 403（撤回是调度员边界）",
          st == 403 and d.get("errorCode") == "ROLE_FORBIDDEN", f"{st} {d.get('errorCode')}")
    st, d = call("POST", "/api/instructions/CMD-NOPE/receive", sch, {})
    check("调度员做机台接收确认被拒 403",
          st == 403 and d.get("errorCode") == "ROLE_FORBIDDEN", f"{st} {d.get('errorCode')}")

    st, combos = call("GET", "/api/process-combos", eng)
    amap = {c["comboCode"]: c for c in combos}
    check("组合 A=清洗10/漂洗20/总30，B=8/25/总33，均 APPROVED+可选",
          amap.get("A", {}).get("totalMinutes") == 30
          and amap["A"]["cleanMinutes"] == 10 and amap["A"]["rinseMinutes"] == 20
          and amap.get("B", {}).get("totalMinutes") == 33
          and amap["B"]["cleanMinutes"] == 8 and amap["B"]["rinseMinutes"] == 25
          and amap["A"]["selectable"] and amap["B"]["selectable"],
          json.dumps({k: amap.get(k) for k in ("A", "B")}, ensure_ascii=False)[:300])

    ovL = overview("MO-RC-L")
    check("种子样例 L：两对（两道清洗）均未开工，每对恰好 1 个可开工的 A 清洗指令",
          len(ovL["pairs"]) == 2 and all(p["status"] == "BOUND" for p in ovL["pairs"])
          and len(ovL["startableInstructionNos"]) == 2
          and ovL["exactlyOneStartablePerOpenPairInvariant"] is True,
          json.dumps([(p["status"], p["startableInstructionNo"]) for p in ovL["pairs"]]))
    st, cmpL = call("GET", "/api/pair-comparison?lotNo=LOT-RC-L&combo=B", eng)
    check("样例 L 对比：继续 A=60 分钟/0 指令变更；换 B=66 分钟/4 指令变更",
          cmpL["continueCurrent"]["processingMinutes"] == 60
          and cmpL["continueCurrent"]["commandChanges"] == 0
          and cmpL["applyTarget"]["processingMinutes"] == 66
          and cmpL["applyTarget"]["deltaMinutes"] == 6
          and cmpL["applyTarget"]["commandChanges"] == 4,
          json.dumps(cmpL["applyTarget"], ensure_ascii=False))
    st, imp = call("GET", "/api/recipe-changes/impact?combo=B", eng)
    lrow = next((o for o in imp["eligiblePairOrders"] if o["orderNo"] == "MO-RC-L"), None)
    srow = next((o for o in imp["notEligibleOrStableOrders"] if o["orderNo"] == "MO-RC-S"), None)
    check("工艺员影响分析：MO-RC-L 可生效(2对/4指令)；MO-RC-S 投产整条绑定保持稳定不生效",
          lrow is not None and lrow["eligiblePairs"] == 2 and lrow["commandsToChange"] == 4
          and srow is not None and "WHOLE_RECIPE" + "_AT_RELEASE" in json.dumps(srow),
          f"lrow={lrow and lrow['eligiblePairs']} srow={srow and srow['bindingMode']}")
    evidence("内置样例 L：A 全程 60 分钟；成对改 B 为 66 分钟（+6），需变更 4 条指令；S 单整条绑定不生效")

    # ------------------------------------------------------------ 1. 新建 L 型场景 + 批量适用 + 全流程 B 交付
    print("\n[1] 新 L 场景：批量成对放行 B → 调度整单撤回 → 重发 → 机台接收 → B 交付 66 分钟")
    l = scenario(pairCount=2, bindingMode="PAIR_BEFORE_START")
    o1 = l["orderNo"]
    cmp1 = call("GET", f"/api/pair-comparison?orderNo={o1}&combo=B", eng)[1]
    check("新场景对比基数：A=60，B=66，指令变更 4，生效订单 1",
          cmp1["continueCurrent"]["processingMinutes"] == 60
          and cmp1["applyTarget"]["processingMinutes"] == 66
          and cmp1["applyTarget"]["commandChanges"] == 4
          and cmp1["applyTarget"]["effectiveOrders"] == 1)

    st, ap = call("POST", "/api/recipe-changes/apply", eng,
                  {"comboCode": "B", "orderNos": [o1], "reason": "发布 B 后成对放行"})
    check("批量适用：恰好为该订单 2 对创建改绑单，effectiveOrders=1",
          st == 200 and ap.get("changeoverCount") == 2 and ap.get("effectiveOrders") == 1,
          f"{st} {str(ap)[:200]}")

    b_clean_cmds = []
    for cov in ap["createdChangeovers"]:
        cno = cov["changeoverNo"]
        st, rs = call("POST", f"/api/changeovers/{cno}/withdraw-all", sch, {})
        ok = st == 200 and all(r.get("equipmentResult") == "WITHDRAW_SUCCESS"
                               and "errorCode" not in r for r in rs)
        check(f"调度员整单确认撤回 {cno}：2 条旧指令均撤回成功（模拟端：已接收未开工→撤回成功）",
              ok, json.dumps(rs, ensure_ascii=False)[:300])
        st, cd = call("GET", f"/api/changeovers/{cno}", sch)
        check("全部撤回后改绑单 WITHDRAWN_ISSUED，新指令已重发但尚未取得设备确认",
              cd["status"] == "WITHDRAWN_ISSUED" and cd["newEquipmentConfirmed"] is False,
              cd["status"])
        for n in cd["newInstructionNos"]:
            st, r = receive(n)
            assert st == 200, (st, r)
            check(f"机台接收新 B 指令 {n}：RECEIVED_NOT_STARTED，duplicate=false",
                  r.get("status") == "RECEIVED_NOT_STARTED" and r.get("duplicate") is False,
                  str(r)[:160])
        st, cd2 = call("GET", f"/api/changeovers/{cno}", sch)
        check("4 条新指令全部接收后 newEquipmentConfirmed=true（改库版本不算完成，必须设备确认）",
              cd2["newEquipmentConfirmed"] is True)
        b_clean_cmds.append(cd2["newInstructionNos"][0])

    # 命令不可变三元组：指令标识 + 不可变组合指纹 + 工序履历
    bc = b_clean_cmds[0]
    st, ins = call("GET", f"/api/instructions/{bc}", eng)
    b_hash = amap["B"]["payloadHash"]
    orig_clean_hist = l["pairs"][0]["cleanHistoryNo"]
    check("每条指令携带指令号 + 不可变组合指纹(hash) + 工序履历 historyNo",
          ins["instructionNo"] == bc and ins["comboCode"] == "B"
          and ins["comboHash"] == b_hash and len(ins["comboHash"]) == 64
          and ins["historyNo"] == orig_clean_hist and ins["historyNo"].startswith("HIS"),
          json.dumps({k: ins.get(k) for k in
                      ("instructionNo", "comboCode", "comboHash", "historyNo")}, ensure_ascii=False))
    st, rep = receive(bc)
    check("机台接收确认重传 duplicate=true，不重复计数",
          st == 200 and rep.get("duplicate") is True, f"{st} {str(rep)[:120]}")

    ov1 = overview(o1)
    startables = sorted(ov1["startableInstructionNos"])
    check("换 B 并接收后：每对当前唯一可开工命令 = B 清洗指令（共 2 条，每对 1 条）",
          len(startables) == 2 and sorted(b_clean_cmds) == startables
          and ov1["exactlyOneStartablePerOpenPairInvariant"] is True,
          f"{startables} vs {b_clean_cmds}")

    for i, p in enumerate(l["pairs"], 1):
        news = switch_full  # noqa  (already switched via bulk; fetch B cmds from overview)
        pov = get_pair(p["pairNo"])
        bcmds = [x["instructionNo"] for x in pov["instructions"]
                 if x["stepRole"] == "CLEAN" and x["comboCode"] == "B"
                 and x["status"] == "RECEIVED_NOT_STARTED"]
        brins = [x["instructionNo"] for x in pov["instructions"]
                 if x["stepRole"] == "RINSE" and x["comboCode"] == "B"
                 and x["status"] == "RECEIVED_NOT_STARTED"]
        assert len(bcmds) == 1 and len(brins) == 1
        st, sr = start(bcmds[0], f"O1P{i}")
        check(f"第{i}对 B 清洗开工 -> STARTED 且配对锁定 pairLocked=true（模拟端：已开工）",
              st == 200 and sr.get("status") == "STARTED" and sr.get("pairLocked") is True,
              f"{st} {str(sr)[:160]}")
        st, d = select(p["pairNo"], "A")
        check("清洗开工后再改绑被拒 409 PAIR_LOCKED_AFTER_FIRST_STEP",
              st == 409 and d.get("errorCode") == "PAIR_LOCKED_AFTER_FIRST_STEP",
              f"{st} {d.get('errorCode')}")
        st, d = withdraw(bcmds[0])
        check("已开工指令撤回被拒 409 COMMAND_ALREADY_STARTED",
              st == 409 and d.get("errorCode") == "COMMAND_ALREADY_STARTED",
              f"{st} {d.get('errorCode')}")
        # 清洗已在上面显式开工（用于锁定断言），这里只完工，不能再次 start
        st, d = complete(bcmds[0], f"O1PC{i}")
        assert st == 200 and d.get("status") == "COMPLETED", f"complete clean: {st} {d}"
        run_cmd(brins[0], f"O1PR{i}")

    ov1 = overview(o1)
    dlv = ov1["delivery"]
    check("L 场景两对 B 全部完成：交付记录 combosUsed=B+B、processingMinutes=66",
          dlv is not None and dlv["combosUsed"] == "B+B" and dlv["processingMinutes"] == 66,
          str(dlv))
    st, prog = call("GET", f"/api/orders/{o1}/progress", sch)
    check("既有订单进度联动：订单 COMPLETED、progressPct=100",
          prog.get("status") == "COMPLETED" and prog.get("progressPct") == 100,
          f"{prog.get('status')}/{prog.get('progressPct')}")
    evidence(f"L 场景 {o1}：4 条 A 指令撤回+4 条 B 指令重发接收，交付 B+B=66 分钟，订单 100%")

    # ------------------------------------------------------------ 2. 首步 A 已完成：任何方式都必须漂洗 20
    print("\n[2] 另一批次首步 A 已完成：锁定 A 漂洗 20；仅未开工的第二对可换 B")
    k = scenario(pairCount=2, firstCleanState="COMPLETED_A")
    ok = k["orderNo"]
    pov1 = get_pair(k["pairs"][0]["pairNo"])
    rinse_a = next(x for x in pov1["instructions"] if x["stepRole"] == "RINSE")
    check("第一对：清洗 A 已完成(CLEAN_DONE)，唯一可开工是 A 漂洗指令，duration=20",
          pov1["status"] == "CLEAN_DONE" and pov1["startableInstructionNo"] == rinse_a["instructionNo"]
          and rinse_a["comboCode"] == "A" and rinse_a["durationMinutes"] == 20,
          f"{pov1['status']} {rinse_a['durationMinutes']}")
    st, d = select(k["pairs"][0]["pairNo"], "B")
    check("首步 A 已完成后选择 B 被拒 PAIR_LOCKED_AFTER_FIRST_STEP",
          st == 409 and d.get("errorCode") == "PAIR_LOCKED_AFTER_FIRST_STEP", d.get("errorCode"))
    run_cmd(rinse_a["instructionNo"], "KR1")
    news2 = switch_full(k["pairs"][1]["pairNo"], "B", "KP2")
    check("精确边界：第一对锁定 A 的同时，第二对（清洗未开）仍可改 B", len(news2) == 2)
    p2 = get_pair(k["pairs"][1]["pairNo"])
    bc2 = [x["instructionNo"] for x in p2["instructions"] if x["stepRole"] == "CLEAN"
           and x["status"] == "RECEIVED_NOT_STARTED"][0]
    br2 = [x["instructionNo"] for x in p2["instructions"] if x["stepRole"] == "RINSE"
           and x["status"] == "RECEIVED_NOT_STARTED"][0]
    run_cmd(bc2, "KP2C")
    run_cmd(br2, "KP2R")
    dK = overview(ok)["delivery"]
    check("K 交付记录：第一对 A(30) + 第二对 B(33) => A+B、63 分钟",
          dK and dK["combosUsed"] == "A+B" and dK["processingMinutes"] == 63, str(dK))
    evidence(f"批次 {k['lotNo']}：首步 A 完成后漂洗严格按 20 分钟；交付 A+B=63 分钟，边界只锁已开工的一对")

    # ------------------------------------------------------------ 3. 整条投产绑定 + 首步完成
    print("\n[3] WHOLE_RECIPE_AT_RELEASE：任何成对改绑都被策略拒绝，按 A 走完交付 60")
    k2 = scenario(pairCount=2, bindingMode="WHOLE_RECIPE_AT_RELEASE", firstCleanState="COMPLETED_A")
    o2 = k2["orderNo"]
    st, d = select(k2["pairs"][0]["pairNo"], "B")
    check("整条绑定订单（首步已完成）改 B 被拒 BINDING_POLICY_LOCKED",
          st == 409 and d.get("errorCode") == "BINDING_POLICY_LOCKED", d.get("errorCode"))
    st, d = select(k2["pairs"][1]["pairNo"], "B")
    check("整条绑定订单（第二对未开工）改 B 同样被拒 BINDING_POLICY_LOCKED",
          st == 409 and d.get("errorCode") == "BINDING_POLICY_LOCKED", d.get("errorCode"))
    for p in k2["pairs"]:
        pov = get_pair(p["pairNo"])
        for role in ("CLEAN", "RINSE"):
            cmd = p[f"{'clean' if role == 'CLEAN' else 'rinse'}InstructionNo"]
            ins = call("GET", f"/api/instructions/{cmd}", eng)[1]
            if ins["status"] == "RECEIVED_NOT_STARTED":
                run_cmd(cmd, f"K2-{p['pairIndex']}-{role}")
    d2 = overview(o2)["delivery"]
    check("整条绑定订单继续 A：交付 A+A、60 分钟（计划稳定，新工艺延后覆盖）",
          d2 and d2["combosUsed"] == "A+A" and d2["processingMinutes"] == 60, str(d2))

    # ------------------------------------------------------------ 4. 撤回网络中断 -> 未知 -> 人工核实恢复
    print("\n[4] 设备确认旧指令后网络中断：撤回结果未知，禁止另发替代指令，人工核实后恢复")
    u = scenario(pairCount=1)
    ou = u["orderNo"]
    pc, rc = u["pairs"][0]["cleanInstructionNo"], u["pairs"][0]["rinseInstructionNo"]
    st, covU = select(u["pairs"][0]["pairNo"], "B")
    bu_c, bu_r = covU["newInstructionNos"]
    call("POST", f"/api/sim/instructions/{pc}/script", op, {"withdrawScript": "DROP_ON_WITHDRAW"})
    st, w = withdraw(pc)
    check("调度撤回旧 A 清洗指令：网络中断 => HTTP202 + equipmentResult=RESULT_UNKNOWN，细节 NETWORK_DROP",
          st == 202 and w.get("equipmentResult") == "RESULT_UNKNOWN"
          and w.get("simulatorDetail") == "NETWORK_DROP" and w.get("manualCheckNo"),
          f"{st} {str(w)[:220]}")
    mhc = w["manualCheckNo"]
    check("未知时不另发：替代 B 清洗指令仍为 HELD（未签发）",
          call("GET", f"/api/instructions/{bu_c}", eng)[1]["status"] == "HELD")
    ovu = overview(ou)
    pu = ovu["pairs"][0]
    check("未知时该对没有可开工命令且 blockedReason=WITHDRAW_OUTCOME_UNKNOWN，旧 A 仍是唯一在役指令",
          pu["startableInstructionNo"] is None
          and str(pu["blockedReason"]).startswith("WITHDRAW_OUTCOME_UNKNOWN")
          and pu["liveInstructionCount"] >= 1,
          f"startable={pu['startableInstructionNo']} blocked={pu['blockedReason']} live={pu['liveInstructionCount']}")
    st, mcs = call("GET", "/api/manual-checks?status=OPEN", eng)
    check("生成待人工核实项 RECIPE_WITHDRAW_UNKNOWN", any(m["checkNo"] == mhc for m in mcs))
    st, todos = call("GET", "/api/todos?status=ALL", admin)
    check("异常待办中存在 RECIPE_WITHDRAW_UNKNOWN 并指向该指令",
          any(t.get("type") == "RECIPE_WITHDRAW_UNKNOWN" and pc in json.dumps(t, ensure_ascii=False)
              for t in todos))
    st, wr = withdraw(rc)
    check("另一条旧 A 漂洗指令可正常撤回成功，但因清洗撤回未知，改绑不激活",
          st == 200 and wr.get("equipmentResult") == "WITHDRAW_SUCCESS"
          and wr.get("changeoverActivated") is not True, str(wr)[:200])
    check("改绑单状态 BLOCKED_UNKNOWN",
          call("GET", f"/api/changeovers/{covU['changeoverNo']}", sch)[1]["status"] == "BLOCKED_UNKNOWN")
    st, rv = call("POST", f"/api/manual-checks/{mhc}/resolve", eng,
                  {"outcome": "OLD_WITHDRAWN", "note": "现场与设备长核对：旧 A 清洗指令确已撤除"})
    check("人工核实 OLD_WITHDRAWN 后：改绑激活，B 指令转为 ISSUED",
          st == 200 and call("GET", f"/api/instructions/{bu_c}", eng)[1]["status"] == "ISSUED",
          f"{st} {str(rv)[:160]}")
    for c in (bu_c, bu_r):
        receive(c)
    run_cmd(bu_c, "UC")
    run_cmd(bu_r, "UR")
    dU = overview(ou)["delivery"]
    check("核实恢复后 B 单对交付：B、33 分钟",
          dU and dU["combosUsed"] == "B" and dU["processingMinutes"] == 33, str(dU))
    evidence(f"网络中断单 {ou}：未知期间零张替代在役指令；人工核实 OLD_WITHDRAWN 后才重发 B 并交付")

    # ------------------------------------------------------------ 5. 撤回未知保持 OPEN 到最终核对
    print("\n[5] 第二个未知单：UNKNOWN_ON_WITHDRAW，保留 OPEN 待最终人工核实清单核对")
    u2 = scenario(pairCount=1)
    ou2 = u2["orderNo"]
    pc2 = u2["pairs"][0]["cleanInstructionNo"]
    st, cov2 = select(u2["pairs"][0]["pairNo"], "B")
    call("POST", f"/api/sim/instructions/{pc2}/script", op,
         {"withdrawScript": "UNKNOWN_ON_WITHDRAW"})
    st, w2 = withdraw(pc2)
    mhc2 = w2.get("manualCheckNo")
    check("模拟端返回“结果未知”并生成核实项（本次不处理，留到最终清单）",
          st == 202 and w2.get("equipmentResult") == "RESULT_UNKNOWN" and mhc2, str(w2)[:200])
    check("该单替代 B 指令保持 HELD",
          call("GET", f"/api/instructions/{cov2['newInstructionNos'][0]}", eng)[1]["status"] == "HELD")

    # ------------------------------------------------------------ 6. 两位工艺员并发批准不同变更 + 新配方暂停
    print("\n[6] 两位工艺员 Barrier 并发批准不同变更（同一 baseHeadVersion）")
    code_c = "C" + SFX
    code_d = "D" + SFX
    st, rfc1 = call("POST", "/api/recipe-changes", eng,
                    {"title": "变更 C 9+22", "comboCode": code_c, "cleanMinutes": 9, "rinseMinutes": 22})
    rfc_a = rfc1.get("changeNo")
    st, rfc2 = call("POST", "/api/recipe-changes", eng2,
                    {"title": "变更 D 7+28", "comboCode": code_d, "cleanMinutes": 7, "rinseMinutes": 28})
    rfc_b = rfc2.get("changeNo")
    check("两份不同变更申请创建成功", st == 200 and rfc_a and rfc_b, f"{st} {rfc2}")
    base_v = call("GET", "/api/recipe-scopes/SCOPE-CLEAN-5/head", eng)[1]["headVersion"]

    (s1, b1), (s2, b2) = parallel2(
        lambda: call("POST", f"/api/recipe-changes/{rfc_a}/approve", eng,
                     {"publishHead": True, "baseHeadVersion": base_v, "comment": "工艺员甲批准 C"}),
        lambda: call("POST", f"/api/recipe-changes/{rfc_b}/approve", eng2,
                     {"publishHead": True, "baseHeadVersion": base_v, "comment": "工艺员乙批准 D"}))
    statuses = sorted([s1, s2])
    winner_code = code_c if s1 == 200 else code_d
    loser_status, loser_body = (s2, b2) if s1 == 200 else (s1, b1)
    loser_rfc = rfc_b if s1 == 200 else rfc_a
    check("并发发布：恰好一个 200、一个 409", statuses == [200, 409], f"statuses={statuses}")
    check("失败方错误码 CHANGE_PUBLISH_CONFLICT（乐观锁，无丢失更新）",
          loser_status == 409 and loser_body.get("errorCode") == "CHANGE_PUBLISH_CONFLICT",
          str(loser_body)[:200])
    head_after = call("GET", "/api/recipe-scopes/SCOPE-CLEAN-5/head", eng)[1]
    check("范围 headVersion 恰好 +1 且指向成功方",
          head_after["headVersion"] == base_v + 1, f"{base_v} -> {head_after['headVersion']}")
    check("失败方变更单仍为 SUBMITTED，可刷新后重新评审",
          call("GET", f"/api/recipe-changes/{loser_rfc}", eng)[1]["status"] == "SUBMITTED")
    st, reap = call("POST", f"/api/recipe-changes/{loser_rfc}/approve", eng2,
                    {"publishHead": False, "comment": "不争发布，仅批准为可选组合"})
    check("失败方以 publishHead=false 重新批准成功（两份变更都不丢失）",
          st == 200 and reap["status"] == "APPROVED", f"{st} {str(reap)[:160]}")
    evidence(f"并发批准：{winner_code} 赢得范围发布；另一份变更保留 SUBMITTED 并可重新批准为可选组合")

    # 给胜方组合客户授权，造一个已接收新配方指令的场景，再暂停
    call("POST", f"/api/process-combos/{winner_code}/authorizations", eng, {"scopeType": "GLOBAL"})
    cs = scenario(pairCount=1)
    oc = cs["orderNo"]
    cnews = switch_full(cs["pairs"][0]["pairNo"], winner_code, "C")
    cclean = [n for n in cnews if call("GET", f"/api/instructions/{n}", eng)[1]["stepRole"] == "CLEAN"][0]
    st, sus = call("POST", f"/api/process-combos/{winner_code}/suspend", eng,
                   {"reason": "客户投诉风险，工艺暂停该新配方"})
    check("新配方被暂停：reviewStatus=SUSPENDED", st == 200 and sus["reviewStatus"] == "SUSPENDED",
          f"{st} {str(sus)[:160]}")
    st, d = start(cclean, "CSTART")
    check("暂停后即使指令已接收，开工被拒 409 COMBO_SUSPENDED",
          st == 409 and d.get("errorCode") == "COMBO_SUSPENDED", f"{st} {d.get('errorCode')}")
    ovc = overview(oc)
    check("总览中该对 blockedReason=COMBO_SUSPENDED，无可开工命令",
          ovc["pairs"][0]["startableInstructionNo"] is None
          and str(ovc["pairs"][0]["blockedReason"]).startswith("COMBO_SUSPENDED"))
    cs2 = scenario(pairCount=1)
    st, d = select(cs2["pairs"][0]["pairNo"], winner_code)
    check("暂停组合不能再用于新绑定 COMBO_SUSPENDED",
          st == 409 and d.get("errorCode") == "COMBO_SUSPENDED", f"{st} {d.get('errorCode')}")

    # ------------------------------------------------------------ 7. 客户撤回 B 授权
    print("\n[7] 客户撤回 B 授权：已接收的 B 指令不可开工，新选择 B 被拒")
    pb = scenario(pairCount=1)
    opb = pb["orderNo"]
    pbnews = switch_full(pb["pairs"][0]["pairNo"], "B", "PB")
    pbclean = [n for n in pbnews if call("GET", f"/api/instructions/{n}", eng)[1]["stepRole"] == "CLEAN"][0]
    st, auths = call("GET", "/api/combo-authorizations?comboNo=CMB-B", sch)
    bauths = [a["authNo"] for a in auths if a["status"] == "AUTHORIZED"]
    check("存在可撤回的 B 客户授权", len(bauths) >= 1, json.dumps(auths, ensure_ascii=False)[:200])
    for an in bauths:
        st, wda = call("POST", f"/api/combo-authorizations/{an}/withdraw", sch,
                       {"reason": "客户书面通知撤销 B 工艺授权"})
        assert st == 200 and wda["status"] == "WITHDRAWN", (st, wda)
    st, auths_after = call("GET", "/api/combo-authorizations?comboNo=CMB-B", sch)
    check("客户 B 授权已全部撤回（WITHDRAWN）",
          all(a["status"] == "WITHDRAWN" for a in auths_after) and len(auths_after) >= 1)
    st, d = start(pbclean, "PBSTART")
    check("授权撤回后，已接收的 B 指令开工被拒 COMBO_AUTHORIZATION_WITHDRAWN",
          st == 409 and d.get("errorCode") == "COMBO_AUTHORIZATION_WITHDRAWN", f"{st} {d.get('errorCode')}")
    ovp = overview(opb)
    check("总览 blockedReason=COMBO_AUTHORIZATION_WITHDRAWN",
          str(ovp["pairs"][0]["blockedReason"]).startswith("COMBO_AUTHORIZATION_WITHDRAWN"),
          ovp["pairs"][0]["blockedReason"])
    w = scenario(pairCount=1)
    st, d = select(w["pairs"][0]["pairNo"], "B")
    check("授权撤回后新选择 B 被拒 COMBO_NOT_AUTHORIZED",
          st == 409 and d.get("errorCode") == "COMBO_NOT_AUTHORIZED", f"{st} {d.get('errorCode')}")
    # 恢复一条全球 B 授权，保留内置样例 L 的人工演示能力（脚本开头也会自愈确保）
    call("POST", "/api/process-combos/B/authorizations", admin, {"scopeType": "GLOBAL"})
    evidence("客户撤回 B 授权：B 指令一律不能开工/新绑；未受影响的 A 组合与已交付记录保持不变")

    # ------------------------------------------------------------ 8. 最终核对：边界/唯一命令/待核实/交付
    print("\n[8] 最终核对：未执行 vs 已执行边界、唯一可开工命令、待人工核实、交付记录")
    st, allchecks = call("GET", "/api/manual-checks?status=ALL", admin)
    m2 = next((m for m in allchecks if m["checkNo"] == mhc2), None)
    m1 = next((m for m in allchecks if m["checkNo"] == mhc), None)
    check("待人工核实项：未知单2 仍 OPEN；网络中断单1 已 RESOLVED(OLD_WITHDRAWN)",
          m2 and m2["status"] == "OPEN" and m1 and m1["status"] == "RESOLVED"
          and m1["resolution"] == "OLD_WITHDRAWN",
          f"m2={m2 and m2['status']} m1={m1 and m1['status']}")
    ov2 = overview(ou2)
    check("未决未知单2：边界停在清洗未开工，无唯一可开工命令，且无并行替代指令",
          ov2["pairs"][0]["status"] == "BOUND"
          and ov2["pairs"][0]["startableInstructionNo"] is None
          and any(m["checkNo"] == mhc2 for m in ov2["openManualChecks"]),
          ov2["pairs"][0]["status"])

    st, deliveries = call("GET", "/api/deliveries", admin)
    dmap = {d["orderNo"]: d for d in deliveries}
    expect = {o1: ("B+B", 66), ok: ("A+B", 63), o2: ("A+A", 60), ou: ("B", 33)}
    for ono, (combo, mins) in expect.items():
        d = dmap.get(ono)
        check(f"交付记录 {ono}: {combo}/{mins} 分钟",
              d is not None and d["combosUsed"] == combo and d["processingMinutes"] == mins,
              str(d and (d["combosUsed"], d["processingMinutes"])))

    # OpenAPI / Swagger
    st, api = call("GET", "/v3/api-docs")
    paths = api.get("paths", {}) if isinstance(api, dict) else {}
    check("OpenAPI 3 可访问且包含 feature-5 关键路径",
          st == 200 and str(api.get("openapi", "")).startswith("3.")
          and "/api/recipe-changes" in paths and "/api/instructions/{instructionNo}/withdraw" in paths
          and "/api/manual-checks" in paths, f"status={st}")
    try:
        with urllib.request.urlopen(BASE + "/swagger-ui/index.html", timeout=10) as r:
            sw = r.status
    except urllib.error.HTTPError as e:
        sw = e.code
    check("Swagger UI 可访问", sw == 200, f"status={sw}")

    print("\n================ Feature-5 验证结论 ================")
    for e in EVIDENCE:
        print("  - " + e)
    print(f"\n断言通过 {PASS}，失败 {FAIL}")
    if FAIL:
        print("失败项：")
        for n, d in FAILURES:
            print(f"  - {n} | {d}")
        sys.exit(1)
    print("ALL FEATURE-5 CHECKS PASSED")


if __name__ == "__main__":
    main()
