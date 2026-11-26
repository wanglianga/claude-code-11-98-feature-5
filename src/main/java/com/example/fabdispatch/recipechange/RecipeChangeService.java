package com.example.fabdispatch.recipechange;

import com.example.fabdispatch.common.Actor;
import com.example.fabdispatch.common.ApiException;
import com.example.fabdispatch.common.Ids;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Feature-5 配方变更域：
 * 变更申请 -> 工艺评审/并发发布 -> 组合暂停/恢复 -> 客户授权/撤回 -> 受影响订单分析。
 *
 * 组合（rc_combo）的时长与指纹在批准时固化，任何修改都必须走新的变更申请，
 * 从根上保证“每条指令携带的不可变组合”不会被后台悄悄改版本。
 */
@Service
public class RecipeChangeService {

    public static final String DEFAULT_SCOPE = "SCOPE-CLEAN-5";

    private final JdbcTemplate jdbc;
    private final Ids ids;

    public RecipeChangeService(JdbcTemplate jdbc, Ids ids) {
        this.jdbc = jdbc;
        this.ids = ids;
    }

    // ================================================================ 组合查询

    public List<Map<String, Object>> listCombos(String scopeNo) {
        String sql = "SELECT combo_no AS \"comboNo\", combo_code AS \"comboCode\", name, " +
                "scope_no AS \"scopeNo\", clean_step_code AS \"cleanStepCode\", " +
                "rinse_step_code AS \"rinseStepCode\", clean_minutes AS \"cleanMinutes\", " +
                "rinse_minutes AS \"rinseMinutes\", total_minutes AS \"totalMinutes\", " +
                "payload_hash AS \"payloadHash\", review_status AS \"reviewStatus\", " +
                "approved_by AS \"approvedBy\", approved_at AS \"approvedAt\", " +
                "suspended_by AS \"suspendedBy\", suspended_at AS \"suspendedAt\", " +
                "suspend_reason AS \"suspendReason\", row_version AS \"rowVersion\" " +
                "FROM rc_combo " + (scopeNo == null || scopeNo.isBlank() ? "" : "WHERE scope_no=? ") +
                "ORDER BY id";
        List<Map<String, Object>> rows = scopeNo == null || scopeNo.isBlank()
                ? jdbc.queryForList(sql)
                : jdbc.queryForList(sql, scopeNo);
        for (Map<String, Object> c : rows) {
            attachAuthorizations(c);
            c.put("selectable", isSelectable((String) c.get("comboNo")));
        }
        return rows;
    }

    public Map<String, Object> getCombo(String comboNo) {
        Map<String, Object> c = findCombo(comboNo);
        if (c == null) {
            throw ApiException.notFound("COMBO_NOT_FOUND", "工艺组合不存在: " + comboNo);
        }
        attachAuthorizations(c);
        c.put("selectable", isSelectable((String) c.get("comboNo")));
        return c;
    }

    /** 按 comboNo 或 comboCode 解析组合（不存在抛 404）。 */
    public Map<String, Object> requireCombo(String codeOrNo) {
        Map<String, Object> c = findCombo(codeOrNo);
        if (c == null) {
            throw ApiException.notFound("COMBO_NOT_FOUND", "工艺组合不存在: " + codeOrNo);
        }
        return c;
    }

    public Map<String, Object> findCombo(String codeOrNo) {
        if (codeOrNo == null || codeOrNo.isBlank()) {
            return null;
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT combo_no AS \"comboNo\", combo_code AS \"comboCode\", name, " +
                        "scope_no AS \"scopeNo\", clean_step_code AS \"cleanStepCode\", " +
                        "rinse_step_code AS \"rinseStepCode\", clean_minutes AS \"cleanMinutes\", " +
                        "rinse_minutes AS \"rinseMinutes\", total_minutes AS \"totalMinutes\", " +
                        "payload_hash AS \"payloadHash\", review_status AS \"reviewStatus\", " +
                        "row_version AS \"rowVersion\" " +
                        "FROM rc_combo WHERE combo_no=? OR combo_code=?", codeOrNo, codeOrNo);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private void attachAuthorizations(Map<String, Object> combo) {
        String comboNo = (String) combo.get("comboNo");
        List<Map<String, Object>> auths = jdbc.queryForList(
                "SELECT auth_no AS \"authNo\", combo_no AS \"comboNo\", customer_name AS \"customerName\", " +
                        "scope_type AS \"scopeType\", scope_no AS \"scopeNo\", status, " +
                        "granted_by AS \"grantedBy\", granted_at AS \"grantedAt\", " +
                        "withdrawn_by AS \"withdrawnBy\", withdrawn_at AS \"withdrawnAt\", " +
                        "withdraw_reason AS \"withdrawReason\" " +
                        "FROM rc_combo_authorization WHERE combo_no=? ORDER BY id", comboNo);
        combo.put("authorizations", auths);
        combo.put("customerAuthorized", auths.stream().anyMatch(a -> "AUTHORIZED".equals(a.get("status"))));
    }

    public boolean isSelectable(String comboNo) {
        Long n = jdbc.queryForObject(
                "SELECT count(*) FROM rc_combo WHERE combo_no=? AND review_status='APPROVED'",
                Long.class, comboNo);
        if (n == null || n == 0) {
            return false;
        }
        Long a = jdbc.queryForObject(
                "SELECT count(*) FROM rc_combo_authorization WHERE combo_no=? AND status='AUTHORIZED'",
                Long.class, comboNo);
        return a != null && a > 0;
    }

    /**
     * 订单范围的客户授权校验：GLOBAL 或匹配 ORDER / PRODUCT 的有效授权。
     */
    public boolean isCustomerAuthorizedForOrder(String comboNo, String orderNo) {
        Long n = jdbc.queryForObject(
                "SELECT count(*) FROM rc_combo_authorization a " +
                        "LEFT JOIN production_order o ON o.order_no=? " +
                        "WHERE a.combo_no=? AND a.status='AUTHORIZED' AND (" +
                        "  a.scope_type='GLOBAL' " +
                        "  OR (a.scope_type='ORDER' AND a.scope_no=?) " +
                        "  OR (a.scope_type='PRODUCT' AND a.scope_no=o.product_code))",
                Long.class, orderNo, comboNo, orderNo);
        return n != null && n > 0;
    }

    // ================================================================ 变更申请

    public record ChangeRequest(String title, String description, String scopeNo,
                                String comboCode, Integer cleanMinutes, Integer rinseMinutes,
                                Boolean publishHead) {
    }

    @Transactional
    public Map<String, Object> createChange(ChangeRequest req, Actor actor) {
        if (req == null || req.cleanMinutes() == null || req.rinseMinutes() == null) {
            throw ApiException.badRequest("VALIDATION_FAILED",
                    "必须提供 proposed cleanMinutes / rinseMinutes");
        }
        if (req.cleanMinutes() <= 0 || req.rinseMinutes() <= 0) {
            throw ApiException.badRequest("VALIDATION_FAILED", "清洗/漂洗分钟数必须为正整数");
        }
        String scope = req.scopeNo() == null || req.scopeNo().isBlank() ? DEFAULT_SCOPE : req.scopeNo();
        String changeNo = ids.next("RFC");
        String title = req.title() == null || req.title().isBlank()
                ? "配方变更 " + req.cleanMinutes() + "+" + req.rinseMinutes() + " 分钟"
                : req.title();
        jdbc.update("INSERT INTO rc_change_request(change_no, title, description, scope_no, " +
                        "clean_step_code, rinse_step_code, proposed_combo_code, " +
                        "proposed_clean_minutes, proposed_rinse_minutes, publish_head, requested_by) " +
                        "VALUES (?,?,?,?, 'CLEAN','RINSE', ?,?,?,?,?)",
                changeNo, title, req.description(), scope, req.comboCode(),
                req.cleanMinutes(), req.rinseMinutes(),
                Boolean.TRUE.equals(req.publishHead()), actor.displayName());
        return getChange(changeNo);
    }

    public List<Map<String, Object>> listChanges(String status) {
        if (status == null || status.isBlank() || "ALL".equalsIgnoreCase(status)) {
            return jdbc.queryForList(changeCols() + " FROM rc_change_request ORDER BY id DESC LIMIT 200");
        }
        return jdbc.queryForList(changeCols() + " FROM rc_change_request WHERE status=? ORDER BY id DESC LIMIT 200",
                status.toUpperCase());
    }

    public Map<String, Object> getChange(String changeNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                changeCols() + " FROM rc_change_request WHERE change_no=?", changeNo);
        if (rows.isEmpty()) {
            throw ApiException.notFound("CHANGE_NOT_FOUND", "配方变更单不存在: " + changeNo);
        }
        return rows.get(0);
    }

    private String changeCols() {
        return "SELECT change_no AS \"changeNo\", title, description, scope_no AS \"scopeNo\", " +
                "clean_step_code AS \"cleanStepCode\", rinse_step_code AS \"rinseStepCode\", " +
                "proposed_combo_code AS \"proposedComboCode\", " +
                "proposed_clean_minutes AS \"proposedCleanMinutes\", " +
                "proposed_rinse_minutes AS \"proposedRinseMinutes\", " +
                "resulting_combo_no AS \"resultingComboNo\", publish_head AS \"publishHead\", status, " +
                "requested_by AS \"requestedBy\", requested_at AS \"requestedAt\", " +
                "reviewed_by AS \"reviewedBy\", reviewed_at AS \"reviewedAt\", " +
                "review_comment AS \"reviewComment\", lock_version AS \"lockVersion\"";
    }

    // ================================================================ 评审/批准

    public record ApproveRequest(String comment, Boolean publishHead, Long baseHeadVersion,
                                 String comboCode) {
    }

    /**
     * 工艺评审放行。两位工艺员并发批准“不同变更”且都要发布为范围当前版本时，
     * 通过 rc_scope_head.head_version 乐观 CAS：恰好一个成功，另一个收到
     * 409 CHANGE_PUBLISH_CONFLICT（整个事务回滚，不会产生半条组合）。
     */
    @Transactional
    public Map<String, Object> approve(String changeNo, ApproveRequest req, Actor actor) {
        List<Map<String, Object>> locked = jdbc.queryForList(
                "SELECT * FROM rc_change_request WHERE change_no=? FOR UPDATE", changeNo);
        if (locked.isEmpty()) {
            throw ApiException.notFound("CHANGE_NOT_FOUND", "配方变更单不存在: " + changeNo);
        }
        Map<String, Object> rfc = locked.get(0);
        if (!"SUBMITTED".equals(rfc.get("status"))) {
            throw ApiException.conflict("CHANGE_ALREADY_REVIEWED",
                    "变更单已评审，当前状态 " + rfc.get("status") + "，不能重复批准: " + changeNo);
        }

        String scope = (String) rfc.get("scope_no");
        int cleanMin = ((Number) rfc.get("proposed_clean_minutes")).intValue();
        int rinseMin = ((Number) rfc.get("proposed_rinse_minutes")).intValue();
        String comboCode = req != null && req.comboCode() != null && !req.comboCode().isBlank()
                ? req.comboCode()
                : (String) rfc.get("proposed_combo_code");
        if (comboCode == null || comboCode.isBlank()) {
            throw ApiException.badRequest("COMBO_CODE_REQUIRED",
                    "批准时必须确定不可变组合代码 comboCode（如 C）");
        }
        if (findCombo(comboCode) != null) {
            throw ApiException.conflict("COMBO_CODE_EXISTS",
                    "组合代码已存在（组合不可变，请使用新代码）: " + comboCode);
        }

        String comboNo = ids.next("CMB");
        String hash = hashCombo(scope, "CLEAN", "RINSE", cleanMin, rinseMin);
        jdbc.update("INSERT INTO rc_combo(combo_no, combo_code, name, scope_no, clean_step_code, " +
                        "rinse_step_code, clean_minutes, rinse_minutes, total_minutes, payload_hash, " +
                        "review_status, approved_by, approved_at) " +
                        "VALUES (?,?,?,?, 'CLEAN','RINSE', ?,?,?,?, 'APPROVED', ?, now())",
                comboNo, comboCode, "组合" + comboCode + "（变更 " + changeNo + "）", scope,
                cleanMin, rinseMin, cleanMin + rinseMin, hash, actor.displayName());

        boolean publishHead = req != null && req.publishHead() != null
                ? req.publishHead()
                : Boolean.TRUE.equals(rfc.get("publish_head"));
        if (publishHead) {
            Long baseVersion = req == null ? null : req.baseHeadVersion();
            if (baseVersion == null) {
                throw ApiException.badRequest("BASE_HEAD_VERSION_REQUIRED",
                        "并发发布必须携带读取到的 baseHeadVersion（GET /api/recipe-scopes/{scope}/head）");
            }
            ensureHeadRow(scope);
            int n = jdbc.update("UPDATE rc_scope_head SET head_combo_no=?, head_change_no=?, " +
                            "head_version=head_version+1, updated_by=?, updated_at=now() " +
                            "WHERE scope_no=? AND head_version=?",
                    comboNo, changeNo, actor.displayName(), scope, baseVersion);
            if (n == 0) {
                // 抛出运行时异常 => 本事务回滚，刚插入的 rc_combo 也一并撤销
                Long cur = jdbc.queryForObject(
                        "SELECT head_version FROM rc_scope_head WHERE scope_no=?", Long.class, scope);
                throw new ApiException(org.springframework.http.HttpStatus.CONFLICT,
                        "CHANGE_PUBLISH_CONFLICT",
                        "范围当前放行版本已被另一位工艺员推进（您读取的版本 " + baseVersion
                                + "，当前版本 " + cur + "）；请刷新后重新评审发布",
                        Map.of("scopeNo", scope, "baseHeadVersion", baseVersion,
                                "currentHeadVersion", cur == null ? -1 : cur));
            }
        }

        jdbc.update("UPDATE rc_change_request SET status='APPROVED', resulting_combo_no=?, " +
                        "reviewed_by=?, reviewed_at=now(), review_comment=?, lock_version=lock_version+1 " +
                        "WHERE change_no=?",
                comboNo, actor.displayName(), req == null ? null : req.comment(), changeNo);
        return getChange(changeNo);
    }

    @Transactional
    public Map<String, Object> reject(String changeNo, String comment, Actor actor) {
        int n = jdbc.update("UPDATE rc_change_request SET status='REJECTED', reviewed_by=?, " +
                        "reviewed_at=now(), review_comment=?, lock_version=lock_version+1 " +
                        "WHERE change_no=? AND status='SUBMITTED'",
                actor.displayName(), comment, changeNo);
        if (n == 0) {
            throw ApiException.conflict("CHANGE_ALREADY_REVIEWED",
                    "变更单不存在或已评审: " + changeNo);
        }
        return getChange(changeNo);
    }

    public Map<String, Object> head(String scopeNo) {
        String scope = scopeNo == null || scopeNo.isBlank() ? DEFAULT_SCOPE : scopeNo;
        ensureHeadRow(scope);
        return jdbc.queryForMap("SELECT scope_no AS \"scopeNo\", head_combo_no AS \"headComboNo\", " +
                "head_change_no AS \"headChangeNo\", head_version AS \"headVersion\", " +
                "updated_by AS \"updatedBy\", updated_at AS \"updatedAt\" " +
                "FROM rc_scope_head WHERE scope_no=?", scope);
    }

    private void ensureHeadRow(String scope) {
        jdbc.update("INSERT INTO rc_scope_head(scope_no, head_version) VALUES (?, 0) " +
                "ON CONFLICT (scope_no) DO NOTHING", scope);
    }

    // ================================================================ 暂停/恢复

    @Transactional
    public Map<String, Object> suspend(String comboCodeOrNo, String reason, Actor actor) {
        Map<String, Object> combo = requireCombo(comboCodeOrNo);
        String comboNo = (String) combo.get("comboNo");
        int n = jdbc.update("UPDATE rc_combo SET review_status='SUSPENDED', suspended_by=?, " +
                        "suspended_at=now(), suspend_reason=?, row_version=row_version+1 " +
                        "WHERE combo_no=? AND review_status='APPROVED'",
                actor.displayName(), reason, comboNo);
        if (n == 0) {
            throw ApiException.conflict("COMBO_NOT_APPROVED",
                    "组合不存在或已处于暂停状态: " + comboCodeOrNo);
        }
        return getCombo(comboNo);
    }

    @Transactional
    public Map<String, Object> resume(String comboCodeOrNo, Actor actor) {
        Map<String, Object> combo = requireCombo(comboCodeOrNo);
        String comboNo = (String) combo.get("comboNo");
        jdbc.update("UPDATE rc_combo SET review_status='APPROVED', suspended_by=NULL, " +
                "suspended_at=NULL, suspend_reason=NULL, row_version=row_version+1 WHERE combo_no=?",
                comboNo);
        return getCombo(comboNo);
    }

    // ================================================================ 客户授权

    public record AuthRequest(String scopeType, String scopeNo, String customerName) {
    }

    @Transactional
    public Map<String, Object> grantAuthorization(String comboCodeOrNo, AuthRequest req, Actor actor) {
        Map<String, Object> combo = requireCombo(comboCodeOrNo);
        String scopeType = req == null || req.scopeType() == null ? "GLOBAL" : req.scopeType().toUpperCase();
        if (!List.of("GLOBAL", "PRODUCT", "ORDER").contains(scopeType)) {
            throw ApiException.badRequest("BAD_SCOPE_TYPE", "scopeType 必须是 GLOBAL/PRODUCT/ORDER");
        }
        if (!"GLOBAL".equals(scopeType) && (req.scopeNo() == null || req.scopeNo().isBlank())) {
            throw ApiException.badRequest("SCOPE_NO_REQUIRED", scopeType + " 授权必须提供 scopeNo");
        }
        String authNo = ids.next("AUTH");
        jdbc.update("INSERT INTO rc_combo_authorization(auth_no, combo_no, customer_name, scope_type, " +
                        "scope_no, status, granted_by) VALUES (?,?,?,?,?, 'AUTHORIZED', ?)",
                authNo, combo.get("comboNo"),
                req.customerName() == null || req.customerName().isBlank() ? "虚构晶圆客户" : req.customerName(),
                scopeType, "GLOBAL".equals(scopeType) ? null : req.scopeNo(), actor.displayName());
        return jdbc.queryForMap("SELECT auth_no AS \"authNo\", combo_no AS \"comboNo\", " +
                "scope_type AS \"scopeType\", scope_no AS \"scopeNo\", status " +
                "FROM rc_combo_authorization WHERE auth_no=?", authNo);
    }

    @Transactional
    public Map<String, Object> withdrawAuthorization(String authNo, String reason, Actor actor) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM rc_combo_authorization WHERE auth_no=? FOR UPDATE", authNo);
        if (rows.isEmpty()) {
            throw ApiException.notFound("AUTH_NOT_FOUND", "客户授权不存在: " + authNo);
        }
        if ("WITHDRAWN".equals(rows.get(0).get("status"))) {
            throw ApiException.conflict("AUTH_ALREADY_WITHDRAWN", "授权已撤回: " + authNo);
        }
        jdbc.update("UPDATE rc_combo_authorization SET status='WITHDRAWN', withdrawn_by=?, " +
                "withdrawn_at=now(), withdraw_reason=? WHERE auth_no=?",
                actor.displayName(), reason, authNo);
        return jdbc.queryForMap("SELECT auth_no AS \"authNo\", combo_no AS \"comboNo\", status, " +
                "withdraw_reason AS \"withdrawReason\" FROM rc_combo_authorization WHERE auth_no=?", authNo);
    }

    public List<Map<String, Object>> listAuthorizations(String comboCodeOrNo) {
        if (comboCodeOrNo != null && !comboCodeOrNo.isBlank()) {
            Map<String, Object> c = requireCombo(comboCodeOrNo);
            return jdbc.queryForList(
                    "SELECT auth_no AS \"authNo\", combo_no AS \"comboNo\", customer_name AS \"customerName\", " +
                            "scope_type AS \"scopeType\", scope_no AS \"scopeNo\", status " +
                            "FROM rc_combo_authorization WHERE combo_no=? ORDER BY id", c.get("comboNo"));
        }
        return jdbc.queryForList(
                "SELECT auth_no AS \"authNo\", combo_no AS \"comboNo\", customer_name AS \"customerName\", " +
                        "scope_type AS \"scopeType\", scope_no AS \"scopeNo\", status " +
                        "FROM rc_combo_authorization ORDER BY id DESC LIMIT 200");
    }

    // ================================================================ 影响分析

    /**
     * 工艺员“查看受影响订单”：给出目标组合下，哪些订单的哪些成对工序还来得及换、
     * 多少旧指令需要变更、加工时间差，以及哪些订单因投产时整条绑定而保持稳定（暂不生效）。
     */
    public Map<String, Object> impact(String comboCodeOrNo, String scopeNo) {
        Map<String, Object> target = requireCombo(comboCodeOrNo);
        String targetNo = (String) target.get("comboNo");
        String scope = scopeNo == null || scopeNo.isBlank() ? (String) target.get("scopeNo") : scopeNo;

        List<Map<String, Object>> pairs = jdbc.queryForList(
                "SELECT pair_no AS \"pairNo\", lot_no AS \"lotNo\", order_no AS \"orderNo\", " +
                        "pair_index AS \"pairIndex\", binding_mode AS \"bindingMode\", status, " +
                        "locked_combo_no AS \"lockedComboNo\" " +
                        "FROM rc_pair WHERE scope_no=? ORDER BY order_no, pair_index", scope);

        Map<String, Map<String, Object>> orders = new LinkedHashMap<>();
        for (Map<String, Object> p : pairs) {
            String orderNo = (String) p.get("orderNo");
            Map<String, Object> o = orders.computeIfAbsent(orderNo, k -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("orderNo", orderNo);
                m.put("bindingMode", p.get("bindingMode"));
                m.put("pairCount", 0);
                m.put("unstartedPairs", 0);
                m.put("eligiblePairs", 0);
                m.put("lockedPairs", 0);
                m.put("commandsToChange", 0);
                m.put("currentMinutes", 0);
                m.put("eligiblePairNos", new ArrayList<String>());
                m.put("lockedPairNos", new ArrayList<String>());
                m.put("pairNos", new ArrayList<String>());
                return m;
            });
            o.put("pairCount", (Integer) o.get("pairCount") + 1);
            @SuppressWarnings("unchecked")
            List<String> pairNos = (List<String>) o.get("pairNos");
            pairNos.add((String) p.get("pairNo"));

            Map<String, Object> activeBinding = activeBinding((String) p.get("pairNo"));
            int curMin = activeBinding == null ? 0 : ((Number) activeBinding.get("totalMinutes")).intValue();
            o.put("currentMinutes", (Integer) o.get("currentMinutes") + curMin);

            boolean started = !"BOUND".equals(p.get("status"));
            if (started) {
                o.put("lockedPairs", (Integer) o.get("lockedPairs") + 1);
                @SuppressWarnings("unchecked")
                List<String> locked = (List<String>) o.get("lockedPairNos");
                locked.add((String) p.get("pairNo"));
            } else {
                o.put("unstartedPairs", (Integer) o.get("unstartedPairs") + 1);
                boolean alreadyTarget = activeBinding != null
                        && targetNo.equals(activeBinding.get("comboNo"));
                boolean policyAllows = "PAIR_BEFORE_START".equals(p.get("bindingMode"));
                if (policyAllows && !alreadyTarget) {
                    o.put("eligiblePairs", (Integer) o.get("eligiblePairs") + 1);
                    int cmds = countLiveInstructions((String) p.get("pairNo"));
                    o.put("commandsToChange", (Integer) o.get("commandsToChange") + cmds);
                    @SuppressWarnings("unchecked")
                    List<String> elig = (List<String>) o.get("eligiblePairNos");
                    elig.add((String) p.get("pairNo"));
                }
            }
        }

        List<Map<String, Object>> eligibleOrders = new ArrayList<>();
        List<Map<String, Object>> stableRecipeOrders = new ArrayList<>();
        int totalEligiblePairs = 0;
        int totalCommands = 0;
        for (Map<String, Object> o : orders.values()) {
            int pairCount = (Integer) o.get("pairCount");
            int eligiblePairs = (Integer) o.get("eligiblePairs");
            int lockedPairs = (Integer) o.get("lockedPairs");
            int currentMinutes = (Integer) o.get("currentMinutes");
            int projected = 0;
            // 已锁定对沿用其锁定组合；未锁定且可适用目标的按目标计；其余沿用当前组合。
            for (String pairNo : pairNos(o)) {
                Map<String, Object> b = activeBinding(pairNo);
                int m = b == null ? 0 : ((Number) b.get("totalMinutes")).intValue();
                if (((List<?>) o.get("eligiblePairNos")).contains(pairNo)) {
                    m = ((Number) target.get("totalMinutes")).intValue();
                }
                projected += m;
            }
            o.put("projectedMinutes", projected);
            o.put("targetMinutesIfAllPairs", pairCount * ((Number) target.get("totalMinutes")).intValue());
            o.put("deltaMinutes", projected - currentMinutes);
            if ("WHOLE_RECIPE_AT_RELEASE".equals(o.get("bindingMode"))) {
                o.put("reason", "订单投产时已绑定整条批准配方，执行计划稳定；新组合对本订单不生效，延后到下一订单");
                stableRecipeOrders.add(o);
            } else if (eligiblePairs > 0) {
                eligibleOrders.add(o);
                totalEligiblePairs += eligiblePairs;
                totalCommands += (Integer) o.get("commandsToChange");
            } else if (lockedPairs > 0) {
                o.put("reason", "成对工序首步已开工，配对已锁定原组合，必须完成原漂洗时长");
                stableRecipeOrders.add(o);
            } else {
                o.put("reason", "没有需要变更的未开工成对工序（可能已是目标组合）");
                stableRecipeOrders.add(o);
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scopeNo", scope);
        out.put("targetCombo", target);
        out.put("eligiblePairOrders", eligibleOrders);
        out.put("notEligibleOrStableOrders", stableRecipeOrders);
        Map<String, Object> totals = new LinkedHashMap<>();
        totals.put("affectedOrders", orders.size());
        totals.put("eligibleOrders", eligibleOrders.size());
        totals.put("eligiblePairs", totalEligiblePairs);
        totals.put("commandsToChange", totalCommands);
        out.put("totals", totals);
        return out;
    }

    @SuppressWarnings("unchecked")
    private List<String> pairNos(Map<String, Object> o) {
        return (List<String>) o.get("pairNos");
    }

    public Map<String, Object> activeBinding(String pairNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT binding_no AS \"bindingNo\", pair_no AS \"pairNo\", generation, " +
                        "combo_no AS \"comboNo\", combo_code AS \"comboCode\", " +
                        "clean_minutes AS \"cleanMinutes\", rinse_minutes AS \"rinseMinutes\", " +
                        "total_minutes AS \"totalMinutes\", combo_hash AS \"comboHash\", source, status " +
                        "FROM rc_binding WHERE pair_no=? AND status='ACTIVE'", pairNo);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public int countLiveInstructions(String pairNo) {
        Integer n = jdbc.queryForObject(
                "SELECT count(*) FROM rc_instruction WHERE pair_no=? " +
                        "AND status IN ('ISSUED','RECEIVED_NOT_STARTED','STARTED')",
                Integer.class, pairNo);
        return n == null ? 0 : n;
    }

    public static String hashCombo(String scope, String cleanCode, String rinseCode,
                                   int cleanMin, int rinseMin) {
        String canonical = String.join("|", scope, cleanCode, rinseCode,
                String.valueOf(cleanMin), String.valueOf(rinseMin));
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
