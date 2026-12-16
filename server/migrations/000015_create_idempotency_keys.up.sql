-- 訊息的 Idempotency-Key：client 重送同一個 key 時，回原本那則訊息，不重複存
-- 跟訊息在同一個 transaction 寫入；超過 24 小時的由背景 worker 刪掉（見 created_at 索引）
-- message_id 用 CASCADE：壓測的清理會直接刪 messages（cmd/loadtest/setup.go）
CREATE TABLE idempotency_keys (
    user_id    BIGINT      NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    key        UUID        NOT NULL,
    message_id BIGINT      NOT NULL REFERENCES messages(id) ON DELETE CASCADE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, key)
);

CREATE INDEX idempotency_keys_created_at_idx ON idempotency_keys (created_at);
