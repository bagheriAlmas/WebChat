import { HttpErrorResponse } from '@angular/common/http';
import { computed, inject, Injectable, signal } from '@angular/core';
import { Api, describeError } from './api';
import { Change, ConversationView, Draft, Message, Presence, SyncPage, User } from './contracts';
import { ChatSocket } from './socket';

export interface Outgoing { draft: Draft; state: 'pending' | 'failed'; attempts: number; lastSent: number; correlation?: string }

@Injectable()
export class ChatState {
  private readonly api = inject(Api);
  private readonly socket = inject(ChatSocket);
  readonly connected = this.socket.connected;
  readonly conversations = signal<ConversationView[]>([]);
  readonly selected = signal<ConversationView | null>(null);
  readonly unread = signal(0);
  readonly messages = signal<Message[]>([]);
  readonly outgoing = signal<Outgoing[]>([]);
  readonly pending = computed(() => this.outgoing().filter(entry =>
    entry.draft.conversationId === this.selected()?.conversation.id &&
    !this.messages().some(message => message.clientMessageId === entry.draft.clientMessageId)));
  readonly blocks = signal<User[]>([]);
  readonly older = signal(false);
  readonly moreConversations = signal(false);
  readonly error = signal('');
  readonly typing = signal(false);
  readonly messageInvalidation = signal(0);

  private watermark?: number;
  private running = false;
  private listRequest = 0;
  private syncRequested = false;
  private syncing = false;
  private listTimer?: ReturnType<typeof setInterval>;
  private typingTimer?: ReturnType<typeof setTimeout>;
  private selection = 0;
  private readonly hidden = new Set<number>();
  private readonly delivery = new Map<number, number>();
  private readonly read = new Map<number, number>();

  start() {
    this.running = true;
    try {
      const entries: Outgoing[] = JSON.parse(sessionStorage.getItem(this.pendingKey()) ?? '[]');
      if (Array.isArray(entries)) this.outgoing.set(entries.map(entry => ({...entry, attempts: 0, lastSent: 0})));
    } catch { /* A damaged local draft cache must not prevent opening the chat. */ }
    this.socket.start((queue, body) => this.receive(queue, body), () => {
      this.outgoing.update(entries => entries.map(entry => ({...entry, lastSent: 0, attempts: 0})));
      this.queueSync();
    });
    this.listTimer = setInterval(() => { if (this.connected()) this.queueSync(); }, 6000);
    void this.loadLists().catch(error => this.report(error));
  }

  stop() {
    this.running = false;
    this.socket.stop();
    clearInterval(this.listTimer);
    clearTimeout(this.typingTimer);
  }

  report(error: unknown) { this.error.set(describeError(error)); }

  async loadLists(append = false) {
    const request = ++this.listRequest;
    const last = append ? this.conversations().at(-1)?.conversation : undefined;
    const query = last ? '?before=' + encodeURIComponent(last.activityAt) + '&beforeId=' + last.id : '';
    const [conversations, unread, blocks] = await Promise.all([
      this.api.get<ConversationView[]>('/api/conversations' + query),
      this.api.get<{count: number}>('/api/unread-count'),
      this.api.get<User[]>('/api/blocks')
    ]);
    if (!this.running || request !== this.listRequest) return;
    const entries = append ? [...this.conversations(), ...conversations] : conversations;
    this.conversations.set([...new Map(entries.map(view => [view.conversation.id, view])).values()]);
    this.moreConversations.set(conversations.length === 30);
    this.unread.set(unread.count);
    this.blocks.set(blocks);
    const id = this.selected()?.conversation.id;
    const selected = conversations.find(view => view.conversation.id === id);
    if (selected) this.selected.set(selected);
  }

  async select(conversation: ConversationView | null) {
    const current = this.selected()?.conversation.id;
    if (current && current === conversation?.conversation.id) return;
    if (current) this.socket.send('typing', {conversationId: current, typing: false});
    this.selection++;
    this.selected.set(conversation);
    this.messages.set([]);
    this.hidden.clear();
    this.delivery.clear();
    this.read.clear();
    this.typing.set(false);
    this.older.set(false);
    if (conversation) await this.loadHistory();
  }

  async open(user: User) {
    const conversation = await this.api.request<ConversationView>('POST', '/api/conversations', {userId: user.id});
    await this.select(conversation);
    await this.loadLists();
  }

  async loadHistory(older = false) {
    const id = this.selected()?.conversation.id;
    if (!id) return;
    const selection = this.selection;
    const oldest = older ? this.messages()[0]?.sequenceNumber : undefined;
    const messages = await this.api.get<Message[]>(`/api/conversations/${id}/messages` +
      (oldest ? '?beforeSequence=' + oldest : ''));
    if (this.selection !== selection) return;
    this.merge(messages);
    this.older.set(messages.length === 30);
  }

  async block(user: number, block: boolean) {
    await this.api.request<void>(block ? 'PUT' : 'DELETE', '/api/blocks/' + user);
    await this.loadLists();
  }

  submit(draft: Draft) {
    this.outgoing.update(entries => [...entries, {draft, state: 'pending', attempts: 0, lastSent: 0}]);
    this.persist();
    this.flushOutgoing();
  }

  retry(id: string) {
    this.outgoing.update(entries => entries.map(entry => entry.draft.clientMessageId === id
      ? {...entry, state: 'pending', lastSent: 0, attempts: 0} : entry));
    this.persist();
    this.flushOutgoing();
  }

  action(action: string, fields: object) {
    if (this.socket.send(action, fields)) return true;
    this.error.set('ارتباط قطع است. پس از اتصال دوباره تلاش کنید.');
    return false;
  }

  announceTyping(on: boolean) {
    const conversationId = this.selected()?.conversation.id;
    if (conversationId) this.socket.send('typing', {conversationId, typing: on});
  }

  markVisible(ids: number[]) { this.acknowledge('read', this.read, ids); }

  private acknowledge(action: 'read' | 'delivered', sent: Map<number, number>, ids: number[]) {
    const conversationId = this.selected()?.conversation.id;
    if (!conversationId || !this.connected()) return;
    const now = Date.now();
    const batch = ids.filter(id => now - (sent.get(id) ?? 0) > 10000).slice(0, 100);
    if (batch.length && this.socket.send(action, {conversationId, messageIds: batch})) {
      for (const id of batch) sent.set(id, now);
    }
  }

  private receive(queue: string, body: unknown) {
    if (!this.running) return;
    if (queue === 'errors') {
      const error = body as {code: string; correlationId?: string};
      this.outgoing.update(entries => entries.map(entry => error.correlationId && entry.correlation === error.correlationId
        ? {...entry, state: 'failed'} : entry));
      this.persist();
      this.report(error.code);
    } else if (queue === 'presence') {
      const event = body as {userId: number; state: Presence};
      const update = (view: ConversationView) => view.conversation.peerId === event.userId
        ? {...view, presence: event.state} : view;
      this.conversations.update(entries => entries.map(update));
      this.selected.update(view => view && update(view));
    } else if (queue === 'typing') {
      const event = body as {conversationId: number; type: string};
      if (event.conversationId !== this.selected()?.conversation.id) return;
      clearTimeout(this.typingTimer);
      this.typing.set(event.type === 'TYPING_STARTED');
      this.typingTimer = setTimeout(() => this.typing.set(false), 5500);
    } else {
      const sent = (body as {submission?: {clientMessageId: string; message?: Message}}).submission;
      if (sent) {
        this.outgoing.update(entries => entries.filter(entry => entry.draft.clientMessageId !== sent.clientMessageId));
        this.persist();
        if (sent.message?.conversationId === this.selected()?.conversation.id && sent.message) this.merge([sent.message]);
      }
      this.queueSync();
    }
  }

  private merge(messages: Message[], replaces: number[] = []) {
    const current = new Map(this.messages().map(message => [message.id, message]));
    for (const id of replaces) current.delete(id);
    for (const message of messages) if (!this.hidden.has(message.id)) current.set(message.id, message);
    const ordered = [...current.values()].sort((a, b) => a.sequenceNumber - b.sequenceNumber);
    this.messages.set(ordered);
    this.acknowledge('delivered', this.delivery, ordered
      .filter(message => message.senderId !== this.api.user()?.id && !message.deliveredAt && !message.deletedAt)
      .map(message => message.id));
  }

  private queueSync() {
    this.syncRequested = true;
    if (this.syncing) return;
    this.syncing = true;
    void this.syncLoop();
  }

  private async syncLoop() {
    try {
      while (this.syncRequested && this.running && this.connected()) {
        this.syncRequested = false;
        await this.synchronize();
      }
    } catch (error) {
      if (error instanceof HttpErrorResponse && error.error?.code === 'SYNC_RESET_REQUIRED') {
        this.watermark = undefined;
        this.queueSync();
      } else if (this.running) {
        this.report(error);
      }
    } finally {
      this.syncing = false;
      if (this.syncRequested && this.running && this.connected()) this.queueSync();
    }
  }

  private async synchronize() {
    if (this.watermark === undefined) {
      this.watermark = (await this.api.get<SyncPage>('/api/sync')).highWater;
      this.messages.set([]);
      await this.loadHistory();
      await this.loadLists();
    }
    let through: number | undefined;
    let changed = false;
    while (this.running && this.connected()) {
      const page: SyncPage = await this.api.get<SyncPage>('/api/sync?after=' + this.watermark +
        (through === undefined ? '' : '&through=' + through));
      through = page.highWater;
      await this.apply(page.changes);
      changed ||= page.changes.length > 0;
      this.watermark = page.nextRevision;
      if (this.watermark >= through) break;
    }
    if (changed) await this.loadLists();
    this.flushOutgoing();
    this.merge([]);
  }

  private async apply(changes: Change[]) {
    const conversation = this.selected()?.conversation.id;
    if (!conversation) return;
    const selection = this.selection;
    const relevant = changes.filter(change => change.conversationId === conversation);
    const ids = new Set(relevant.flatMap(change => change.messageId ? [change.messageId] : []));
    if (relevant.some(change => change.kind === 'READ_THROUGH')) {
      for (const message of this.messages()) ids.add(message.id);
    }
    for (const change of relevant) if (change.kind === 'HIDE' && change.messageId) this.hidden.add(change.messageId);
    const refreshReplies = new Set(relevant.filter(change =>
      ['EDIT', 'HIDE', 'DELETE'].includes(change.kind)).map(change => change.messageId));
    for (const message of this.messages()) {
      if (message.replyToMessageId && refreshReplies.has(message.replyToMessageId)) ids.add(message.id);
    }
    if (refreshReplies.size) this.messageInvalidation.update(value => value + 1);
    const pending = [...ids];
    for (let offset = 0; offset < pending.length; offset += 100) {
      const batch = pending.slice(offset, offset + 100);
      const messages = await this.api.get<Message[]>(`/api/conversations/${conversation}/messages/lookup?ids=` + batch.join(','));
      if (this.selection !== selection) return;
      this.merge(messages, batch);
    }
  }

  private flushOutgoing() {
    if (!this.running || !this.connected()) return;
    const now = Date.now();
    this.outgoing.update(entries => entries.map(entry => {
      if (entry.state === 'failed' || now - entry.lastSent < 12000) return entry;
      if (entry.attempts >= 3) return {...entry, state: 'failed'};
      const correlation = crypto.randomUUID();
      const {attachmentName, ...draft} = entry.draft;
      return this.socket.send('send', draft, correlation)
        ? {...entry, attempts: entry.attempts + 1, lastSent: now, correlation} : entry;
    }));
    this.persist();
  }

  private pendingKey() { return 'webchat-drafts-' + this.api.user()?.id; }

  private persist() {
    if (this.api.user()) sessionStorage.setItem(this.pendingKey(), JSON.stringify(this.outgoing()));
  }
}
