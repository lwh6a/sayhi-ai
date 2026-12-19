CREATE TABLE IF NOT EXISTS agent_thread (
    thread_id VARCHAR(36) PRIMARY KEY,
    project_id VARCHAR(100) NOT NULL,
    environment VARCHAR(50) NOT NULL,
    title VARCHAR(255) NOT NULL,
    closed BOOLEAN NOT NULL DEFAULT FALSE,
    updated_at BIGINT NOT NULL
);

CREATE TABLE IF NOT EXISTS agent_run (
    seq BIGINT AUTO_INCREMENT PRIMARY KEY,
    run_id VARCHAR(36) NOT NULL UNIQUE,
    thread_id VARCHAR(36) NOT NULL,
    project_id VARCHAR(100) NOT NULL,
    environment VARCHAR(50) NOT NULL,
    request_id VARCHAR(100) NOT NULL,
    payload_hash VARCHAR(64) NOT NULL,
    run_type VARCHAR(16) NOT NULL,
    role_name VARCHAR(50),
    message TEXT NOT NULL,
    status VARCHAR(16) NOT NULL,
    code_sha VARCHAR(64) NOT NULL,
    agent_sha VARCHAR(64) NOT NULL,
    config_hash VARCHAR(64) NOT NULL,
    pi_version VARCHAR(50) NOT NULL,
    created_at BIGINT NOT NULL,
    started_at BIGINT,
    finished_at BIGINT,
    failure VARCHAR(500),
    UNIQUE (project_id, environment, request_id),
    FOREIGN KEY (thread_id) REFERENCES agent_thread(thread_id),
    INDEX idx_queue (project_id, environment, status, seq),
    INDEX idx_thread (thread_id, seq)
);

CREATE TABLE IF NOT EXISTS agent_session (
    session_id VARCHAR(36) PRIMARY KEY,
    thread_id VARCHAR(36) NOT NULL,
    role_name VARCHAR(50) NOT NULL,
    context_hash VARCHAR(64) NOT NULL,
    active BOOLEAN NOT NULL,
    exchanges INT NOT NULL DEFAULT 0,
    session_tokens BIGINT NOT NULL DEFAULT 0,
    updated_at BIGINT NOT NULL,
    FOREIGN KEY (thread_id) REFERENCES agent_thread(thread_id),
    INDEX idx_session (thread_id, role_name, active)
);

CREATE TABLE IF NOT EXISTS agent_step (
    run_id VARCHAR(36) NOT NULL,
    step_no INT NOT NULL,
    role_name VARCHAR(50) NOT NULL,
    session_id VARCHAR(36) NOT NULL,
    status VARCHAR(16) NOT NULL,
    provider VARCHAR(100),
    model_name VARCHAR(160),
    prompt MEDIUMTEXT NOT NULL,
    answer MEDIUMTEXT,
    model_calls INT NOT NULL DEFAULT 0,
    tool_calls INT NOT NULL DEFAULT 0,
    failed_tools INT NOT NULL DEFAULT 0,
    compactions INT NOT NULL DEFAULT 0,
    usage_state VARCHAR(16),
    input_tokens BIGINT NOT NULL DEFAULT 0,
    output_tokens BIGINT NOT NULL DEFAULT 0,
    cache_read BIGINT NOT NULL DEFAULT 0,
    cache_write BIGINT NOT NULL DEFAULT 0,
    previous_tokens BIGINT NOT NULL DEFAULT 0,
    session_tokens BIGINT NOT NULL DEFAULT 0,
    started_at BIGINT NOT NULL,
    finished_at BIGINT,
    failure VARCHAR(500),
    PRIMARY KEY (run_id, step_no),
    FOREIGN KEY (run_id) REFERENCES agent_run(run_id),
    FOREIGN KEY (session_id) REFERENCES agent_session(session_id)
);

CREATE TABLE IF NOT EXISTS agent_attachment (
    run_id VARCHAR(36) NOT NULL,
    file_no INT NOT NULL,
    file_name VARCHAR(255) NOT NULL,
    size_bytes BIGINT NOT NULL,
    char_count INT NOT NULL,
    PRIMARY KEY (run_id, file_no),
    FOREIGN KEY (run_id) REFERENCES agent_run(run_id)
);

CREATE TABLE IF NOT EXISTS agent_run_policy (
    run_id VARCHAR(36) PRIMARY KEY,
    submitted_by VARCHAR(100) NOT NULL,
    models TEXT NOT NULL,
    run_token_limit BIGINT,
    decided_by VARCHAR(100),
    decision_note VARCHAR(500),
    decided_at BIGINT,
    FOREIGN KEY (run_id) REFERENCES agent_run(run_id)
);

CREATE TABLE IF NOT EXISTS agent_discussion (
    run_id VARCHAR(36) PRIMARY KEY,
    reply_limit INT NOT NULL,
    summary_requested BOOLEAN NOT NULL DEFAULT FALSE,
    FOREIGN KEY (run_id) REFERENCES agent_run(run_id)
);

CREATE TABLE IF NOT EXISTS agent_discussion_turn (
    run_id VARCHAR(36) NOT NULL,
    step_no INT NOT NULL,
    phase VARCHAR(16) NOT NULL,
    reply_to INT,
    ask_role VARCHAR(50),
    question TEXT,
    PRIMARY KEY (run_id, step_no),
    FOREIGN KEY (run_id, step_no) REFERENCES agent_step(run_id, step_no)
);

CREATE TABLE IF NOT EXISTS hub_feishu_message (
    seq BIGINT AUTO_INCREMENT PRIMARY KEY,
    scope_key VARCHAR(64) NOT NULL,
    message_id VARCHAR(120) NOT NULL,
    root_id VARCHAR(120),
    chat_id VARCHAR(120) NOT NULL,
    sender_id VARCHAR(120) NOT NULL,
    content MEDIUMTEXT,
    thread_id VARCHAR(36),
    run_id VARCHAR(36),
    delivery VARCHAR(16) NOT NULL,
    notice TEXT,
    step_sent INT NOT NULL DEFAULT 0,
    attempts INT NOT NULL DEFAULT 0,
    next_at BIGINT NOT NULL DEFAULT 0,
    UNIQUE (scope_key, message_id),
    FOREIGN KEY (run_id) REFERENCES agent_run(run_id),
    INDEX idx_feishu_delivery (scope_key, delivery, next_at, seq),
    INDEX idx_feishu_topic (scope_key, chat_id, seq)
);

CREATE TABLE IF NOT EXISTS hub_memory (
    memory_id VARCHAR(36) PRIMARY KEY,
    project_id VARCHAR(100) NOT NULL,
    environment VARCHAR(50) NOT NULL,
    audience VARCHAR(50) NOT NULL,
    content TEXT NOT NULL,
    source_run VARCHAR(36),
    author VARCHAR(100) NOT NULL,
    updated_at BIGINT NOT NULL,
    FOREIGN KEY (source_run) REFERENCES agent_run(run_id),
    INDEX idx_memory (project_id, environment, audience, updated_at)
);

CREATE TABLE IF NOT EXISTS hub_routine (
    project_id VARCHAR(100) NOT NULL,
    environment VARCHAR(50) NOT NULL,
    routine_name VARCHAR(48) NOT NULL,
    trigger_kind VARCHAR(16) NOT NULL,
    schedule_spec VARCHAR(128) NOT NULL,
    run_type VARCHAR(16) NOT NULL,
    role_name VARCHAR(50),
    instruction TEXT NOT NULL,
    enabled BOOLEAN NOT NULL,
    notify_group BOOLEAN NOT NULL,
    next_at BIGINT,
    last_at BIGINT,
    last_result VARCHAR(160),
    last_run VARCHAR(36),
    PRIMARY KEY (project_id, environment, routine_name),
    INDEX idx_routine (project_id, environment, enabled, next_at)
);

CREATE TABLE IF NOT EXISTS hub_trigger_run (
    run_id VARCHAR(36) PRIMARY KEY,
    routine_name VARCHAR(48) NOT NULL,
    trigger_kind VARCHAR(16) NOT NULL,
    fired_at BIGINT NOT NULL,
    delivery VARCHAR(16) NOT NULL,
    destination VARCHAR(64),
    attempts INT NOT NULL DEFAULT 0,
    next_at BIGINT NOT NULL DEFAULT 0,
    FOREIGN KEY (run_id) REFERENCES agent_run(run_id),
    INDEX idx_trigger_delivery (delivery, next_at)
);

CREATE TABLE IF NOT EXISTS agent_collab (
    run_id VARCHAR(36) PRIMARY KEY,
    state_version INT NOT NULL DEFAULT 0,
    approval_required BOOLEAN NOT NULL DEFAULT FALSE,
    frozen_at BIGINT,
    updated_at BIGINT NOT NULL,
    state_json MEDIUMTEXT NOT NULL,
    FOREIGN KEY (run_id) REFERENCES agent_run(run_id)
);

CREATE TABLE IF NOT EXISTS agent_run_execution (
    run_id VARCHAR(36) PRIMARY KEY,
    execution_id VARCHAR(36) NOT NULL,
    stop_by VARCHAR(100),
    stop_at BIGINT,
    FOREIGN KEY (run_id) REFERENCES agent_run(run_id)
);

CREATE TABLE IF NOT EXISTS agent_run_audit (
    event_id BIGINT AUTO_INCREMENT PRIMARY KEY,
    run_id VARCHAR(36) NOT NULL,
    occurred_at BIGINT NOT NULL,
    action_name VARCHAR(32) NOT NULL,
    actor VARCHAR(100) NOT NULL,
    run_status VARCHAR(24) NOT NULL,
    step_no INT,
    reason_code VARCHAR(48),
    FOREIGN KEY (run_id) REFERENCES agent_run(run_id),
    INDEX idx_audit_run (run_id, event_id)
);

CREATE TABLE IF NOT EXISTS agent_run_subject (
    run_id VARCHAR(36) PRIMARY KEY,
    source_kind VARCHAR(20) NOT NULL,
    source_id VARCHAR(100) NOT NULL,
    account VARCHAR(100) NOT NULL,
    FOREIGN KEY (run_id) REFERENCES agent_run(run_id)
);

-- 讨论仍由 agent_run 管理。这里只存开发阶段、受理范围和已核对的交付快照。
CREATE TABLE IF NOT EXISTS hub_development (
    run_id VARCHAR(36) PRIMARY KEY,
    chat_scope VARCHAR(64),
    profile_sha VARCHAR(64) NOT NULL,
    base_sha VARCHAR(64) NOT NULL,
    target_branch VARCHAR(255) NOT NULL,
    phase VARCHAR(24) NOT NULL,
    revision BIGINT NOT NULL DEFAULT 0,
    processing BOOLEAN NOT NULL DEFAULT FALSE,
    problem VARCHAR(300),
    due_at BIGINT,
    approval TEXT,
    review_id VARCHAR(64),
    board MEDIUMTEXT,
    updated_at BIGINT NOT NULL,
    FOREIGN KEY (run_id) REFERENCES agent_run(run_id),
    INDEX idx_development_queue (processing, due_at)
);

CREATE TABLE IF NOT EXISTS hub_development_event (
    event_id BIGINT AUTO_INCREMENT PRIMARY KEY,
    run_id VARCHAR(36) NOT NULL,
    occurred_at BIGINT NOT NULL,
    actor VARCHAR(120) NOT NULL,
    phase VARCHAR(24) NOT NULL,
    action_name VARCHAR(24) NOT NULL,
    review_id VARCHAR(64),
    note VARCHAR(500),
    FOREIGN KEY (run_id) REFERENCES hub_development(run_id),
    INDEX idx_development_history (run_id, event_id)
);
