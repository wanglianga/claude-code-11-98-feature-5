package com.example.fabdispatch.recipechange;

import com.example.fabdispatch.auth.AuthService;
import com.example.fabdispatch.common.Actor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Feature-5 幂等种子：
 *  - 两位工艺员账号 engineer / engineer2；
 *  - 已通过工艺评审的不可变组合 A（清洗10+漂洗20）、B（清洗8+漂洗25）与全球客户授权；
 *  - 样例 L（两道清洗都没开，PAIR 延迟绑定）、K1/K2（首步 A 已完成，验证锁定漂洗20，
 *    分别覆盖两种绑定策略）、S（投产整条绑定，不受 B 影响）、P（另一可影响订单）。
 */
@Component
@Order(20)
public class RecipeDataSeeder implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(RecipeDataSeeder.class);

    private final JdbcTemplate jdbc;
    private final AuthService authService;
    private final RecipeScenarioService scenarios;

    public RecipeDataSeeder(JdbcTemplate jdbc, AuthService authService,
                            RecipeScenarioService scenarios) {
        this.jdbc = jdbc;
        this.authService = authService;
        this.scenarios = scenarios;
    }

    @Override
    public void run(String... args) {
        ensureEngineer("engineer", "engineer123", "林工艺", "ACT-ENG");
        ensureEngineer("engineer2", "engineer123", "许评审", "ACT-ENG2");

        Long comboCount = jdbc.queryForObject("SELECT count(*) FROM rc_combo", Long.class);
        Actor sys = new Actor("ACT-ADMIN", "admin", "系统管理员", "ADMIN");

        // 组合/授权始终幂等 upsert，保证半初始化的库也能自愈
        insertCombo("CMB-A", "A", "经典清洗-漂洗组合 A", 10, 20, sys);
        insertCombo("CMB-B", "B", "新工艺清洗-漂洗组合 B", 8, 25, sys);
        jdbc.update("INSERT INTO rc_scope_head(scope_no, head_combo_no, head_version, updated_by) " +
                        "VALUES (?, 'CMB-A', 0, 'system') ON CONFLICT (scope_no) DO NOTHING",
                RecipeChangeService.DEFAULT_SCOPE);
        jdbc.update("INSERT INTO rc_combo_authorization(auth_no, combo_no, customer_name, scope_type, " +
                        "scope_no, status, granted_by) VALUES " +
                        "('AUTH-A-G', 'CMB-A', '虚构晶圆客户', 'GLOBAL', NULL, 'AUTHORIZED', 'system'), " +
                        "('AUTH-B-G', 'CMB-B', '虚构晶圆客户', 'GLOBAL', NULL, 'AUTHORIZED', 'system') " +
                        "ON CONFLICT (auth_no) DO NOTHING");

        Long sampleCount = jdbc.queryForObject(
                "SELECT count(*) FROM rc_pair WHERE lot_no IN ('LOT-RC-L','LOT-RC-K1','LOT-RC-K2','LOT-RC-S','LOT-RC-P')",
                Long.class);
        if (sampleCount != null && sampleCount > 0) {
            log.info("Feature-5 样例已存在（{} 对），跳过场景种子", sampleCount);
            return;
        }
        log.info("写入 Feature-5 配方变更样例 ...");

        // 样例 L：已投产、两对（两道清洗）均未开工，默认 A 指令已被机台接收
        scenarios.createCleanPairScenario(new RecipeScenarioService.ScenarioRequest(
                "L", 2, "PAIR_BEFORE_START", "UNSTARTED",
                "MO-RC-L", "LOT-RC-L", 6, "P-R5-CLEAN"), sys);

        // 另一批次 K（PAIR 策略）：第一步清洗 A 已完成，漂洗必须 A=20；第二对未开工仍可换 B
        scenarios.createCleanPairScenario(new RecipeScenarioService.ScenarioRequest(
                "K1", 2, "PAIR_BEFORE_START", "COMPLETED_A",
                "MO-RC-K1", "LOT-RC-K1", 6, "P-R5-CLEAN"), sys);

        // 任何绑定方式都不能改变已开工配对：整条投产绑定策略 + 首步 A 完成
        scenarios.createCleanPairScenario(new RecipeScenarioService.ScenarioRequest(
                "K2", 2, "WHOLE_RECIPE_AT_RELEASE", "COMPLETED_A",
                "MO-RC-K2", "LOT-RC-K2", 6, "P-R5-CLEAN"), sys);

        // 投产即整条绑定：发布 B 后对本订单不生效（稳定计划，新工艺延后覆盖）
        scenarios.createCleanPairScenario(new RecipeScenarioService.ScenarioRequest(
                "S", 2, "WHOLE_RECIPE_AT_RELEASE", "UNSTARTED",
                "MO-RC-S", "LOT-RC-S", 6, "P-R5-CLEAN"), sys);

        // 另一 PAIR 策略未开工订单：工艺员影响分析中的第二个可生效订单
        scenarios.createCleanPairScenario(new RecipeScenarioService.ScenarioRequest(
                "P", 2, "PAIR_BEFORE_START", "UNSTARTED",
                "MO-RC-P", "LOT-RC-P", 6, "P-R5-CLEAN"), sys);

        log.info("Feature-5 种子完成：engineer/engineer123、engineer2/engineer123；样例 LOT-RC-L/K1/K2/S/P");
    }

    private void ensureEngineer(String username, String pwd, String name, String actorNo) {
        jdbc.update("INSERT INTO app_user(username, password_hash, display_name, role, actor_no) " +
                        "VALUES (?,?,?, 'ENGINEER', ?) ON CONFLICT (username) DO NOTHING",
                username, authService.encode(pwd), name, actorNo);
    }

    private void insertCombo(String no, String code, String name, int clean, int rinse, Actor by) {
        String hash = RecipeChangeService.hashCombo(
                RecipeChangeService.DEFAULT_SCOPE, "CLEAN", "RINSE", clean, rinse);
        jdbc.update("INSERT INTO rc_combo(combo_no, combo_code, name, scope_no, clean_step_code, " +
                        "rinse_step_code, clean_minutes, rinse_minutes, total_minutes, payload_hash, " +
                        "review_status, approved_by, approved_at) " +
                        "VALUES (?,?,?,?, 'CLEAN','RINSE', ?,?,?,?, 'APPROVED', ?, now()) " +
                        "ON CONFLICT (combo_no) DO NOTHING",
                no, code, name, RecipeChangeService.DEFAULT_SCOPE,
                clean, rinse, clean + rinse, hash, by.displayName());
    }
}
