CREATE TABLE IF NOT EXISTS platform_project (
    project_key VARCHAR(160) PRIMARY KEY,
    display_name VARCHAR(100) NOT NULL,
    hub_port INT NOT NULL UNIQUE,
    enabled BOOLEAN NOT NULL,
    ask_mode VARCHAR(20) NOT NULL,
    review_mode VARCHAR(20) NOT NULL,
    token_limit BIGINT NOT NULL,
    agent_sha VARCHAR(64) NOT NULL,
    role_rules TEXT NOT NULL,
    updated_at BIGINT NOT NULL
);

CREATE TABLE IF NOT EXISTS platform_model_price (
    model_id VARCHAR(320) PRIMARY KEY,
    input_rate DECIMAL(18,6) NOT NULL,
    output_rate DECIMAL(18,6) NOT NULL,
    cache_read_rate DECIMAL(18,6) NOT NULL,
    cache_write_rate DECIMAL(18,6) NOT NULL
);

CREATE TABLE IF NOT EXISTS platform_detached (
    project_key VARCHAR(160) PRIMARY KEY
);
