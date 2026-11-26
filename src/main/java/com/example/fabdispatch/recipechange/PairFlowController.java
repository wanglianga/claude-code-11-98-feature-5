package com.example.fabdispatch.recipechange;

import com.example.fabdispatch.common.Actor;
import com.example.fabdispatch.common.ActorContext;
import com.example.fabdispatch.common.ApiException;
import com.example.fabdispatch.common.RequireRoles;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Feature-5 执行侧：成对工序/指令查询、成对选择组合、调度确认撤回、
 * 机台接收/开工/完工、模拟端脚本、人工核实、场景工厂。
 */
@Tag(name = "11-成对绑定/指令撤回与设备确认")
@RestController
public class PairFlowController {

    private final PairFlowService pairFlow;
    private final RecipeScenarioService scenarios;

    public PairFlowController(PairFlowService pairFlow, RecipeScenarioService scenarios) {
        this.pairFlow = pairFlow;
        this.scenarios = scenarios;
    }

    // ------------------------------------------------------------ 成对工序/总览

    @Operation(summary = "成对工序列表（可按 orderNo/lotNo 过滤）")
    @GetMapping("/api/pairs")
    public List<Map<String, Object>> pairs(@RequestParam(required = false) String orderNo,
                                           @RequestParam(required = false) String lotNo) {
        return pairFlow.listPairs(orderNo, lotNo);
    }

    @Operation(summary = "成对工序详情：指令、绑定世代、唯一可开工命令、阻塞原因")
    @GetMapping("/api/pairs/{pairNo}")
    public Map<String, Object> pair(@PathVariable String pairNo) {
        return pairFlow.pairView(pairNo);
    }

    @Operation(summary = "样例 L 对比：继续当前 A vs 换 B 的加工分钟/指令变更数/生效订单")
    @GetMapping("/api/pair-comparison")
    public Map<String, Object> comparison(@RequestParam(required = false) String orderNo,
                                          @RequestParam(required = false) String lotNo,
                                          @RequestParam(required = false, defaultValue = "B") String combo) {
        return pairFlow.comparison(orderNo, lotNo, combo);
    }

    @Operation(summary = "订单配方执行总览：边界/唯一可开工命令/待核实项/交付记录")
    @GetMapping("/api/orders/{orderNo}/recipe-overview")
    public Map<String, Object> overview(@PathVariable String orderNo) {
        return pairFlow.orderOverview(orderNo);
    }

    @Operation(summary = "成对放行：在清洗首步未开工前为该对选择另一批准+授权组合")
    @RequireRoles({"ENGINEER", "SCHEDULER", "ADMIN"})
    @PostMapping("/api/pairs/{pairNo}/select-combo")
    public Map<String, Object> selectCombo(@PathVariable String pairNo,
                                           @RequestBody(required = false) PairFlowService.SelectComboRequest req) {
        return pairFlow.selectCombo(pairNo, req, ActorContext.require());
    }

    // ------------------------------------------------------------ 改绑单

    @Operation(summary = "改绑/撤回单列表")
    @GetMapping("/api/changeovers")
    public List<Map<String, Object>> changeovers(@RequestParam(required = false) String status) {
        return pairFlow.listChangeovers(status);
    }

    @Operation(summary = "改绑单详情（含旧/新指令号清单）")
    @GetMapping("/api/changeovers/{changeoverNo}")
    public Map<String, Object> changeover(@PathVariable String changeoverNo) {
        return pairFlow.getChangeover(changeoverNo);
    }

    @Operation(summary = "调度员整单确认撤回：逐条调用设备模拟撤回，各自独立事务")
    @RequireRoles({"SCHEDULER", "ADMIN"})
    @PostMapping("/api/changeovers/{changeoverNo}/withdraw-all")
    public List<Map<String, Object>> withdrawAll(@PathVariable String changeoverNo,
                                                 @RequestBody(required = false) Map<String, String> body) {
        Actor actor = ActorContext.require();
        String reason = body == null ? "调度员确认撤回旧组合指令" : body.get("reason");
        Map<String, Object> cov = pairFlow.getChangeover(changeoverNo);
        @SuppressWarnings("unchecked")
        List<String> olds = (List<String>) cov.get("oldInstructionNos");
        List<Map<String, Object>> results = new ArrayList<>();
        for (String cmd : olds) {
            try {
                results.add(pairFlow.withdrawInstruction(cmd, reason, actor));
            } catch (ApiException e) {
                results.add(Map.of("instructionNo", cmd, "errorCode", e.getCode(), "message", e.getMessage()));
            }
        }
        return results;
    }

    // ------------------------------------------------------------ 指令与设备调用流程

    @Operation(summary = "查询某对工序的全部指令（含不可变组合快照与履历号）")
    @GetMapping("/api/instructions")
    public List<Map<String, Object>> instructions(@RequestParam String pairNo) {
        return pairFlow.listInstructions(pairNo);
    }

    @Operation(summary = "指令详情")
    @GetMapping("/api/instructions/{instructionNo}")
    public Map<String, Object> instruction(@PathVariable String instructionNo) {
        return pairFlow.instructionView(instructionNo);
    }

    @Operation(summary = "调度员确认撤回单条旧指令；设备模拟返回成功或结果未知(202)")
    @RequireRoles({"SCHEDULER", "ADMIN"})
    @PostMapping("/api/instructions/{instructionNo}/withdraw")
    public ResponseEntity<Map<String, Object>> withdraw(@PathVariable String instructionNo,
                                                         @RequestBody(required = false) Map<String, String> body) {
        String reason = body == null ? "调度员确认撤回" : body.get("reason");
        Map<String, Object> r = pairFlow.withdrawInstruction(instructionNo, reason, ActorContext.require());
        boolean unknown = Boolean.TRUE.equals(r.get("withdrawUnknown"));
        return ResponseEntity.status(unknown ? 202 : 200).body(r);
    }

    @Operation(summary = "机台接收确认：ISSUED -> RECEIVED_NOT_STARTED（重传 duplicate=true）")
    @RequireRoles({"EQUIPMENT", "ADMIN"})
    @PostMapping("/api/instructions/{instructionNo}/receive")
    public Map<String, Object> receive(@PathVariable String instructionNo,
                                       @RequestBody(required = false) Map<String, String> body) {
        String equipmentNo = body == null ? null : body.get("equipmentNo");
        return pairFlow.receive(instructionNo, equipmentNo, ActorContext.require());
    }

    @Operation(summary = "机台开工：RECEIVED_NOT_STARTED -> STARTED；清洗开工即锁定配对组合")
    @RequireRoles({"EQUIPMENT", "ADMIN"})
    @PostMapping("/api/instructions/{instructionNo}/start")
    public Map<String, Object> start(@PathVariable String instructionNo,
                                     @RequestBody(required = false) PairFlowService.StartRequest req) {
        return pairFlow.start(instructionNo, req, ActorContext.require());
    }

    @Operation(summary = "机台完工：清洗完=>可开漂洗；漂洗完=>成对 DONE，全部完成生成交付记录")
    @RequireRoles({"EQUIPMENT", "ADMIN"})
    @PostMapping("/api/instructions/{instructionNo}/complete")
    public Map<String, Object> complete(@PathVariable String instructionNo,
                                        @RequestBody(required = false) PairFlowService.CompleteRequest req) {
        return pairFlow.complete(instructionNo, req, ActorContext.require());
    }

    @Operation(summary = "设备模拟端脚本：NORMAL / UNKNOWN_ON_WITHDRAW / DROP_ON_WITHDRAW（网络中断）")
    @RequireRoles({"EQUIPMENT", "ADMIN"})
    @PostMapping("/api/sim/instructions/{instructionNo}/script")
    public Map<String, Object> simScript(@PathVariable String instructionNo,
                                         @RequestBody Map<String, String> body) {
        return pairFlow.setSimScript(instructionNo, body == null ? null : body.get("withdrawScript"));
    }

    // ------------------------------------------------------------ 人工核实

    @Operation(summary = "待人工核实项（撤回未知/网络中断）")
    @GetMapping("/api/manual-checks")
    public List<Map<String, Object>> manualChecks(@RequestParam(required = false) String status) {
        return pairFlow.manualChecks(status);
    }

    @Operation(summary = "人工核实结论：OLD_WITHDRAWN / OLD_STILL_ACTIVE / OLD_STARTED")
    @RequireRoles({"ENGINEER", "SCHEDULER", "ADMIN"})
    @PostMapping("/api/manual-checks/{checkNo}/resolve")
    public Map<String, Object> resolveManual(@PathVariable String checkNo,
                                             @RequestBody PairFlowService.ManualResolveRequest req) {
        return pairFlow.resolveManualCheck(checkNo, req, ActorContext.require());
    }

    // ------------------------------------------------------------ 场景工厂（演示/验证造数）

    @Operation(summary = "订单交付记录列表（每对实际采用组合与加工分钟）")
    @GetMapping("/api/deliveries")
    public List<Map<String, Object>> deliveries() {
        return pairFlow.listDeliveries();
    }

    @Operation(summary = "构造清洗-漂洗成对工序场景（可重复，单号在响应中返回）")
    @RequireRoles({"SCHEDULER", "ADMIN"})
    @PostMapping("/api/recipe-scenarios/clean-pairs")
    public Map<String, Object> scenario(@RequestBody(required = false) RecipeScenarioService.ScenarioRequest req) {
        return scenarios.createCleanPairScenario(req, ActorContext.require());
    }
}
