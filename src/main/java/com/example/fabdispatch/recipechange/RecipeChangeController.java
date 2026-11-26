package com.example.fabdispatch.recipechange;

import com.example.fabdispatch.common.ActorContext;
import com.example.fabdispatch.common.RequireRoles;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * Feature-5 工艺员侧：组合主数据、配方变更申请/评审放行、客户授权撤回、受影响订单。
 */
@Tag(name = "10-配方变更评审与适用范围")
@RestController
@RequestMapping("/api")
public class RecipeChangeController {

    private final RecipeChangeService changes;
    private final PairFlowService pairFlow;

    public RecipeChangeController(RecipeChangeService changes, PairFlowService pairFlow) {
        this.changes = changes;
        this.pairFlow = pairFlow;
    }

    // ------------------------------------------------------------ 组合

    @Operation(summary = "不可变工艺组合列表（含客户授权与是否可选）")
    @GetMapping("/process-combos")
    public List<Map<String, Object>> combos(@RequestParam(required = false) String scopeNo) {
        return changes.listCombos(scopeNo);
    }

    @Operation(summary = "组合详情")
    @GetMapping("/process-combos/{comboNo}")
    public Map<String, Object> combo(@PathVariable String comboNo) {
        return changes.getCombo(comboNo);
    }

    @Operation(summary = "暂停新配方/组合（暂停后不能新绑或开工）")
    @RequireRoles({"ENGINEER", "ADMIN"})
    @PostMapping("/process-combos/{comboNo}/suspend")
    public Map<String, Object> suspend(@PathVariable String comboNo,
                                       @RequestBody(required = false) Map<String, String> body) {
        return changes.suspend(comboNo, body == null ? null : body.get("reason"), ActorContext.require());
    }

    @Operation(summary = "恢复被暂停的组合")
    @RequireRoles({"ENGINEER", "ADMIN"})
    @PostMapping("/process-combos/{comboNo}/resume")
    public Map<String, Object> resume(@PathVariable String comboNo) {
        return changes.resume(comboNo, ActorContext.require());
    }

    @Operation(summary = "登记客户对某组合的使用授权（GLOBAL/PRODUCT/ORDER）")
    @RequireRoles({"ENGINEER", "SCHEDULER", "ADMIN"})
    @PostMapping("/process-combos/{comboNo}/authorizations")
    public Map<String, Object> grant(@PathVariable String comboNo,
                                     @RequestBody(required = false) RecipeChangeService.AuthRequest req) {
        return changes.grantAuthorization(comboNo, req, ActorContext.require());
    }

    @Operation(summary = "客户授权列表")
    @GetMapping("/combo-authorizations")
    public List<Map<String, Object>> auths(@RequestParam(required = false) String comboNo) {
        return changes.listAuthorizations(comboNo);
    }

    @Operation(summary = "客户撤回组合授权")
    @RequireRoles({"ENGINEER", "SCHEDULER", "ADMIN"})
    @PostMapping("/combo-authorizations/{authNo}/withdraw")
    public Map<String, Object> withdrawAuth(@PathVariable String authNo,
                                            @RequestBody(required = false) Map<String, String> body) {
        return changes.withdrawAuthorization(authNo, body == null ? null : body.get("reason"),
                ActorContext.require());
    }

    // ------------------------------------------------------------ 变更申请/评审

    @Operation(summary = "创建配方变更申请（新工艺组合的分钟数提案）")
    @RequireRoles({"ENGINEER", "ADMIN"})
    @PostMapping("/recipe-changes")
    public Map<String, Object> createChange(@RequestBody RecipeChangeService.ChangeRequest req) {
        return changes.createChange(req, ActorContext.require());
    }

    @Operation(summary = "变更申请列表")
    @GetMapping("/recipe-changes")
    public List<Map<String, Object>> listChanges(@RequestParam(required = false) String status) {
        return changes.listChanges(status);
    }

    @Operation(summary = "工艺员评审批准/放行（publishHead 并发发布需带 baseHeadVersion 乐观锁）")
    @RequireRoles({"ENGINEER", "ADMIN"})
    @PostMapping("/recipe-changes/{changeNo}/approve")
    public Map<String, Object> approve(@PathVariable String changeNo,
                                       @RequestBody(required = false) RecipeChangeService.ApproveRequest req) {
        return changes.approve(changeNo, req, ActorContext.require());
    }

    @Operation(summary = "工艺员驳回变更")
    @RequireRoles({"ENGINEER", "ADMIN"})
    @PostMapping("/recipe-changes/{changeNo}/reject")
    public Map<String, Object> reject(@PathVariable String changeNo,
                                      @RequestBody(required = false) Map<String, String> body) {
        return changes.reject(changeNo, body == null ? null : body.get("comment"), ActorContext.require());
    }

    @Operation(summary = "变更申请详情")
    @GetMapping("/recipe-changes/{changeNo}")
    public Map<String, Object> change(@PathVariable String changeNo) {
        return changes.getChange(changeNo);
    }

    @Operation(summary = "工艺员发布前查看受影响订单（可改绑对/稳定整条绑定订单/指令变更数/工时差）")
    @GetMapping("/recipe-changes/impact")
    public Map<String, Object> impact(@RequestParam String combo,
                                      @RequestParam(required = false) String scopeNo) {
        return changes.impact(combo, scopeNo);
    }

    @Operation(summary = "批量成对放行选择目标组合（为每个合格对创建撤回/改绑单）")
    @RequireRoles({"ENGINEER", "SCHEDULER", "ADMIN"})
    @PostMapping("/recipe-changes/apply")
    public Map<String, Object> apply(@RequestBody Map<String, Object> body) {
        return pairFlow.applyBulk(body, ActorContext.require());
    }

    @Operation(summary = "查询适用范围当前放行版本（并发批准乐观锁版本号）")
    @GetMapping("/recipe-scopes/{scopeNo}/head")
    public Map<String, Object> head(@PathVariable String scopeNo) {
        return changes.head(scopeNo);
    }
}
