CREATE INDEX users_username_prefix_idx ON users (username varchar_pattern_ops) WHERE is_active;
CREATE INDEX message_receipts_user_idx ON message_receipts(user_id, message_id);
