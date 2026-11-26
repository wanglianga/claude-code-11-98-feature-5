-- ============================================================================
-- Feature 5：配方变更申请 / 评审放行 / 订单适用范围 / 成对工序绑定 / 设备指令接收
--
-- 核心边界：
--   1) “清洗 + 紧随漂洗”是一对，必须使用同一个不可变批准组合（A=10+20, B=8+25）；
--   2) 成对工序首步（清洗）未开工前，可改绑当前已评审放行 + 客户授权的组合，
--      但旧指令必须经调度确认撤回、设备给出结果，再重发新指令并取得机台接收确认；
--   3) 首步一旦 STARTED，该对永久锁定原组合，漂洗时长不得更改；
--   4) 撤回结果未知时，新组合指令只能以 HELD 暂存，数据库部分唯一索引保证
--      同一步骤不会存在两张可同时执行的“在役”指令；
--   5) 仅在数据库改版本号不构成设备变更完成：指令只有经机台 receive 才会成为
--      RECEIVED_NOT_STARTED，并以设备侧状态为准。
-- 本文件全部为增量对象，可与既有 schema.sql 一样幂等重复执行。
-- ============================================================================

-- ----------------------------------------------------------------------------
-- 不可变工艺组合（时长/指纹一经评审放行不得修改；变更=新建变更单+新组合）
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS rc_combo (
    id                BIGSERIAL PRIMARY KEY,
    combo_no          VARCHAR(40)  NOT NULL UNIQUE,
    combo_code        VARCHAR(16)  NOT NULL UNIQUE,
    name              VARCHAR(128) NOT NULL,
    scope_no          VARCHAR(64)  NOT NULL DEFAULT 'SCOPE-CLEAN-5',
    clean_step_code   VARCHAR(64)  NOT NULL,
    rinse_step_code   VARCHAR(64)  NOT NULL,
    clean_minutes     INTEGER      NOT NULL CHECK (clean_minutes > 0),
    rinse_minutes     INTEGER      NOT NULL CHECK (rinse_minutes > 0),
    total_minutes     INTEGER      NOT NULL CHECK (total_minutes > 0),
    payload_hash      VARCHAR(64)  NOT NULL,
    -- APPROVED（工艺评审放行）/ SUSPENDED（新配方被暂停）
    review_status     VARCHAR(24)  NOT NULL DEFAULT 'APPROVED',
    approved_by       VARCHAR(128),
    approved_at       TIMESTAMPTZ,
    suspended_by      VARCHAR(128),
    suspended_at      TIMESTAMPTZ,
    suspend_reason    VARCHAR(500),
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
    row_version       BIGINT       NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_rc_combo_scope ON rc_combo (scope_no, review_status);

-- ----------------------------------------------------------------------------
-- 客户授权：允许在某范围使用某组合；客户可撤回（WITHDRAWN）
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS rc_combo_authorization (
    id             BIGSERIAL PRIMARY KEY,
    auth_no        VARCHAR(40)  NOT NULL UNIQUE,
    combo_no       VARCHAR(40)  NOT NULL,
    customer_name  VARCHAR(128) NOT NULL DEFAULT '虚构晶圆客户',
    -- GLOBAL / PRODUCT / ORDER
    scope_type     VARCHAR(16)  NOT NULL,
    scope_no       VARCHAR(64),
    -- AUTHORIZED / WITHDRAWN
    status         VARCHAR(16)  NOT NULL DEFAULT 'AUTHORIZED',
    granted_by     VARCHAR(128),
    granted_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    withdrawn_by   VARCHAR(128),
    withdrawn_at   TIMESTAMPTZ,
    withdraw_reason VARCHAR(500)
);
CREATE INDEX IF NOT EXISTS idx_rc_auth_combo ON rc_combo_authorization (combo_no, status);
CREATE INDEX IF NOT EXISTS idx_rc_auth_scope ON rc_combo_authorization (scope_type, scope_no);

-- ----------------------------------------------------------------------------
-- 配方变更申请（申请 -> 两位工艺员评审 -> 批准放行 / 驳回）
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS rc_change_request (
    id                        BIGSERIAL PRIMARY KEY,
    change_no                 VARCHAR(40)  NOT NULL UNIQUE,
    title                     VARCHAR(255) NOT NULL,
    description               VARCHAR(2000),
    scope_no                  VARCHAR(64)  NOT NULL,
    clean_step_code           VARCHAR(64)  NOT NULL,
    rinse_step_code           VARCHAR(64)  NOT NULL,
    proposed_combo_code       VARCHAR(16),
    proposed_clean_minutes    INTEGER      NOT NULL,
    proposed_rinse_minutes    INTEGER      NOT NULL,
    resulting_combo_no        VARCHAR(40),
    publish_head              BOOLEAN      NOT NULL DEFAULT FALSE,
    -- SUBMITTED / APPROVED / REJECTED
    status                    VARCHAR(16)  NOT NULL DEFAULT 'SUBMITTED',
    requested_by              VARCHAR(128),
    requested_at              TIMESTAMPTZ  NOT NULL DEFAULT now(),
    reviewed_by               VARCHAR(128),
    reviewed_at               TIMESTAMPTZ,
    review_comment            VARCHAR(500),
    lock_version              BIGINT       NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_rc_rfc_status ON rc_change_request (status, id);

-- ----------------------------------------------------------------------------
-- 适用范围“当前放行版本”指针：两位工艺员并发批准不同变更并争用发布时，
-- 用 head_version 乐观锁保证恰好一个发布成功，不发生丢失更新。
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS rc_scope_head (
    scope_no        VARCHAR(64) PRIMARY KEY,
    head_combo_no   VARCHAR(40),
    head_change_no  VARCHAR(40),
    head_version    BIGINT      NOT NULL DEFAULT 0,
    updated_by      VARCHAR(128),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- ----------------------------------------------------------------------------
-- 成对工序实例：一个批次上的一对“清洗 -> 紧随漂洗”
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS rc_pair (
    id                BIGSERIAL PRIMARY KEY,
    pair_no           VARCHAR(40)  NOT NULL UNIQUE,
    lot_no            VARCHAR(64)  NOT NULL,
    order_no          VARCHAR(64)  NOT NULL,
    scope_no          VARCHAR(64)  NOT NULL,
    pair_index        INTEGER      NOT NULL,
    clean_seq         INTEGER      NOT NULL,
    clean_step_code   VARCHAR(64)  NOT NULL,
    clean_step_name   VARCHAR(128) NOT NULL,
    rinse_seq         INTEGER      NOT NULL,
    rinse_step_code   VARCHAR(64)  NOT NULL,
    rinse_step_name   VARCHAR(128) NOT NULL,
    -- WHOLE_RECIPE_AT_RELEASE（投产绑定整条配方，边界=订单投产）
    -- PAIR_BEFORE_START（成对工序首步未开工前绑定当前批准组合，本题选定的可改绑方式）
    binding_mode      VARCHAR(32)  NOT NULL,
    -- BOUND / CLEAN_STARTED / CLEAN_DONE / RINSE_STARTED / DONE
    status            VARCHAR(24)  NOT NULL DEFAULT 'BOUND',
    -- 首步开工后锁定的组合（任何改绑/撤回都不得再改变漂洗时长）
    locked_combo_no   VARCHAR(40),
    locked_at         TIMESTAMPTZ,
    lock_reason       VARCHAR(500),
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
    UNIQUE (lot_no, pair_index)
);
CREATE INDEX IF NOT EXISTS idx_rc_pair_order ON rc_pair (order_no);
CREATE INDEX IF NOT EXISTS idx_rc_pair_lot ON rc_pair (lot_no);

-- ----------------------------------------------------------------------------
-- 绑定世代：投产时 A 为 ACTIVE；改绑产生 HELD 的新世代，旧世代在旧指令全部
-- 撤回成功后转 SUPERSEDED、新世代转 ACTIVE。部分唯一索引保证一对至多一个 ACTIVE。
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS rc_binding (
    id             BIGSERIAL PRIMARY KEY,
    binding_no     VARCHAR(40)  NOT NULL UNIQUE,
    pair_no        VARCHAR(40)  NOT NULL,
    generation     INTEGER      NOT NULL,
    combo_no       VARCHAR(40)  NOT NULL,
    combo_code     VARCHAR(16)  NOT NULL,
    clean_minutes  INTEGER      NOT NULL,
    rinse_minutes  INTEGER      NOT NULL,
    total_minutes  INTEGER      NOT NULL,
    combo_hash     VARCHAR(64)  NOT NULL,
    -- AT_RELEASE / PAIR_REBIND / MANUAL_RESOLUTION
    source         VARCHAR(32)  NOT NULL,
    -- ACTIVE / HELD / SUPERSEDED / DISCARDED
    status         VARCHAR(16)  NOT NULL,
    changeover_no  VARCHAR(40),
    created_by     VARCHAR(128),
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    activated_at   TIMESTAMPTZ,
    UNIQUE (pair_no, generation)
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_rc_active_binding
    ON rc_binding (pair_no) WHERE status = 'ACTIVE';
CREATE INDEX IF NOT EXISTS idx_rc_binding_pair ON rc_binding (pair_no);

-- ----------------------------------------------------------------------------
-- 加工指令（不可变指令标识 + 不可变组合快照 + 工序履历 history_no）
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS rc_instruction (
    id                    BIGSERIAL PRIMARY KEY,
    instruction_no        VARCHAR(40)  NOT NULL UNIQUE,
    binding_no            VARCHAR(40)  NOT NULL,
    pair_no               VARCHAR(40)  NOT NULL,
    lot_no                VARCHAR(64)  NOT NULL,
    order_no              VARCHAR(64)  NOT NULL,
    step_seq              INTEGER      NOT NULL,
    step_code             VARCHAR(64)  NOT NULL,
    step_name             VARCHAR(128) NOT NULL,
    -- CLEAN / RINSE
    step_role             VARCHAR(8)   NOT NULL,
    -- 对应 lot_history.history_no（工序履历标识，重发新指令时沿用同一履历）
    history_no            VARCHAR(40)  NOT NULL,
    combo_no              VARCHAR(40)  NOT NULL,
    combo_code            VARCHAR(16)  NOT NULL,
    combo_hash            VARCHAR(64)  NOT NULL,
    duration_minutes      INTEGER      NOT NULL,
    -- HELD（替代指令暂存，未签发）/ ISSUED / RECEIVED_NOT_STARTED /
    -- STARTED / COMPLETED / WITHDRAWN
    status                VARCHAR(24)  NOT NULL DEFAULT 'HELD',
    equipment_no          VARCHAR(64),
    issued_by             VARCHAR(128),
    issued_at             TIMESTAMPTZ,
    received_by           VARCHAR(128),
    received_at           TIMESTAMPTZ,
    receive_count         INTEGER      NOT NULL DEFAULT 0,
    started_by            VARCHAR(128),
    started_at            TIMESTAMPTZ,
    start_receipt_no       VARCHAR(80)  UNIQUE,
    completed_by          VARCHAR(128),
    completed_at          TIMESTAMPTZ,
    complete_receipt_no   VARCHAR(80)  UNIQUE,
    -- 撤回态：NONE / SUCCESS / UNKNOWN
    withdraw_state        VARCHAR(16)  NOT NULL DEFAULT 'NONE',
    -- 设备模拟端脚本：NORMAL / UNKNOWN_ON_WITHDRAW / DROP_ON_WITHDRAW
    sim_withdraw_script   VARCHAR(32)  NOT NULL DEFAULT 'NORMAL',
    created_at            TIMESTAMPTZ  NOT NULL DEFAULT now(),
    row_version           BIGINT       NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_rc_ins_pair ON rc_instruction (pair_no);
CREATE INDEX IF NOT EXISTS idx_rc_ins_binding ON rc_instruction (binding_no);
CREATE INDEX IF NOT EXISTS idx_rc_ins_status ON rc_instruction (status);

-- 数据库层兜底：同一对工序的同一步骤角色，至多存在一张“在役（可执行）”指令。
-- 撤回未知时旧指令仍在役、新组合指令只能 HELD，因此不可能出现两张可同时执行的指令。
CREATE UNIQUE INDEX IF NOT EXISTS uq_rc_live_instruction
    ON rc_instruction (pair_no, step_role)
    WHERE status IN ('ISSUED', 'RECEIVED_NOT_STARTED', 'STARTED');

-- ----------------------------------------------------------------------------
-- 撤回单：调度员“确认撤回”的留痕 + 设备模拟端返回结果
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS rc_withdrawal (
    id                 BIGSERIAL PRIMARY KEY,
    withdrawal_no      VARCHAR(40)  NOT NULL UNIQUE,
    changeover_no      VARCHAR(40),
    instruction_no     VARCHAR(40)  NOT NULL,
    pair_no            VARCHAR(40)  NOT NULL,
    reason             VARCHAR(500),
    -- CONFIRMED（调度已确认，结果未明）/ SUCCESS（设备撤回成功）/ UNKNOWN（结果未知）
    status             VARCHAR(16)  NOT NULL DEFAULT 'CONFIRMED',
    confirmed_by       VARCHAR(128),
    confirmed_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    -- WITHDRAW_SUCCESS / RESULT_UNKNOWN / NETWORK_DROP / ALREADY_STARTED
    equipment_result   VARCHAR(24),
    result_detail      VARCHAR(1000),
    attempt_count      INTEGER      NOT NULL DEFAULT 1,
    last_attempt_at    TIMESTAMPTZ,
    created_at         TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_rc_wdr_instruction ON rc_withdrawal (instruction_no);

-- ----------------------------------------------------------------------------
-- 改绑（成对放行换组合）计划：旧指令清单 / 新指令清单 / 撤回与接收进度
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS rc_changeover (
    id                          BIGSERIAL PRIMARY KEY,
    changeover_no               VARCHAR(40)  NOT NULL UNIQUE,
    pair_no                     VARCHAR(40)  NOT NULL,
    order_no                    VARCHAR(64)  NOT NULL,
    from_binding_no             VARCHAR(40)  NOT NULL,
    to_binding_no               VARCHAR(40)  NOT NULL,
    target_combo_no             VARCHAR(40)  NOT NULL,
    reason                      VARCHAR(500),
    -- AWAIT_WITHDRAWAL / WITHDRAWN_ISSUED / BLOCKED_UNKNOWN / CANCELLED / REJECTED_STARTED
    status                      VARCHAR(24)  NOT NULL DEFAULT 'AWAIT_WITHDRAWAL',
    old_instruction_nos         TEXT         NOT NULL,
    new_instruction_nos         TEXT         NOT NULL,
    old_total                   INTEGER      NOT NULL DEFAULT 0,
    old_withdrawn               INTEGER      NOT NULL DEFAULT 0,
    -- 只有新指令全部取得机台 RECEIVED 确认才为 TRUE（改个库版本不算完成）
    new_equipment_confirmed     BOOLEAN      NOT NULL DEFAULT FALSE,
    created_by                  VARCHAR(128),
    created_at                  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at                  TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_rc_cov_pair ON rc_changeover (pair_no);
CREATE INDEX IF NOT EXISTS idx_rc_cov_status ON rc_changeover (status);

-- ----------------------------------------------------------------------------
-- 待人工核实项（撤回结果未知 / 网络中断等），并同步写 exception_todo
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS rc_manual_check (
    id              BIGSERIAL PRIMARY KEY,
    check_no        VARCHAR(40)  NOT NULL UNIQUE,
    -- WITHDRAW_UNKNOWN
    type            VARCHAR(48)  NOT NULL,
    pair_no         VARCHAR(40),
    instruction_no  VARCHAR(40),
    withdrawal_no   VARCHAR(40),
    order_no        VARCHAR(64),
    title           VARCHAR(255) NOT NULL,
    detail          VARCHAR(2000),
    -- OPEN / RESOLVED
    status          VARCHAR(16)  NOT NULL DEFAULT 'OPEN',
    -- OLD_WITHDRAWN / OLD_STILL_ACTIVE / OLD_STARTED
    resolution      VARCHAR(32),
    resolution_note VARCHAR(500),
    todo_no         VARCHAR(40),
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    resolved_by     VARCHAR(128),
    resolved_at     TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS idx_rc_mcheck_status ON rc_manual_check (status, id);

-- ----------------------------------------------------------------------------
-- 订单交付记录：成对工序全部完成后生成，记录每对实际采用的组合与加工分钟
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS rc_delivery (
    id               BIGSERIAL PRIMARY KEY,
    delivery_no      VARCHAR(40)  NOT NULL UNIQUE,
    order_no         VARCHAR(64)  NOT NULL UNIQUE,
    lot_no           VARCHAR(64),
    pair_count       INTEGER      NOT NULL,
    combos_used      VARCHAR(255) NOT NULL,
    processing_minutes INTEGER    NOT NULL,
    wafer_count      INTEGER      NOT NULL DEFAULT 0,
    detail_json      TEXT,
    delivered_by     VARCHAR(128),
    delivered_at     TIMESTAMPTZ  NOT NULL DEFAULT now()
);
