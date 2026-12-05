ALTER TABLE messages DROP CONSTRAINT messages_type_check;
ALTER TABLE messages ADD CONSTRAINT messages_type_check
    CHECK (type IN ('TEXT', 'IMAGE', 'VOICE', 'VIDEO', 'FILE'));

CREATE TABLE message_attachments (
    id UUID PRIMARY KEY,
    conversation_id BIGINT NOT NULL,
    uploader_id BIGINT NOT NULL,
    message_id BIGINT UNIQUE,
    filename VARCHAR(200) NOT NULL,
    media_type VARCHAR(80) NOT NULL,
    kind VARCHAR(20) NOT NULL CHECK (kind IN ('IMAGE', 'VOICE', 'VIDEO', 'FILE')),
    size_bytes BIGINT NOT NULL CHECK (size_bytes > 0),
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT statement_timestamp(),
    purge_at TIMESTAMP WITH TIME ZONE DEFAULT (statement_timestamp() + INTERVAL '24 hours'),
    FOREIGN KEY (conversation_id, uploader_id) REFERENCES conversation_members(conversation_id, user_id),
    FOREIGN KEY (conversation_id, message_id) REFERENCES messages(conversation_id, id)
);
CREATE INDEX message_attachments_purge_idx ON message_attachments(purge_at) WHERE purge_at IS NOT NULL;
