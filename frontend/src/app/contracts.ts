export interface User {
  id: number;
  username: string;
  displayName: string;
  avatarUrl?: string;
}

export interface Presence { online: boolean; lastSeenAt?: string }

export interface Conversation {
  id: number;
  peerId: number;
  displayName: string;
  username: string;
  latestContent?: string;
  activityAt: string;
  unread: number;
}

export interface ConversationView { conversation: Conversation; presence?: Presence | null }

export interface Attachment {
  id: string;
  filename: string;
  mediaType: string;
  kind: 'IMAGE' | 'VOICE' | 'VIDEO' | 'FILE';
  sizeBytes: number;
}

export interface Message {
  id: number;
  conversationId: number;
  senderId: number;
  sequenceNumber: number;
  clientMessageId: string;
  content: string | null;
  createdAt: string;
  editedAt?: string;
  deletedAt?: string;
  deliveredAt?: string;
  readAt?: string;
  replyToMessageId?: number;
  replyPreview?: string;
  attachment?: Attachment;
}

export interface Change {
  revision: number;
  conversationId: number;
  messageId?: number;
  kind: 'HIDE' | 'DELETE' | 'EDIT' | 'MESSAGE' | 'RECEIPT' | 'READ_THROUGH' | 'CONVERSATION';
}

export interface SyncPage { highWater: number; nextRevision: number; changes: Change[] }

export interface Draft {
  conversationId: number;
  clientMessageId: string;
  content: string;
  replyToMessageId?: number;
  attachmentId?: string;
  attachmentName?: string;
}
