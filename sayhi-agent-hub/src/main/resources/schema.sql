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
    decided_by VARCHAR(100),
    decision_note VARCHAR(500),
    decided_at BIGINT,
    FOREIGN KEY (run_id) REFERENCES agent_run(run_id)
);
