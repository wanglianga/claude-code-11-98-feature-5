package com.example.fabdispatch.recipechange;

import com.example.fabdispatch.common.Actor;
import com.example.fabdispatch.common.ApiException;
import com.example.fabdispatch.common.Ids;
import com.example.fabdispatch.todo.TodoService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Feature-5 核心编排：成对工序绑定边界、改绑/撤回/重发、机台接收确认、
 * 撤回未知的人工核实、唯一可开工命令与订单交付。
 *
 * 关键不变量：
 *  - 首步（清洗）未 STARTED：可按 PAIR_BEFORE_START 策略改绑；
 *  - 首步一旦 STARTED：rc_pair 锁定组合，任何换组合/撤回都被拒绝；
 *  - 旧指令未确认撤回成功前，新指令只能 HELD，数据库部分唯一索引保证不会有
 *    两张同步骤的“在役”指令，从根本上杜绝可能同时执行的替代指令；
 *  - 撤回结果 UNKNOWN / 网络中断：保持旧指令、不签发替代指令，生成待人工核实项。
 */
@Service
public class PairFlowService {

    private final JdbcTemplate jdbc;
    private final Ids ids;
    private final RecipeChangeService recipes;
    private final TodoService todos;
    private final ObjectMapper json = new ObjectMapper();

    public PairFlowService(JdbcTemplate jdbc, Ids ids, RecipeChangeService recipes, TodoService todos) {
        this.jdbc = jdbc;
        this.ids = ids;
        this.recipes = recipes;
        this.todos = todos;
    }

    static final String PAIR_COLS = "pair_no AS \"pairNo\", lot_no AS \"lotNo\", order_no AS \"orderNo\", " +
            "scope_no AS \"scopeNo\", pair_index AS \"pairIndex\", clean_seq AS \"cleanSeq\", " +
            "clean_step_code AS \"cleanStepCode\", clean_step_name AS \"cleanStepName\", " +
            "rinse_seq AS \"rinseSeq\", rinse_step_code AS \"rinseStepCode\", " +
            "rinse_step_name AS \"rinseStepName\", binding_mode AS \"bindingMode\", status, " +
            "locked_combo_no AS \"lockedComboNo\", locked_at AS \"lockedAt\", lock_reason AS \"lockReason\"";

    static final String INS_COLS = "instruction_no AS \"instructionNo\", binding_no AS \"bindingNo\", " +
            "pair_no AS \"pairNo\", lot_no AS \"lotNo\", order_no AS \"orderNo\", step_seq AS \"stepSeq\", " +
            "step_code AS \"stepCode\", step_name AS \"stepName\", step_role AS \"stepRole\", " +
            "history_no AS \"historyNo\", combo_no AS \"comboNo\", combo_code AS \"comboCode\", " +
            "combo_hash AS \"comboHash\", duration_minutes AS \"durationMinutes\", status, " +
            "equipment_no AS \"equipmentNo\", issued_by AS \"issuedBy\", issued_at AS \"issuedAt\", " +
            "received_by AS \"receivedBy\", received_at AS \"receivedAt\", receive_count AS \"receiveCount\", " +
            "started_by AS \"startedBy\", started_at AS \"startedAt\", " +
            "start_receipt_no AS \"startReceiptNo\", completed_by AS \"completedBy\", " +
            "completed_at AS \"completedAt\", complete_receipt_no AS \"completeReceiptNo\", " +
            "withdraw_state AS \"withdrawState\", sim_withdraw_script AS \"simWithdrawScript\"";

    // ================================================================ 查询

    public List<Map<String, Object>> listPairs(String orderNo, String lotNo) {
        StringBuilder sql = new StringBuilder("SELECT ").append(PAIR_COLS).append(" FROM rc_pair WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (orderNo != null && !orderNo.isBlank()) {
            sql.append(" AND order_no=?");
            args.add(orderNo);
        }
        if (lotNo != null && !lotNo.isBlank()) {
            sql.append(" AND lot_no=?");
            args.add(lotNo);
        }
        sql.append(" ORDER BY order_no, pair_index");
        return jdbc.queryForList(sql.toString(), args.toArray());
    }

    public Map<String, Object> pairView(String pairNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT " + PAIR_COLS + " FROM rc_pair WHERE pair_no=?", pairNo);
        if (rows.isEmpty()) {
            throw ApiException.notFound("PAIR_NOT_FOUND", "成对工序不存在: " + pairNo);
        }
        Map<String, Object> pair = rows.get(0);
        attachPairDetail(pair);
        return pair;
    }

    private void attachPairDetail(Map<String, Object> pair) {
        String pairNo = (String) pair.get("pairNo");
        List<Map<String, Object>> ins = jdbc.queryForList(
                "SELECT " + INS_COLS + " FROM rc_instruction WHERE pair_no=? ORDER BY step_seq, id", pairNo);
        pair.put("instructions", ins);
        pair.put("activeBinding", recipes.activeBinding(pairNo));
        pair.put("changeovers", jdbc.queryForList(
                "SELECT changeover_no AS \"changeoverNo\", status, target_combo_no AS \"targetComboNo\", " +
                        "old_total AS \"oldTotal\", old_withdrawn AS \"oldWithdrawn\", " +
                        "new_equipment_confirmed AS \"newEquipmentConfirmed\", created_at AS \"createdAt\" " +
                        "FROM rc_changeover WHERE pair_no=? ORDER BY id", pairNo));

        // 当前应开工的步骤角色：清洗未完成 => CLEAN，否则 RINSE
        boolean cleanDone = ins.stream().anyMatch(i -> "CLEAN".equals(i.get("stepRole"))
                && "COMPLETED".equals(i.get("status")));
        String currentRole = cleanDone ? "RINSE" : "CLEAN";
        pair.put("currentStepRole", currentRole);

        String startable = null;
        String blockedReason = null;
        int startableCount = 0;
        int liveCount = 0;
        for (Map<String, Object> i : ins) {
            String st = (String) i.get("status");
            if (List.of("ISSUED", "RECEIVED_NOT_STARTED", "STARTED").contains(st)) {
                liveCount++;
            }
            if (!currentRole.equals(i.get("stepRole"))) {
                continue;
            }
            if ("RECEIVED_NOT_STARTED".equals(st)) {
                if ("UNKNOWN".equals(i.get("withdrawState"))) {
                    blockedReason = "WITHDRAW_OUTCOME_UNKNOWN:" + i.get("instructionNo");
                } else {
                    Map<String, Object> combo = recipes.findCombo((String) i.get("comboNo"));
                    if (combo != null && "SUSPENDED".equals(combo.get("reviewStatus"))) {
                        blockedReason = "COMBO_SUSPENDED:" + i.get("comboCode");
                    } else if (!recipes.isCustomerAuthorizedForOrder(
                            (String) i.get("comboNo"), (String) pair.get("orderNo"))) {
                        blockedReason = "COMBO_AUTHORIZATION_WITHDRAWN:" + i.get("comboCode");
                    } else {
                        startableCount++;
                        startable = (String) i.get("instructionNo");
                    }
                }
            } else if ("ISSUED".equals(st)) {
                blockedReason = "AWAITING_EQUIPMENT_RECEIVE:" + i.get("instructionNo");
            }
        }
        pair.put("liveInstructionCount", liveCount);
        pair.put("startableInstructionCount", startableCount);
        pair.put("startableInstructionNo", startableCount == 1 ? startable : null);
        if (startableCount > 1) {
            blockedReason = "MULTIPLE_STARTABLE_INSTRUCTIONS";
        }
        pair.put("blockedReason", blockedReason);
    }

    public Map<String, Object> orderOverview(String orderNo) {
        List<Map<String, Object>> orderRows = jdbc.queryForList(
                "SELECT order_no AS \"orderNo\", product_code AS \"productCode\", " +
                        "product_name AS \"productName\", status, total_wafers AS \"totalWafers\", " +
                        "completed_at AS \"completedAt\" FROM production_order WHERE order_no=?", orderNo);
        if (orderRows.isEmpty()) {
            throw ApiException.notFound("ORDER_NOT_FOUND", "订单不存在: " + orderNo);
        }
        Map<String, Object> out = new LinkedHashMap<>(orderRows.get(0));
        List<Map<String, Object>> pairs = listPairs(orderNo, null);
        List<String> startables = new ArrayList<>();
        boolean uniqueInvariant = true;
        for (Map<String, Object> p : pairs) {
            Map<String, Object> full = pairView((String) p.get("pairNo"));
            if (full.get("startableInstructionNo") != null) {
                startables.add((String) full.get("startableInstructionNo"));
            }
            if ((Integer) full.get("startableInstructionCount") > 1) {
                uniqueInvariant = false;
            }
            p.putAll(full);
        }
        out.put("pairs", pairs);
        out.put("startableInstructionNos", startables);
        out.put("exactlyOneStartablePerOpenPairInvariant", uniqueInvariant);
        out.put("openManualChecks", jdbc.queryForList(
                "SELECT check_no AS \"checkNo\", type, pair_no AS \"pairNo\", " +
                        "instruction_no AS \"instructionNo\", withdrawal_no AS \"withdrawalNo\", " +
                        "order_no AS \"orderNo\", title, detail, status, created_at AS \"createdAt\" " +
                        "FROM rc_manual_check WHERE order_no=? AND status='OPEN' ORDER BY id", orderNo));
        List<Map<String, Object>> dl = jdbc.queryForList(
                "SELECT delivery_no AS \"deliveryNo\", order_no AS \"orderNo\", lot_no AS \"lotNo\", " +
                        "pair_count AS \"pairCount\", combos_used AS \"combosUsed\", " +
                        "processing_minutes AS \"processingMinutes\", wafer_count AS \"waferCount\", " +
                        "detail_json AS \"detailJson\", delivered_at AS \"deliveredAt\" " +
                        "FROM rc_delivery WHERE order_no=?", orderNo);
        out.put("delivery", dl.isEmpty() ? null : dl.get(0));
        return out;
    }

    /** 样例 L 的 A/B 对比：继续当前组合 vs 整对换目标组合的加工时间与指令变更数。 */
    public Map<String, Object> comparison(String orderNo, String lotNo, String targetCodeOrNo) {
        if ((orderNo == null || orderNo.isBlank()) && lotNo != null) {
            List<String> os = jdbc.queryForList(
                    "SELECT order_no FROM rc_pair WHERE lot_no=? LIMIT 1", String.class, lotNo);
            if (!os.isEmpty()) {
                orderNo = os.get(0);
            }
        }
        if (orderNo == null || orderNo.isBlank()) {
            throw ApiException.badRequest("ORDER_OR_LOT_REQUIRED", "必须提供 orderNo 或 lotNo");
        }
        Map<String, Object> target = recipes.requireCombo(
                targetCodeOrNo == null || targetCodeOrNo.isBlank() ? "B" : targetCodeOrNo);
        List<Map<String, Object>> pairs = listPairs(orderNo, lotNo);
        int currentMinutes = 0;
        int commandChanges = 0;
        List<String> currentCodes = new ArrayList<>();
        List<Map<String, Object>> pairRows = new ArrayList<>();
        for (Map<String, Object> p : pairs) {
            String pn = (String) p.get("pairNo");
            Map<String, Object> b = recipes.activeBinding(pn);
            int m = b == null ? 0 : ((Number) b.get("totalMinutes")).intValue();
            currentMinutes += m;
            if (b != null) {
                currentCodes.add((String) b.get("comboCode"));
            }
            commandChanges += recipes.countLiveInstructions(pn);
            Map<String, Object> pr = new LinkedHashMap<>();
            pr.put("pairNo", pn);
            pr.put("currentComboCode", b == null ? null : b.get("comboCode"));
            pr.put("currentMinutes", m);
            pairRows.add(pr);
        }
        int pairCount = pairs.size();
        int targetMinutes = pairCount * ((Number) target.get("totalMinutes")).intValue();

        Map<String, Object> cont = new LinkedHashMap<>();
        cont.put("choice", "CONTINUE_CURRENT");
        cont.put("comboCodes", currentCodes);
        cont.put("pairCount", pairCount);
        cont.put("processingMinutes", currentMinutes);
        cont.put("commandChanges", 0);

        Map<String, Object> apply = new LinkedHashMap<>();
        apply.put("choice", "APPLY_" + target.get("comboCode"));
        apply.put("comboCode", target.get("comboCode"));
        apply.put("minutesPerPair", target.get("totalMinutes"));
        apply.put("pairCount", pairCount);
        apply.put("processingMinutes", targetMinutes);
        apply.put("deltaMinutes", targetMinutes - currentMinutes);
        apply.put("commandChanges", commandChanges);
        apply.put("withdrawCommands", commandChanges);
        apply.put("reissueCommands", commandChanges);
        apply.put("effectiveOrders", 1);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("orderNo", orderNo);
        out.put("lotNo", lotNo);
        out.put("pairs", pairRows);
        out.put("continueCurrent", cont);
        out.put("applyTarget", apply);
        return out;
    }

    // ================================================================ 选择组合/改绑

    public record SelectComboRequest(String comboCode, String comboNo, String reason) {
    }

    @Transactional
    public Map<String, Object> selectCombo(String pairNo, SelectComboRequest req, Actor actor) {
        List<Map<String, Object>> locked = jdbc.queryForList(
                "SELECT * FROM rc_pair WHERE pair_no=? FOR UPDATE", pairNo);
        if (locked.isEmpty()) {
            throw ApiException.notFound("PAIR_NOT_FOUND", "成对工序不存在: " + pairNo);
        }
        Map<String, Object> pair = locked.get(0);
        if (!"PAIR_BEFORE_START".equals(pair.get("binding_mode"))) {
            throw ApiException.conflict("BINDING_POLICY_LOCKED",
                    "订单采用 WHOLE_RECIPE_AT_RELEASE：整条配方在投产时已绑定，本订单不接受成对改绑；"
                            + "新组合将在下一订单生效。pair=" + pairNo);
        }
        if (!"BOUND".equals(pair.get("status"))) {
            throw ApiException.conflict("PAIR_LOCKED_AFTER_FIRST_STEP",
                    "清洗首步已开工/完成，该清洗-漂洗配对已锁定原批准组合，不得中途换配对: " + pairNo);
        }
        String targetRef = req == null ? null
                : (req.comboNo() != null && !req.comboNo().isBlank() ? req.comboNo() : req.comboCode());
        Map<String, Object> target = recipes.requireCombo(targetRef);
        String targetNo = (String) target.get("comboNo");
        // findCombo 别名为 payloadHash，统一补一个 comboHash 键供快照写入
        target.put("comboHash", target.getOrDefault("comboHash", target.get("payloadHash")));
        if (!"APPROVED".equals(target.get("reviewStatus"))) {
            throw ApiException.conflict("COMBO_SUSPENDED",
                    "目标组合已被暂停，不能用于新绑定: " + target.get("comboCode"));
        }
        String orderNo = (String) pair.get("order_no");
        if (!recipes.isCustomerAuthorizedForOrder(targetNo, orderNo)) {
            throw ApiException.conflict("COMBO_NOT_AUTHORIZED",
                    "客户未授权（或已撤回）该组合用于订单 " + orderNo + ": " + target.get("comboCode"));
        }
        Map<String, Object> active = recipes.activeBinding(pairNo);
        if (active != null && targetNo.equals(active.get("comboNo"))) {
            throw ApiException.conflict("COMBO_ALREADY_BOUND", "该对工序当前已绑定目标组合，无需变更");
        }
        Long openCov = jdbc.queryForObject(
                "SELECT count(*) FROM rc_changeover WHERE pair_no=? AND status IN " +
                        "('AWAIT_WITHDRAWAL','BLOCKED_UNKNOWN')", Long.class, pairNo);
        if (openCov != null && openCov > 0) {
            throw ApiException.conflict("CHANGEOVER_IN_PROGRESS",
                    "该对工序已有进行中的撤回/改绑单，必须先完成或人工核实，不能再发另一套替代指令");
        }

        // 沿用两步既有的工序履历号（指令版本可变，工序履历身份不变）
        Map<String, Object> cleanIns = latestInstruction(pairNo, "CLEAN");
        Map<String, Object> rinseIns = latestInstruction(pairNo, "RINSE");
        if (cleanIns == null || rinseIns == null) {
            throw new IllegalStateException("成对工序缺少清洗/漂洗指令: " + pairNo);
        }

        Integer maxGen = jdbc.queryForObject(
                "SELECT COALESCE(max(generation),0)+1 FROM rc_binding WHERE pair_no=?",
                Integer.class, pairNo);
        int gen = maxGen == null ? 1 : maxGen;
        String newBindingNo = ids.next("BND");
        jdbc.update("INSERT INTO rc_binding(binding_no, pair_no, generation, combo_no, combo_code, " +
                        "clean_minutes, rinse_minutes, total_minutes, combo_hash, source, status, created_by) " +
                        "VALUES (?,?,?,?,?,?,?,?,?, 'PAIR_REBIND','HELD',?)",
                newBindingNo, pairNo, gen, targetNo, target.get("comboCode"),
                target.get("cleanMinutes"), target.get("rinseMinutes"), target.get("totalMinutes"),
                target.get("comboHash"), actor.displayName());

        String cleanCmd = insertHeldInstruction(newBindingNo, pair, "CLEAN",
                pair.get("clean_seq"), (String) pair.get("clean_step_code"),
                (String) pair.get("clean_step_name"), (String) cleanIns.get("historyNo"), target, actor);
        String rinseCmd = insertHeldInstruction(newBindingNo, pair, "RINSE",
                pair.get("rinse_seq"), (String) pair.get("rinse_step_code"),
                (String) pair.get("rinse_step_name"), (String) rinseIns.get("historyNo"), target, actor);

        String covNo = ids.next("COV");
        List<String> oldCmds = new ArrayList<>();
        jdbc.queryForList("SELECT instruction_no FROM rc_instruction WHERE binding_no=? " +
                        "AND status <> 'WITHDRAWN' ORDER BY step_seq", String.class,
                active.get("bindingNo"))
                .forEach(oldCmds::add);
        List<String> newCmds = List.of(cleanCmd, rinseCmd);
        jdbc.update("UPDATE rc_binding SET changeover_no=? WHERE binding_no=?", covNo, newBindingNo);
        jdbc.update("INSERT INTO rc_changeover(changeover_no, pair_no, order_no, from_binding_no, " +
                        "to_binding_no, target_combo_no, reason, status, old_instruction_nos, " +
                        "new_instruction_nos, old_total, created_by) " +
                        "VALUES (?,?,?,?,?,?,?, 'AWAIT_WITHDRAWAL', ?, ?, ?, ?)",
                covNo, pairNo, orderNo, active.get("bindingNo"), newBindingNo, targetNo,
                req.reason(), writeJson(oldCmds), writeJson(newCmds), oldCmds.size(), actor.displayName());

        Map<String, Object> out = getChangeover(covNo);
        out.put("nextStep", "由 SCHEDULER 对 oldInstructionNos 逐条确认撤回：POST /api/instructions/{no}/withdraw");
        return out;
    }

    private String insertHeldInstruction(String bindingNo, Map<String, Object> pair, String role,
                                         Object seq, String stepCode, String stepName,
                                         String historyNo, Map<String, Object> combo, Actor actor) {
        String cmdNo = ids.next("CMD");
        int duration = "CLEAN".equals(role)
                ? ((Number) combo.get("cleanMinutes")).intValue()
                : ((Number) combo.get("rinseMinutes")).intValue();
        jdbc.update("INSERT INTO rc_instruction(instruction_no, binding_no, pair_no, lot_no, order_no, " +
                        "step_seq, step_code, step_name, step_role, history_no, combo_no, combo_code, " +
                        "combo_hash, duration_minutes, status) " +
                        "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?, 'HELD')",
                cmdNo, bindingNo, pair.get("pair_no"), pair.get("lot_no"), pair.get("order_no"),
                ((Number) seq).intValue(), stepCode, stepName, role, historyNo,
                combo.get("comboNo"), combo.get("comboCode"), combo.get("comboHash"), duration);
        return cmdNo;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> applyBulk(Map<String, Object> body, Actor actor) {
        String comboRef = str(body, "comboCode", "comboNo");
        Map<String, Object> target = recipes.requireCombo(comboRef);
        List<String> orderNos = (List<String>) body.getOrDefault("orderNos", List.of());
        List<String> lotNos = (List<String>) body.getOrDefault("lotNos", List.of());
        String reason = (String) body.get("reason");

        StringBuilder sql = new StringBuilder("SELECT pair_no FROM rc_pair WHERE binding_mode='PAIR_BEFORE_START' "
                + "AND status='BOUND'");
        List<Object> args = new ArrayList<>();
        if (!orderNos.isEmpty()) {
            sql.append(" AND order_no IN (").append("?,".repeat(orderNos.size())).deleteCharAt(sql.length() - 1).append(")");
            args.addAll(orderNos);
        }
        if (!lotNos.isEmpty()) {
            sql.append(" AND lot_no IN (").append("?,".repeat(lotNos.size())).deleteCharAt(sql.length() - 1).append(")");
            args.addAll(lotNos);
        }
        List<String> candidates = jdbc.queryForList(sql.toString(), String.class, args.toArray());

        List<Map<String, Object>> changeovers = new ArrayList<>();
        List<Map<String, Object>> skipped = new ArrayList<>();
        for (String pairNo : candidates) {
            try {
                Map<String, Object> cov = selectCombo(pairNo,
                        new SelectComboRequest((String) target.get("comboCode"),
                                (String) target.get("comboNo"), reason), actor);
                changeovers.add(cov);
            } catch (ApiException e) {
                skipped.add(Map.of("pairNo", pairNo, "errorCode", e.getCode(), "message", e.getMessage()));
            }
        }
        long effectiveOrders = changeovers.stream()
                .map(c -> (String) c.get("orderNo")).distinct().count();
        return Map.of("targetComboCode", target.get("comboCode"),
                "createdChangeovers", changeovers, "changeoverCount", changeovers.size(),
                "effectiveOrders", effectiveOrders, "skipped", skipped);
    }

    public List<Map<String, Object>> listChangeovers(String status) {
        if (status == null || status.isBlank() || "ALL".equalsIgnoreCase(status)) {
            return jdbc.queryForList(covCols() + " FROM rc_changeover ORDER BY id DESC LIMIT 200");
        }
        return jdbc.queryForList(covCols() + " FROM rc_changeover WHERE status=? ORDER BY id DESC LIMIT 200",
                status.toUpperCase());
    }

    public Map<String, Object> getChangeover(String covNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                covCols() + " FROM rc_changeover WHERE changeover_no=?", covNo);
        if (rows.isEmpty()) {
            throw ApiException.notFound("CHANGEOVER_NOT_FOUND", "改绑单不存在: " + covNo);
        }
        Map<String, Object> cov = rows.get(0);
        cov.put("oldInstructionNos", readStrings((String) cov.get("oldInstructionNosRaw")));
        cov.put("newInstructionNos", readStrings((String) cov.get("newInstructionNosRaw")));
        cov.remove("oldInstructionNosRaw");
        cov.remove("newInstructionNosRaw");
        return cov;
    }

    private String covCols() {
        return "SELECT changeover_no AS \"changeoverNo\", pair_no AS \"pairNo\", order_no AS \"orderNo\", " +
                "from_binding_no AS \"fromBindingNo\", to_binding_no AS \"toBindingNo\", " +
                "target_combo_no AS \"targetComboNo\", reason, status, " +
                "old_instruction_nos AS \"oldInstructionNosRaw\", new_instruction_nos AS \"newInstructionNosRaw\", " +
                "old_total AS \"oldTotal\", old_withdrawn AS \"oldWithdrawn\", " +
                "new_equipment_confirmed AS \"newEquipmentConfirmed\", created_by AS \"createdBy\", " +
                "created_at AS \"createdAt\", updated_at AS \"updatedAt\"";
    }

    // ================================================================ 调度确认撤回 + 设备模拟结果

    @Transactional
    public Map<String, Object> withdrawInstruction(String instructionNo, String reason, Actor actor) {
        return doWithdraw(instructionNo, reason, actor);
    }

    /**
     * 撤回的核心事务。设备模拟端四种可观察结果中的三种在这里产生：
     * WITHDRAW_SUCCESS / RESULT_UNKNOWN（含 NETWORK_DROP 细节）；
     * 若设备侧指令已 STARTED，则返回 ALREADY_STARTED 并拒绝撤回。
     */
    private Map<String, Object> doWithdraw(String instructionNo, String reason, Actor actor) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM rc_instruction WHERE instruction_no=? FOR UPDATE", instructionNo);
        if (rows.isEmpty()) {
            throw ApiException.notFound("INSTRUCTION_NOT_FOUND", "指令不存在: " + instructionNo);
        }
        Map<String, Object> ins = rows.get(0);
        String status = (String) ins.get("status");

        if ("WITHDRAWN".equals(status) || "SUCCESS".equals(ins.get("withdraw_state"))) {
            Map<String, Object> out = instructionView(instructionNo);
            out.put("duplicate", true);
            out.put("withdrawUnknown", false);
            out.put("equipmentResult", "WITHDRAW_SUCCESS");
            return out;
        }
        if ("HELD".equals(status)) {
            throw ApiException.conflict("INSTRUCTION_NOT_ISSUED",
                    "这是 HELD 暂存的替代指令；旧指令撤回成功前不会签发，无需撤回: " + instructionNo);
        }
        if ("STARTED".equals(status) || "COMPLETED".equals(status)) {
            // 首步已开工 => 配对锁定，撤回不可能也不允许换配对
            String covNo = latestActiveChangeoverNo((String) ins.get("pair_no"));
            if (covNo != null) {
                jdbc.update("UPDATE rc_changeover SET status='REJECTED_STARTED', updated_at=now() " +
                        "WHERE changeover_no=? AND status IN ('AWAIT_WITHDRAWAL','BLOCKED_UNKNOWN')", covNo);
                discardHeldAlternative(covNo);
            }
            throw ApiException.conflict("COMMAND_ALREADY_STARTED",
                    "设备模拟端回报指令已开工/完工，不能撤回；该清洗-漂洗配对锁定原组合: " + instructionNo);
        }

        String pairNo = (String) ins.get("pair_no");
        String covNo = latestActiveChangeoverNo(pairNo);

        // 撤回单（未知后的重试沿用同一 WDR，attempt_count+1）
        String wdrNo;
        List<String> existingWdr = jdbc.queryForList(
                "SELECT withdrawal_no FROM rc_withdrawal WHERE instruction_no=? ORDER BY id DESC LIMIT 1",
                String.class, instructionNo);
        if (existingWdr.isEmpty()) {
            wdrNo = ids.next("WDR");
            jdbc.update("INSERT INTO rc_withdrawal(withdrawal_no, changeover_no, instruction_no, pair_no, " +
                            "reason, status, confirmed_by, equipment_result, last_attempt_at) " +
                            "VALUES (?,?,?,?,?, 'CONFIRMED', ?, 'PENDING', now())",
                    wdrNo, covNo, instructionNo, pairNo, reason, actor.displayName());
        } else {
            wdrNo = existingWdr.get(0);
            jdbc.update("UPDATE rc_withdrawal SET attempt_count=attempt_count+1, status='CONFIRMED', " +
                    "confirmed_by=?, last_attempt_at=now(), reason=COALESCE(?, reason) WHERE withdrawal_no=?",
                    actor.displayName(), reason, wdrNo);
        }

        // ---- 调用“设备模拟端”（进程内模拟器，按脚本返回） ----
        String script = (String) ins.get("sim_withdraw_script");
        String equipmentResult;
        String detail;
        boolean unknown;
        if ("UNKNOWN_ON_WITHDRAW".equals(script)) {
            equipmentResult = "RESULT_UNKNOWN";
            detail = "模拟端：撤回请求已发出但未收到设备明确响应，撤回结果未知";
            unknown = true;
        } else if ("DROP_ON_WITHDRAW".equals(script)) {
            equipmentResult = "NETWORK_DROP";
            detail = "模拟端：设备已确认接收旧指令后网络中断，撤回调用超时，结果未知";
            unknown = true;
        } else {
            equipmentResult = "WITHDRAW_SUCCESS";
            detail = "模拟端：设备回报旧指令已成功撤回（当时状态 " + status + "，未开工）";
            unknown = false;
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("instructionNo", instructionNo);
        out.put("withdrawalNo", wdrNo);
        out.put("changeoverNo", covNo);

        if (unknown) {
            jdbc.update("UPDATE rc_instruction SET withdraw_state='UNKNOWN', row_version=row_version+1 " +
                    "WHERE instruction_no=?", instructionNo);
            jdbc.update("UPDATE rc_withdrawal SET status='UNKNOWN', equipment_result=?, result_detail=? " +
                    "WHERE withdrawal_no=?", equipmentResult, detail, wdrNo);
            if (covNo != null) {
                jdbc.update("UPDATE rc_changeover SET status='BLOCKED_UNKNOWN', updated_at=now() " +
                        "WHERE changeover_no=?", covNo);
            }
            String checkNo = ensureManualCheck(pairNo, instructionNo, wdrNo,
                    (String) ins.get("order_no"), covNo, equipmentResult, detail);
            out.put("withdrawUnknown", true);
            out.put("equipmentResult", "RESULT_UNKNOWN");
            out.put("simulatorDetail", equipmentResult);
            out.put("manualCheckNo", checkNo);
            out.put("safety", "旧指令保留为唯一在役指令；替代新指令保持 HELD 未签发，不会另发可能同时执行的指令");
            return out;
        }

        jdbc.update("UPDATE rc_instruction SET status='WITHDRAWN', withdraw_state='SUCCESS', " +
                "row_version=row_version+1 WHERE instruction_no=?", instructionNo);
        jdbc.update("UPDATE rc_withdrawal SET status='SUCCESS', equipment_result='WITHDRAW_SUCCESS', " +
                "result_detail=? WHERE withdrawal_no=?", detail, wdrNo);
        out.put("withdrawUnknown", false);
        out.put("equipmentResult", "WITHDRAW_SUCCESS");
        if (covNo != null) {
            boolean activated = tryActivate(covNo, actor);
            out.put("changeoverActivated", activated);
            out.put("changeover", getChangeover(covNo));
        }
        return out;
    }

    private boolean tryActivate(String covNo, Actor actor) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM rc_changeover WHERE changeover_no=? FOR UPDATE", covNo);
        if (rows.isEmpty()) {
            return false;
        }
        Map<String, Object> cov = rows.get(0);
        if ("WITHDRAWN_ISSUED".equals(cov.get("status"))) {
            return true;
        }
        @SuppressWarnings("unchecked")
        List<String> olds = readStrings((String) cov.get("old_instruction_nos"));
        Integer withdrawn = jdbc.queryForObject(
                "SELECT count(*) FROM rc_instruction WHERE instruction_no IN (" +
                        placeholders(olds.size()) + ") AND status='WITHDRAWN'",
                Integer.class, olds.toArray());
        int w = withdrawn == null ? 0 : withdrawn;
        jdbc.update("UPDATE rc_changeover SET old_withdrawn=?, updated_at=now() WHERE changeover_no=?", w, covNo);
        if (w < olds.size()) {
            return false;
        }
        int cas = jdbc.update("UPDATE rc_changeover SET status='WITHDRAWN_ISSUED', old_withdrawn=old_total, " +
                        "updated_at=now() WHERE changeover_no=? AND status IN ('AWAIT_WITHDRAWAL','BLOCKED_UNKNOWN')",
                covNo);
        if (cas == 0) {
            return "WITHDRAWN_ISSUED".equals(jdbc.queryForObject(
                    "SELECT status FROM rc_changeover WHERE changeover_no=?", String.class, covNo));
        }
        // 先把旧 ACTIVE 绑定降级，避免部分唯一索引出现两个 ACTIVE
        jdbc.update("UPDATE rc_binding SET status='SUPERSEDED' WHERE binding_no=? AND status='ACTIVE'",
                cov.get("from_binding_no"));
        jdbc.update("UPDATE rc_binding SET status='ACTIVE', activated_at=now() WHERE binding_no=?",
                cov.get("to_binding_no"));
        int issued = jdbc.update("UPDATE rc_instruction SET status='ISSUED', issued_at=now(), issued_by=? " +
                        "WHERE binding_no=? AND status='HELD'",
                actor == null ? "system" : actor.displayName(), cov.get("to_binding_no"));
        jdbc.update("UPDATE rc_changeover SET updated_at=now() WHERE changeover_no=?", covNo);
        return issued >= 0;
    }

    private void discardHeldAlternative(String covNo) {
        Map<String, Object> cov = jdbc.queryForMap(
                "SELECT to_binding_no FROM rc_changeover WHERE changeover_no=?", covNo);
        String toBinding = (String) cov.get("to_binding_no");
        jdbc.update("UPDATE rc_instruction SET status='DISCARDED' WHERE binding_no=? AND status='HELD'", toBinding);
        jdbc.update("UPDATE rc_binding SET status='DISCARDED' WHERE binding_no=? AND status='HELD'", toBinding);
    }

    private String latestActiveChangeoverNo(String pairNo) {
        List<String> l = jdbc.queryForList(
                "SELECT changeover_no FROM rc_changeover WHERE pair_no=? AND status IN " +
                        "('AWAIT_WITHDRAWAL','BLOCKED_UNKNOWN') ORDER BY id DESC LIMIT 1",
                String.class, pairNo);
        return l.isEmpty() ? null : l.get(0);
    }

    private String ensureManualCheck(String pairNo, String instructionNo, String wdrNo, String orderNo,
                                     String covNo, String equipmentResult, String detail) {
        Long exists = jdbc.queryForObject(
                "SELECT count(*) FROM rc_manual_check WHERE instruction_no=? AND status='OPEN'",
                Long.class, instructionNo);
        if (exists != null && exists > 0) {
            return jdbc.queryForObject(
                    "SELECT check_no FROM rc_manual_check WHERE instruction_no=? AND status='OPEN' LIMIT 1",
                    String.class, instructionNo);
        }
        String checkNo = ids.next("MHC");
        String todoNo = todos.record("RECIPE_WITHDRAW_UNKNOWN", "ERROR",
                "配方指令撤回结果未知，禁止另发替代指令，待人工核实",
                "指令 " + instructionNo + " 撤回返回 " + equipmentResult + "：" + detail
                        + "。核实前该对工序不得并行签发新组合指令。改绑单 " + covNo,
                "RC_INSTRUCTION", instructionNo);
        jdbc.update("INSERT INTO rc_manual_check(check_no, type, pair_no, instruction_no, withdrawal_no, " +
                        "order_no, title, detail, status, todo_no) " +
                        "VALUES (?, 'WITHDRAW_UNKNOWN', ?, ?, ?, ?, ?, ?, 'OPEN', ?)",
                checkNo, pairNo, instructionNo, wdrNo, orderNo,
                "指令撤回结果未知：" + instructionNo, detail, todoNo);
        return checkNo;
    }

    // ================================================================ 人工核实

    public List<Map<String, Object>> manualChecks(String status) {
        String st = status == null || status.isBlank() ? "OPEN" : status.toUpperCase();
        if ("ALL".equals(st)) {
            return jdbc.queryForList("SELECT check_no AS \"checkNo\", type, pair_no AS \"pairNo\", " +
                    "instruction_no AS \"instructionNo\", withdrawal_no AS \"withdrawalNo\", " +
                    "order_no AS \"orderNo\", title, detail, status, resolution, " +
                    "resolution_note AS \"resolutionNote\", todo_no AS \"todoNo\", " +
                    "created_at AS \"createdAt\", resolved_by AS \"resolvedBy\", resolved_at AS \"resolvedAt\" " +
                    "FROM rc_manual_check ORDER BY id DESC LIMIT 200");
        }
        return jdbc.queryForList("SELECT check_no AS \"checkNo\", type, pair_no AS \"pairNo\", " +
                "instruction_no AS \"instructionNo\", withdrawal_no AS \"withdrawalNo\", " +
                "order_no AS \"orderNo\", title, detail, status, resolution, " +
                "resolution_note AS \"resolutionNote\", todo_no AS \"todoNo\", " +
                "created_at AS \"createdAt\", resolved_by AS \"resolvedBy\", resolved_at AS \"resolvedAt\" " +
                "FROM rc_manual_check WHERE status=? ORDER BY id DESC LIMIT 200", st);
    }

    public record ManualResolveRequest(String outcome, String note) {
    }

    @Transactional
    public Map<String, Object> resolveManualCheck(String checkNo, ManualResolveRequest req, Actor actor) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM rc_manual_check WHERE check_no=? FOR UPDATE", checkNo);
        if (rows.isEmpty()) {
            throw ApiException.notFound("MANUAL_CHECK_NOT_FOUND", "人工核实项不存在: " + checkNo);
        }
        Map<String, Object> check = rows.get(0);
        if (!"OPEN".equals(check.get("status"))) {
            throw ApiException.conflict("MANUAL_CHECK_ALREADY_RESOLVED", "核实项已处理: " + checkNo);
        }
        String outcome = req == null ? null : req.outcome();
        if (outcome == null || !List.of("OLD_WITHDRAWN", "OLD_STILL_ACTIVE", "OLD_STARTED").contains(outcome)) {
            throw ApiException.badRequest("BAD_OUTCOME",
                    "outcome 必须是 OLD_WITHDRAWN / OLD_STILL_ACTIVE / OLD_STARTED");
        }
        String cmd = (String) check.get("instruction_no");
        String wdr = (String) check.get("withdrawal_no");
        String pairNo = (String) check.get("pair_no");

        if ("OLD_WITHDRAWN".equals(outcome)) {
            // 人工电话/现场核实：设备侧旧指令确实已撤除 => 落定撤回并放行暂存的 B 指令
            jdbc.update("UPDATE rc_instruction SET status='WITHDRAWN', withdraw_state='SUCCESS', " +
                    "sim_withdraw_script='NORMAL' WHERE instruction_no=? AND status <> 'WITHDRAWN'", cmd);
            if (wdr != null) {
                jdbc.update("UPDATE rc_withdrawal SET status='SUCCESS', equipment_result='MANUAL_WITHDRAWN', " +
                        "result_detail=? WHERE withdrawal_no=?", "人工核实旧指令已撤回：" + req.note(), wdr);
            }
            String covNo = latestActiveChangeoverNo(pairNo);
            if (covNo != null) {
                tryActivate(covNo, actor);
            }
        } else if ("OLD_STILL_ACTIVE".equals(outcome)) {
            // 人工核实设备仍保留旧指令 => 清除未知标记，旧指令恢复为唯一可开工命令，可重试撤回
            jdbc.update("UPDATE rc_instruction SET withdraw_state='NONE', sim_withdraw_script='NORMAL' " +
                    "WHERE instruction_no=?", cmd);
            if (wdr != null) {
                jdbc.update("UPDATE rc_withdrawal SET status='CONFIRMED', equipment_result='MANUAL_STILL_ACTIVE', " +
                        "result_detail=? WHERE withdrawal_no=?", "人工核实旧指令仍在设备侧有效：" + req.note(), wdr);
            }
            jdbc.update("UPDATE rc_changeover SET status='AWAIT_WITHDRAWAL', updated_at=now() " +
                    "WHERE pair_no=? AND status='BLOCKED_UNKNOWN'", pairNo);
        } else {
            // OLD_STARTED：设备其实已经开工旧指令 => 配对锁定原组合，废弃替代指令
            jdbc.update("UPDATE rc_instruction SET status='STARTED', withdraw_state='NONE', " +
                    "sim_withdraw_script='NORMAL', started_at=COALESCE(started_at, now()), " +
                    "started_by=COALESCE(started_by, ?) WHERE instruction_no=? AND status <> 'STARTED'",
                    actor.displayName(), cmd);
            Map<String, Object> ins = instructionRow(cmd);
            lockPairToCombo(pairNo, (String) ins.get("combo_no"),
                    "人工核实旧指令已开工，配对锁定原组合");
            String covNo = latestActiveChangeoverNo(pairNo);
            if (covNo != null) {
                jdbc.update("UPDATE rc_changeover SET status='REJECTED_STARTED', updated_at=now() " +
                        "WHERE changeover_no=?", covNo);
                discardHeldAlternative(covNo);
            }
        }

        jdbc.update("UPDATE rc_manual_check SET status='RESOLVED', resolution=?, resolution_note=?, " +
                        "resolved_by=?, resolved_at=now() WHERE check_no=?",
                outcome, req.note(), actor.displayName(), checkNo);
        String todoNo = (String) check.get("todo_no");
        if (todoNo != null) {
            jdbc.update("UPDATE exception_todo SET status='RESOLVED', resolved_at=now(), resolved_by=?, " +
                    "resolution_note=? WHERE todo_no=? AND status='OPEN'",
                    actor.displayName(), "人工核实结论 " + outcome, todoNo);
        }
        return pairView(pairNo);
    }

    // ================================================================ 机台接收 / 开工 / 完工

    public Map<String, Object> instructionView(String instructionNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT " + INS_COLS + " FROM rc_instruction WHERE instruction_no=?", instructionNo);
        if (rows.isEmpty()) {
            throw ApiException.notFound("INSTRUCTION_NOT_FOUND", "指令不存在: " + instructionNo);
        }
        return rows.get(0);
    }

    private Map<String, Object> instructionRow(String instructionNo) {
        return jdbc.queryForMap("SELECT * FROM rc_instruction WHERE instruction_no=?", instructionNo);
    }

    private Map<String, Object> latestInstruction(String pairNo, String role) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT history_no AS \"historyNo\", instruction_no AS \"instructionNo\" " +
                        "FROM rc_instruction WHERE pair_no=? AND step_role=? ORDER BY id DESC LIMIT 1",
                pairNo, role);
        return rows.isEmpty() ? null : rows.get(0);
    }

    @Transactional
    public Map<String, Object> receive(String instructionNo, String equipmentNo, Actor actor) {
        Map<String, Object> ins = instructionRow(instructionNo);
        if (((Number) ins.get("receive_count")).intValue() > 0 || ins.get("received_at") != null) {
            Map<String, Object> v = instructionView(instructionNo);
            v.put("duplicate", true);
            v.put("message", "机台接收确认重传，首次接收时间保持不变");
            return v;
        }
        String status = (String) ins.get("status");
        if ("HELD".equals(status)) {
            throw ApiException.conflict("INSTRUCTION_NOT_ISSUED",
                    "替代指令尚未签发：必须先确认旧指令撤回成功，系统才会重发本指令");
        }
        if ("WITHDRAWN".equals(status) || "DISCARDED".equals(status)) {
            throw ApiException.conflict("INSTRUCTION_NOT_ACTIVE", "指令已撤回/废弃，机台不能接收: " + status);
        }
        if (!"ISSUED".equals(status)) {
            throw ApiException.conflict("INSTRUCTION_NOT_RECEIVABLE",
                    "当前状态 " + status + " 不允许首次接收确认");
        }
        jdbc.update("UPDATE rc_instruction SET status='RECEIVED_NOT_STARTED', received_at=now(), " +
                        "received_by=?, equipment_no=COALESCE(?, equipment_no), receive_count=1 " +
                        "WHERE instruction_no=?",
                actor.displayName(), equipmentNo, instructionNo);
        refreshChangeoverEquipmentConfirmed((String) ins.get("binding_no"));
        Map<String, Object> v = instructionView(instructionNo);
        v.put("duplicate", false);
        v.put("message", "机台已接收指令但尚未开工（RECEIVED_NOT_STARTED）");
        return v;
    }

    private void refreshChangeoverEquipmentConfirmed(String bindingNo) {
        List<String> covs = jdbc.queryForList(
                "SELECT changeover_no FROM rc_changeover WHERE to_binding_no=?", String.class, bindingNo);
        for (String covNo : covs) {
            Map<String, Object> cov = jdbc.queryForMap(
                    "SELECT new_instruction_nos FROM rc_changeover WHERE changeover_no=?", covNo);
            List<String> news = readStrings((String) cov.get("new_instruction_nos"));
            if (news.isEmpty()) {
                continue;
            }
            Integer confirmed = jdbc.queryForObject(
                    "SELECT count(*) FROM rc_instruction WHERE instruction_no IN (" +
                            placeholders(news.size()) + ") AND status <> 'ISSUED' AND status <> 'HELD' " +
                            "AND status IN ('RECEIVED_NOT_STARTED','STARTED','COMPLETED')",
                    Integer.class, news.toArray());
            boolean all = confirmed != null && confirmed == news.size();
            jdbc.update("UPDATE rc_changeover SET new_equipment_confirmed=?, updated_at=now() WHERE changeover_no=?",
                    all, covNo);
        }
    }

    public record StartRequest(String receiptNo, String actualStartAt) {
    }

    @Transactional
    public Map<String, Object> start(String instructionNo, StartRequest req, Actor actor) {
        Map<String, Object> ins = instructionRow(instructionNo);
        String receiptNo = req == null ? null : req.receiptNo();
        String status = (String) ins.get("status");

        if ("STARTED".equals(status) || "COMPLETED".equals(status)) {
            if (receiptNo != null && receiptNo.equals(ins.get("start_receipt_no"))) {
                Map<String, Object> v = instructionView(instructionNo);
                v.put("duplicate", true);
                return v;
            }
            throw ApiException.conflict("INSTRUCTION_ALREADY_STARTED",
                    "指令已用其它回执开工，异号重复开工被拒绝: " + instructionNo);
        }
        if (!"RECEIVED_NOT_STARTED".equals(status)) {
            throw ApiException.conflict("INSTRUCTION_NOT_RECEIVED",
                    "机台必须先接收确认（RECEIVED_NOT_STARTED）才能开工，当前 " + status);
        }
        if ("UNKNOWN".equals(ins.get("withdraw_state"))) {
            throw ApiException.conflict("WITHDRAW_UNKNOWN_PENDING_MANUAL",
                    "该旧指令撤回结果未知且尚待人工核实；核实前不能开工，也不存在另一张可并行的替代指令");
        }
        Map<String, Object> combo = recipes.requireCombo((String) ins.get("combo_no"));
        if ("SUSPENDED".equals(combo.get("reviewStatus"))) {
            throw ApiException.conflict("COMBO_SUSPENDED",
                    "组合 " + combo.get("comboCode") + " 的新配方已被暂停，指令不能开工");
        }
        if (!recipes.isCustomerAuthorizedForOrder((String) ins.get("combo_no"), (String) ins.get("order_no"))) {
            throw ApiException.conflict("COMBO_AUTHORIZATION_WITHDRAWN",
                    "客户已撤回该组合授权，指令不能开工");
        }
        if ("RINSE".equals(ins.get("step_role"))) {
            Integer cleanDone = jdbc.queryForObject(
                    "SELECT count(*) FROM rc_instruction WHERE pair_no=? AND step_role='CLEAN' " +
                            "AND status='COMPLETED'", Integer.class, ins.get("pair_no"));
            if (cleanDone == null || cleanDone == 0) {
                throw ApiException.conflict("PREDECESSOR_NOT_DONE",
                        "紧随漂洗不能先于清洗开工；必须先完成同组合的清洗工序");
            }
        }

        OffsetDateTime when = parseTime(req == null ? null : req.actualStartAt());
        int cas = jdbc.update("UPDATE rc_instruction SET status='STARTED', started_at=?, started_by=?, " +
                        "start_receipt_no=? WHERE instruction_no=? AND status='RECEIVED_NOT_STARTED'",
                when == null ? OffsetDateTime.now() : when, actor.displayName(), receiptNo, instructionNo);
        if (cas == 0) {
            throw ApiException.conflict("INSTRUCTION_START_RACE", "开工状态已被其它操作改变，请刷新");
        }
        jdbc.update("UPDATE lot_history SET status='IN_PROCESS', actual_start_at=?, start_receipt_no=? " +
                        "WHERE history_no=?",
                when == null ? OffsetDateTime.now() : when, receiptNo, ins.get("history_no"));

        if ("CLEAN".equals(ins.get("step_role"))) {
            // 关键边界：清洗首步一开工，整对锁定该不可变组合
            lockPairToCombo((String) ins.get("pair_no"), (String) ins.get("combo_no"),
                    "清洗首步已开工，配对组合锁定，漂洗必须使用同一组合时长");
            jdbc.update("UPDATE rc_pair SET status='CLEAN_STARTED' WHERE pair_no=? AND status='BOUND'",
                    ins.get("pair_no"));
        } else {
            jdbc.update("UPDATE rc_pair SET status='RINSE_STARTED' WHERE pair_no=? AND status='CLEAN_DONE'",
                    ins.get("pair_no"));
        }
        Map<String, Object> v = instructionView(instructionNo);
        v.put("duplicate", false);
        v.put("pairLocked", "CLEAN".equals(ins.get("step_role")));
        return v;
    }

    private void lockPairToCombo(String pairNo, String comboNo, String reason) {
        jdbc.update("UPDATE rc_pair SET locked_combo_no=COALESCE(locked_combo_no, ?), " +
                        "locked_at=COALESCE(locked_at, now()), lock_reason=? WHERE pair_no=?",
                comboNo, reason, pairNo);
    }

    public record CompleteRequest(String receiptNo, String actualEndAt) {
    }

    @Transactional
    public Map<String, Object> complete(String instructionNo, CompleteRequest req, Actor actor) {
        Map<String, Object> ins = instructionRow(instructionNo);
        String receiptNo = req == null ? null : req.receiptNo();
        String status = (String) ins.get("status");
        if ("COMPLETED".equals(status)) {
            if (receiptNo != null && receiptNo.equals(ins.get("complete_receipt_no"))) {
                Map<String, Object> v = instructionView(instructionNo);
                v.put("duplicate", true);
                return v;
            }
            throw ApiException.conflict("INSTRUCTION_ALREADY_COMPLETED", "指令已用异号回执完工");
        }
        if (!"STARTED".equals(status)) {
            throw ApiException.conflict("INSTRUCTION_NOT_STARTED", "只有 STARTED 指令可完工，当前 " + status);
        }
        OffsetDateTime when = parseTime(req == null ? null : req.actualEndAt());
        jdbc.update("UPDATE rc_instruction SET status='COMPLETED', completed_at=?, completed_by=?, " +
                        "complete_receipt_no=? WHERE instruction_no=?",
                when == null ? OffsetDateTime.now() : when, actor.displayName(), receiptNo, instructionNo);
        jdbc.update("UPDATE lot_history SET status='COMPLETED', actual_end_at=?, complete_receipt_no=? " +
                        "WHERE history_no=?",
                when == null ? OffsetDateTime.now() : when, receiptNo, ins.get("history_no"));

        String pairNo = (String) ins.get("pair_no");
        if ("CLEAN".equals(ins.get("step_role"))) {
            jdbc.update("UPDATE rc_pair SET status='CLEAN_DONE' WHERE pair_no=? " +
                    "AND status IN ('CLEAN_STARTED','BOUND')", pairNo);
        } else {
            jdbc.update("UPDATE rc_pair SET status='DONE' WHERE pair_no=?", pairNo);
            maybeDeliverOrder((String) ins.get("order_no"), actor);
        }
        Map<String, Object> v = instructionView(instructionNo);
        v.put("duplicate", false);
        return v;
    }

    /** 全部成对工序 DONE => 生成订单交付记录，并把真实订单/批次置 COMPLETED。 */
    private void maybeDeliverOrder(String orderNo, Actor actor) {
        Long total = jdbc.queryForObject("SELECT count(*) FROM rc_pair WHERE order_no=?", Long.class, orderNo);
        Long done = jdbc.queryForObject("SELECT count(*) FROM rc_pair WHERE order_no=? AND status='DONE'",
                Long.class, orderNo);
        if (total == null || total == 0 || !total.equals(done)) {
            return;
        }
        Long exists = jdbc.queryForObject("SELECT count(*) FROM rc_delivery WHERE order_no=?",
                Long.class, orderNo);
        if (exists != null && exists > 0) {
            return;
        }
        List<Map<String, Object>> pairs = listPairs(orderNo, null);
        List<String> codes = new ArrayList<>();
        int minutes = 0;
        List<Map<String, Object>> detail = new ArrayList<>();
        for (Map<String, Object> p : pairs) {
            String pn = (String) p.get("pairNo");
            String lockedCombo = jdbc.queryForObject(
                    "SELECT locked_combo_no FROM rc_pair WHERE pair_no=?", String.class, pn);
            Map<String, Object> combo = recipes.requireCombo(lockedCombo);
            codes.add((String) combo.get("comboCode"));
            minutes += ((Number) combo.get("totalMinutes")).intValue();
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("pairNo", pn);
            d.put("comboCode", combo.get("comboCode"));
            d.put("cleanMinutes", combo.get("cleanMinutes"));
            d.put("rinseMinutes", combo.get("rinseMinutes"));
            detail.add(d);
        }
        Integer wafers = jdbc.queryForObject(
                "SELECT total_wafers FROM production_order WHERE order_no=?", Integer.class, orderNo);
        String deliveryNo = ids.next("DLV");
        jdbc.update("INSERT INTO rc_delivery(delivery_no, order_no, lot_no, pair_count, combos_used, " +
                        "processing_minutes, wafer_count, detail_json, delivered_by) " +
                        "VALUES (?,?,?,?,?,?,?,?,?)",
                deliveryNo, orderNo, pairs.get(0).get("lotNo"), pairs.size(),
                String.join("+", codes), minutes, wafers == null ? 0 : wafers,
                writeJson(detail), actor == null ? "system" : actor.displayName());
        jdbc.update("UPDATE production_order SET status='COMPLETED', completed_at=now() WHERE order_no=?", orderNo);
        jdbc.update("UPDATE lot SET dispatch_status='COMPLETED', completed_at=now() WHERE order_id=" +
                "(SELECT id FROM production_order WHERE order_no=?)", orderNo);
    }

    // ================================================================ 模拟端脚本

    @Transactional
    public Map<String, Object> setSimScript(String instructionNo, String script) {
        instructionRow(instructionNo);
        String s = script == null ? "NORMAL" : script.toUpperCase();
        if (!List.of("NORMAL", "UNKNOWN_ON_WITHDRAW", "DROP_ON_WITHDRAW").contains(s)) {
            throw ApiException.badRequest("BAD_SIM_SCRIPT",
                    "script 必须是 NORMAL / UNKNOWN_ON_WITHDRAW / DROP_ON_WITHDRAW");
        }
        jdbc.update("UPDATE rc_instruction SET sim_withdraw_script=? WHERE instruction_no=?", s, instructionNo);
        return instructionView(instructionNo);
    }

    public List<Map<String, Object>> listDeliveries() {
        return jdbc.queryForList(
                "SELECT delivery_no AS \"deliveryNo\", order_no AS \"orderNo\", lot_no AS \"lotNo\", " +
                        "pair_count AS \"pairCount\", combos_used AS \"combosUsed\", " +
                        "processing_minutes AS \"processingMinutes\", wafer_count AS \"waferCount\", " +
                        "delivered_by AS \"deliveredBy\", delivered_at AS \"deliveredAt\" " +
                        "FROM rc_delivery ORDER BY id DESC LIMIT 200");
    }

    public List<Map<String, Object>> listInstructions(String pairNo) {        if (pairNo == null || pairNo.isBlank()) {
            throw ApiException.badRequest("PAIR_NO_REQUIRED", "必须提供 pairNo");
        }
        return jdbc.queryForList("SELECT " + INS_COLS + " FROM rc_instruction WHERE pair_no=? ORDER BY step_seq, id",
                pairNo);
    }

    // ================================================================ 小工具

    private static String str(Map<String, Object> body, String... keys) {
        for (String k : keys) {
            Object v = body.get(k);
            if (v != null && !v.toString().isBlank()) {
                return v.toString();
            }
        }
        return null;
    }

    private static OffsetDateTime parseTime(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        return OffsetDateTime.parse(s);
    }

    private String placeholders(int n) {
        return String.join(",", java.util.Collections.nCopies(n, "?"));
    }

    private String writeJson(Object o) {
        try {
            return json.writeValueAsString(o);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private List<String> readStrings(String raw) {
        if (raw == null || raw.isBlank()) {
            return new ArrayList<>();
        }
        try {
            return json.readValue(raw, new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {
            });
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }
}
