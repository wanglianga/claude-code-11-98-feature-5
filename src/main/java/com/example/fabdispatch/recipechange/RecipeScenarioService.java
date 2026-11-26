package com.example.fabdispatch.recipechange;

import com.example.fabdispatch.common.Actor;
import com.example.fabdispatch.common.Ids;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Feature-5 场景工厂：构造“清洗-漂洗成对工序”的订单/路线/批次/履历/成对实例/
 * A 组合指令（默认已签发且机台 RECEIVED_NOT_STARTED）。
 *
 * 端到端脚本每次用独立单号调用，保证可重复执行；DataSeeder 也复用它写入固定样例。
 */
@Service
public class RecipeScenarioService {

    public static final String WETBENCH = "EQ-R5-WETBENCH";

    private final JdbcTemplate jdbc;
    private final Ids ids;

    public RecipeScenarioService(JdbcTemplate jdbc, Ids ids) {
        this.jdbc = jdbc;
        this.ids = ids;
    }

    public record ScenarioRequest(String tag, Integer pairCount, String bindingMode,
                                  String firstCleanState, String orderNo, String lotNo,
                                  Integer waferCount, String productCode) {
    }

    @Transactional
    public Map<String, Object> createCleanPairScenario(ScenarioRequest req, Actor actor) {
        int pairCount = req == null || req.pairCount() == null ? 2 : req.pairCount();
        String mode = req == null || req.bindingMode() == null || req.bindingMode().isBlank()
                ? "PAIR_BEFORE_START" : req.bindingMode();
        String firstClean = req == null || req.firstCleanState() == null
                ? "UNSTARTED" : req.firstCleanState().toUpperCase();
        boolean cleanDone = "COMPLETED_A".equals(firstClean);
        int wafers = req == null || req.waferCount() == null ? 6 : req.waferCount();
        String productCode = req == null || req.productCode() == null
                || req.productCode().isBlank() ? "P-R5-CLEAN" : req.productCode();
        Actor by = actor == null ? new Actor("SYS", "system", "系统", "ADMIN") : actor;

        Map<String, Object> comboA = jdbc.queryForMap(
                "SELECT * FROM rc_combo WHERE combo_code='A'");
        String comboANo = (String) comboA.get("combo_no");

        String orderNo = req != null && req.orderNo() != null && !req.orderNo().isBlank()
                ? req.orderNo() : ids.next("MOR5");
        String lotNo = req != null && req.lotNo() != null && !req.lotNo().isBlank()
                ? req.lotNo() : ids.next("LOTR5");
        String routeNo = ids.next("RTR5");

        jdbc.update("INSERT INTO production_order(order_no, product_code, product_name, total_wafers, status) " +
                        "VALUES (?,?,?,?,'RELEASED')",
                orderNo, productCode, "清洗-漂洗成对工序验证订单 " + orderNo, wafers);
        Long routeId = jdbc.queryForObject(
                "INSERT INTO route(route_no, product_code, name) VALUES (?,?,?) RETURNING id",
                Long.class, routeNo, productCode, "清洗-漂洗成对路线(" + pairCount + "对)");
        Object[][] steps = {
                {10, "CLEAN", "清洗"}, {20, "RINSE", "漂洗"},
                {30, "CLEAN", "清洗"}, {40, "RINSE", "漂洗"}};
        for (Object[] s : steps) {
            jdbc.update("INSERT INTO route_step(route_id, seq, step_code, step_name, wait_limit_minutes) " +
                            "VALUES (?,?,?,?,2880)",
                    routeId, s[0], s[1], s[2]);
        }

        int currentSeq = cleanDone ? 20 : 10;
        Long lotId = jdbc.queryForObject(
                "INSERT INTO lot(lot_no, order_id, route_id, wafer_count, current_step_seq, " +
                        "prev_actual_end_at, wait_limit_minutes, dispatch_status) " +
                        "VALUES (?, (SELECT id FROM production_order WHERE order_no=?), ?, ?, ?, now(), 2880, 'READY') " +
                        "RETURNING id",
                Long.class, lotNo, orderNo, routeId, wafers, currentSeq);

        // 每道工序一条独立履历
        Map<Integer, String> historyBySeq = new LinkedHashMap<>();
        for (Object[] s : steps) {
            int seq = (Integer) s[0];
            String hNo = ids.next("HIS");
            historyBySeq.put(seq, hNo);
            jdbc.update("INSERT INTO lot_history(history_no, lot_id, attempt_no, step_seq, step_code, step_name, " +
                            "rework, status) VALUES (?, ?, 1, ?, ?, ?, FALSE, 'ENTERED')",
                    hNo, lotId, seq, s[1], s[2]);
        }

        ensureEquipment();

        List<Map<String, Object>> pairs = new ArrayList<>();
        for (int i = 0; i < pairCount; i++) {
            int cleanSeq = 10 + i * 20;
            int rinseSeq = cleanSeq + 10;
            String pairNo = ids.next("PAIR");
            boolean firstPairDoneClean = cleanDone && i == 0;
            if (firstPairDoneClean) {
                jdbc.update("INSERT INTO rc_pair(pair_no, lot_no, order_no, scope_no, pair_index, " +
                                "clean_seq, clean_step_code, clean_step_name, rinse_seq, rinse_step_code, " +
                                "rinse_step_name, binding_mode, status, locked_combo_no, locked_at, lock_reason) " +
                                "VALUES (?,?,?,?,?, ?, 'CLEAN','清洗', ?, 'RINSE','漂洗', ?, 'CLEAN_DONE', " +
                                "?, now(), ?)",
                        pairNo, lotNo, orderNo, RecipeChangeService.DEFAULT_SCOPE, i + 1,
                        cleanSeq, rinseSeq, mode, comboANo,
                        "样例预置：清洗 A 已完成，配对锁定 A，漂洗必须 20 分钟");
            } else {
                jdbc.update("INSERT INTO rc_pair(pair_no, lot_no, order_no, scope_no, pair_index, " +
                                "clean_seq, clean_step_code, clean_step_name, rinse_seq, rinse_step_code, " +
                                "rinse_step_name, binding_mode, status) " +
                                "VALUES (?,?,?,?,?, ?, 'CLEAN','清洗', ?, 'RINSE','漂洗', ?, 'BOUND')",
                        pairNo, lotNo, orderNo, RecipeChangeService.DEFAULT_SCOPE, i + 1,
                        cleanSeq, rinseSeq, mode);
            }

            String bindingNo = ids.next("BND");
            jdbc.update("INSERT INTO rc_binding(binding_no, pair_no, generation, combo_no, combo_code, " +
                            "clean_minutes, rinse_minutes, total_minutes, combo_hash, source, status, " +
                            "created_by, activated_at) " +
                            "VALUES (?,?,1, ?, 'A', 10, 20, 30, ?, 'AT_RELEASE','ACTIVE', ?, now())",
                    bindingNo, pairNo, comboANo, comboA.get("payload_hash"), by.displayName());

            String cleanCmd = issueSeedInstruction(bindingNo, pairNo, lotNo, orderNo, cleanSeq,
                    "CLEAN", "清洗", historyBySeq.get(cleanSeq), comboA, by);
            String rinseCmd = issueSeedInstruction(bindingNo, pairNo, lotNo, orderNo, rinseSeq,
                    "RINSE", "漂洗", historyBySeq.get(rinseSeq), comboA, by);

            if (firstPairDoneClean) {
                String startRcpt = "SEED-RCS-" + cleanCmd;
                String endRcpt = "SEED-RCC-" + cleanCmd;
                jdbc.update("UPDATE rc_instruction SET status='COMPLETED', started_at=now() - interval '40 minute', " +
                                "started_by=?, start_receipt_no=?, completed_at=now() - interval '30 minute', " +
                                "completed_by=?, complete_receipt_no=?, duration_minutes=10 " +
                                "WHERE instruction_no=?",
                        by.displayName(), startRcpt, by.displayName(), endRcpt, cleanCmd);
                jdbc.update("UPDATE lot_history SET status='COMPLETED', actual_start_at=now() - interval '40 minute', " +
                                "actual_end_at=now() - interval '30 minute', start_receipt_no=?, complete_receipt_no=? " +
                                "WHERE history_no=?",
                        startRcpt, endRcpt, historyBySeq.get(cleanSeq));
            }

            Map<String, Object> p = new LinkedHashMap<>();
            p.put("pairNo", pairNo);
            p.put("pairIndex", i + 1);
            p.put("cleanInstructionNo", cleanCmd);
            p.put("rinseInstructionNo", rinseCmd);
            p.put("cleanHistoryNo", historyBySeq.get(cleanSeq));
            p.put("rinseHistoryNo", historyBySeq.get(rinseSeq));
            pairs.add(p);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scenarioNo", "SCN-" + orderNo);
        out.put("orderNo", orderNo);
        out.put("lotNo", lotNo);
        out.put("routeNo", routeNo);
        out.put("bindingMode", mode);
        out.put("pairCount", pairCount);
        out.put("firstCleanState", firstClean);
        out.put("pairs", pairs);
        return out;
    }

    private String issueSeedInstruction(String bindingNo, String pairNo, String lotNo, String orderNo,
                                        int seq, String role, String name, String historyNo,
                                        Map<String, Object> comboA, Actor by) {
        String cmd = ids.next("CMD");
        int duration = "CLEAN".equals(role) ? 10 : 20;
        // 样例指令均已签发并由模拟机台接收（RECEIVED_NOT_STARTED），贴近“已排旧指令”的现场
        jdbc.update("INSERT INTO rc_instruction(instruction_no, binding_no, pair_no, lot_no, order_no, " +
                        "step_seq, step_code, step_name, step_role, history_no, combo_no, combo_code, " +
                        "combo_hash, duration_minutes, status, equipment_no, issued_by, issued_at, " +
                        "received_by, received_at, receive_count) " +
                        "VALUES (?,?,?,?,?,?,?,?,?,?,?, 'A', ?,?, 'RECEIVED_NOT_STARTED', ?, ?, now(), " +
                        "?, now(), 1)",
                cmd, bindingNo, pairNo, lotNo, orderNo, seq, role, name, role, historyNo,
                comboA.get("combo_no"), comboA.get("payload_hash"), duration,
                WETBENCH, by.displayName(), by.displayName());
        return cmd;
    }

    public void ensureEquipment() {
        jdbc.update("INSERT INTO equipment(equipment_no, name, furnace_id, enabled) " +
                "SELECT ?, '清洗/漂洗湿法线模拟终端', NULL, TRUE " +
                "WHERE NOT EXISTS (SELECT 1 FROM equipment WHERE equipment_no=?)", WETBENCH, WETBENCH);
    }
}
