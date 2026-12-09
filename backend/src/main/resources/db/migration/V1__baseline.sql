CREATE TABLE users (
    id BIGINT NOT NULL AUTO_INCREMENT,
    account_code VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    password_hash VARCHAR(255) NOT NULL,
    role VARCHAR(16) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'ENABLED',
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uq_users_account (account_code),
    CONSTRAINT ck_users_account CHECK (
        CHAR_LENGTH(account_code) BETWEEN 4 AND 32
        AND REGEXP_LIKE(LEFT(account_code, 1), '[a-z]', 'c')
        AND NOT REGEXP_LIKE(account_code, '[^a-z0-9_]', 'c')
    ),
    CONSTRAINT ck_users_role CHECK (role IN ('LEARNER', 'ADMIN')),
    CONSTRAINT ck_users_status CHECK (status IN ('ENABLED', 'DISABLED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE knowledge_points (
    id BIGINT NOT NULL AUTO_INCREMENT,
    code VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    name VARCHAR(100) NOT NULL,
    sort_order SMALLINT NOT NULL,
    enabled TINYINT NOT NULL DEFAULT 1,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uq_kp_code (code),
    UNIQUE KEY uq_kp_order (sort_order),
    CONSTRAINT ck_kp_sort_order CHECK (sort_order > 0),
    CONSTRAINT ck_kp_enabled CHECK (enabled IN (0, 1))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE questions (
    id BIGINT NOT NULL AUTO_INCREMENT,
    code VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    knowledge_point_id BIGINT NOT NULL,
    question_type VARCHAR(16) NOT NULL,
    difficulty VARCHAR(8) NOT NULL,
    stem TEXT NOT NULL,
    options_json JSON NOT NULL,
    answer_keys_json JSON NOT NULL,
    explanation TEXT NULL,
    review_status VARCHAR(16) NOT NULL DEFAULT 'DRAFT',
    source_ref VARCHAR(255) NOT NULL,
    review_ref VARCHAR(255) NULL,
    revision INT NOT NULL DEFAULT 1,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uq_questions_code (code),
    KEY ix_question_candidates (knowledge_point_id, review_status, difficulty, id),
    KEY ix_question_admin (review_status, id),
    CONSTRAINT fk_questions_kp FOREIGN KEY (knowledge_point_id) REFERENCES knowledge_points (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT ck_questions_type CHECK (question_type IN ('SINGLE', 'MULTIPLE', 'TRUE_FALSE')),
    CONSTRAINT ck_questions_difficulty CHECK (difficulty IN ('EASY', 'MEDIUM', 'HARD')),
    CONSTRAINT ck_questions_review_status CHECK (review_status IN ('DRAFT', 'APPROVED', 'DISABLED')),
    CONSTRAINT ck_questions_revision CHECK (revision > 0),
    CONSTRAINT ck_questions_review_fields CHECK (
        review_status <> 'APPROVED' OR (
            review_ref IS NOT NULL AND CHAR_LENGTH(TRIM(review_ref)) > 0
            AND explanation IS NOT NULL AND CHAR_LENGTH(TRIM(explanation)) > 0
        )
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE practice_sessions (
    id BIGINT NOT NULL AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    mode VARCHAR(16) NOT NULL,
    scope_json JSON NOT NULL,
    target_count INT NOT NULL,
    completed_count INT NOT NULL DEFAULT 0,
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    started_at DATETIME(6) NOT NULL,
    ended_at DATETIME(6) NULL,
    end_reason VARCHAR(24) NULL,
    version BIGINT NOT NULL DEFAULT 0,
    active_user_id BIGINT GENERATED ALWAYS AS (CASE WHEN status = 'ACTIVE' THEN user_id ELSE NULL END) STORED,
    PRIMARY KEY (id),
    UNIQUE KEY uq_session_active (active_user_id),
    KEY ix_sessions_user_time (user_id, started_at, id),
    CONSTRAINT fk_sessions_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT ck_sessions_mode CHECK (mode IN ('SMART', 'SPECIAL', 'WRONG')),
    CONSTRAINT ck_sessions_status CHECK (status IN ('ACTIVE', 'COMPLETED', 'FINISHED', 'EXHAUSTED')),
    CONSTRAINT ck_sessions_counts CHECK (
        target_count BETWEEN 1 AND 120 AND completed_count BETWEEN 0 AND target_count
        AND (status <> 'COMPLETED' OR completed_count = target_count)
    ),
    CONSTRAINT ck_sessions_end_time CHECK (
        (status = 'ACTIVE' AND ended_at IS NULL)
        OR (status <> 'ACTIVE' AND ended_at IS NOT NULL AND ended_at >= started_at)
    ),
    CONSTRAINT ck_sessions_end_reason CHECK (
        end_reason IS NULL OR (status = 'COMPLETED' AND end_reason = 'TARGET_REACHED')
        OR (status = 'FINISHED' AND end_reason = 'USER_REQUEST')
        OR (status = 'EXHAUSTED' AND end_reason = 'CANDIDATE_EXHAUSTED')
    ),
    CONSTRAINT ck_sessions_version CHECK (version >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE session_items (
    id BIGINT NOT NULL AUTO_INCREMENT,
    session_id BIGINT NOT NULL,
    question_id BIGINT NOT NULL,
    knowledge_point_id BIGINT NOT NULL,
    sequence_no INT NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'ISSUED',
    question_revision INT NOT NULL,
    public_snapshot JSON NOT NULL,
    grading_snapshot JSON NOT NULL,
    context_snapshot JSON NOT NULL,
    recommendation_snapshot JSON NOT NULL,
    issued_at DATETIME(6) NOT NULL,
    resolved_at DATETIME(6) NULL,
    issued_session_id BIGINT GENERATED ALWAYS AS (CASE WHEN status = 'ISSUED' THEN session_id ELSE NULL END) STORED,
    PRIMARY KEY (id),
    UNIQUE KEY uq_item_issued (issued_session_id),
    UNIQUE KEY uq_item_question (session_id, question_id),
    UNIQUE KEY uq_item_sequence (session_id, sequence_no),
    KEY ix_item_question_time (question_id, issued_at, id),
    KEY ix_item_chapter_time (knowledge_point_id, issued_at, id),
    CONSTRAINT fk_items_session FOREIGN KEY (session_id) REFERENCES practice_sessions (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_items_question FOREIGN KEY (question_id) REFERENCES questions (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_items_kp FOREIGN KEY (knowledge_point_id) REFERENCES knowledge_points (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT ck_items_sequence CHECK (sequence_no >= 1),
    CONSTRAINT ck_items_status CHECK (status IN ('ISSUED', 'ANSWERED', 'SKIPPED', 'CANCELLED')),
    CONSTRAINT ck_items_revision CHECK (question_revision >= 1),
    CONSTRAINT ck_items_resolved_time CHECK (
        (status = 'ISSUED' AND resolved_at IS NULL)
        OR (status <> 'ISSUED' AND resolved_at IS NOT NULL AND resolved_at >= issued_at)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE answer_attempts (
    id BIGINT NOT NULL AUTO_INCREMENT,
    item_id BIGINT NOT NULL,
    selected_keys_json JSON NOT NULL,
    is_correct TINYINT NOT NULL,
    outcome_y DOUBLE NOT NULL,
    challenge_c DOUBLE NOT NULL,
    reward_r DOUBLE NOT NULL,
    scoring_version VARCHAR(32) NOT NULL,
    reward_version VARCHAR(32) NOT NULL,
    model_version_before BIGINT NOT NULL,
    model_version_after BIGINT NOT NULL,
    submitted_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uq_attempt_item (item_id),
    KEY ix_attempt_time (submitted_at, id),
    CONSTRAINT fk_attempts_item FOREIGN KEY (item_id) REFERENCES session_items (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT ck_attempts_outcome CHECK (is_correct IN (0, 1) AND outcome_y = is_correct),
    CONSTRAINT ck_attempts_challenge CHECK (challenge_c BETWEEN 0 AND 1),
    CONSTRAINT ck_attempts_reward CHECK (reward_r BETWEEN 0 AND 1 AND (outcome_y = 1 OR reward_r = 0)),
    CONSTRAINT ck_attempts_model_versions CHECK (
        model_version_before >= 0 AND model_version_after > 0 AND model_version_after - 1 = model_version_before
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE linucb_model_states (
    id BIGINT NOT NULL AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    knowledge_point_id BIGINT NOT NULL,
    feature_version VARCHAR(32) NOT NULL,
    policy_version VARCHAR(32) NOT NULL,
    a_matrix_json JSON NOT NULL,
    b_vector_json JSON NOT NULL,
    effective_updates BIGINT NOT NULL DEFAULT 0,
    version BIGINT NOT NULL DEFAULT 0,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uq_model_user_chapter (user_id, knowledge_point_id),
    KEY ix_models_kp (knowledge_point_id),
    CONSTRAINT fk_models_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_models_kp FOREIGN KEY (knowledge_point_id) REFERENCES knowledge_points (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT ck_models_counters CHECK (effective_updates >= 0 AND version >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE command_idempotency (
    id BIGINT NOT NULL AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    command_type VARCHAR(16) NOT NULL,
    idempotency_key VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_fingerprint BINARY(32) NOT NULL,
    fingerprint_version VARCHAR(16) NOT NULL,
    http_status SMALLINT NOT NULL,
    response_body_json JSON NOT NULL,
    resource_id BIGINT NOT NULL,
    completed_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uq_command_scope (user_id, command_type, idempotency_key),
    CONSTRAINT fk_commands_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT ck_commands_type CHECK (command_type IN ('START', 'ISSUE', 'SUBMIT', 'SKIP', 'END')),
    CONSTRAINT ck_commands_key CHECK (
        CHAR_LENGTH(idempotency_key) BETWEEN 1 AND 64
        AND NOT REGEXP_LIKE(idempotency_key, '[^A-Za-z0-9_-]', 'c')
    ),
    CONSTRAINT ck_commands_status CHECK (http_status IN (200, 201)),
    CONSTRAINT ck_commands_resource CHECK (resource_id > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
