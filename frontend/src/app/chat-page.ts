import { Component, DestroyRef, ElementRef, OnInit, ViewChild, computed, effect, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { Router } from '@angular/router';
import { Api } from './api';
import { ChatState } from './chat-state';
import { ConversationView, Message, User } from './contracts';

@Component({
  imports: [FormsModule],
  providers: [ChatState],
  templateUrl: './chat-page.html'
})
export class ChatPage implements OnInit {
  readonly api = inject(Api);
  readonly chat = inject(ChatState);
  private readonly router = inject(Router);
  private readonly destroy = inject(DestroyRef);
  @ViewChild('timeline') timeline?: ElementRef<HTMLElement>;

  readonly selectedBlocked = computed(() => this.chat.blocks().some(user =>
    user.id === this.chat.selected()?.conversation.peerId));
  readonly people = signal<User[]>([]);
  readonly results = signal<Message[]>([]);
  readonly searchedUsers = signal(false);
  readonly searchedMessages = signal(false);
  readonly reply = signal<Message | null>(null);
  readonly editing = signal<Message | null>(null);
  readonly file = signal<File | null>(null);
  readonly preview = signal('');
  readonly recording = signal(false);
  readonly uploading = signal(false);
  readonly progress = signal<number | null>(null);
  readonly recordingError = signal('');
  readonly searchingMessages = signal(false);
  userQuery = '';
  messageQuery = '';
  draft = '';
  private recorder?: MediaRecorder;
  private stream?: MediaStream;
  private recordingGeneration = 0;
  private upload?: AbortController;
  private destroyed = false;
  private typingTimeout?: ReturnType<typeof setTimeout>;
  private lastTyping = 0;
  private lastTail?: number;
  private forcedScroll = false;
  private readTimer?: ReturnType<typeof setTimeout>;

  constructor() {
    this.destroy.onDestroy(() => {
      this.destroyed = true;
      this.chat.stop();
      this.clearFile();
      this.clearRecording();
      clearTimeout(this.typingTimeout);
      clearTimeout(this.readTimer);
    });

    effect(() => {
      if (!this.api.user()) void this.router.navigate(['/login']);
    });

    effect(() => {
      if (this.chat.messageInvalidation()) {
        this.results.set([]);
        this.searchedMessages.set(false);
      }
    });

    effect(() => {
      const messages = this.chat.messages();
      const last = messages.at(-1)?.id;
      const element = this.timeline?.nativeElement;
      const atEnd = !element || element.scrollHeight - element.scrollTop - element.clientHeight < 110;
      const follow = this.forcedScroll || (atEnd && this.lastTail !== last);
      this.lastTail = last;
      this.forcedScroll = false;
      requestAnimationFrame(() => {
        if (this.destroyed) return;
        const timeline = this.timeline?.nativeElement;
        if (timeline && follow) timeline.scrollTop = timeline.scrollHeight;
        this.queueRead();
      });
    });
  }

  ngOnInit() { this.chat.start(); }

  async signOut() {
    await this.attempt(() => this.api.logout());
  }

  async select(conversation: ConversationView | null) {
    if (conversation?.conversation.id === this.chat.selected()?.conversation.id) return;
    this.resetComposer();
    this.forcedScroll = true;
    await this.attempt(() => this.chat.select(conversation));
  }

  async toggleBlock() {
    const peer = this.chat.selected()?.conversation.peerId;
    if (peer) await this.attempt(() => this.chat.block(peer, !this.selectedBlocked()));
  }

  async findUsers() {
    if (this.userQuery.trim().length < 2) return;
    await this.attempt(async () => {
      this.people.set(await this.api.get<User[]>('/api/users/search?q=' + encodeURIComponent(this.userQuery.trim())));
      this.searchedUsers.set(true);
    });
  }

  async open(user: User) {
    this.resetComposer();
    this.people.set([]);
    this.searchedUsers.set(false);
    this.userQuery = '';
    this.forcedScroll = true;
    await this.attempt(() => this.chat.open(user));
  }

  async findMessages() {
    const id = this.chat.selected()?.conversation.id;
    if (!id || this.messageQuery.trim().length < 2) return;
    await this.attempt(async () => {
      const matches = await this.api.get<Message[]>(`/api/conversations/${id}/messages/search?q=` +
        encodeURIComponent(this.messageQuery.trim()));
      if (this.chat.selected()?.conversation.id === id) {
        this.results.set(matches);
        this.searchedMessages.set(true);
      }
    });
  }

  async loadOlder() {
    const timeline = this.timeline?.nativeElement;
    const height = timeline?.scrollHeight ?? 0;
    await this.attempt(() => this.chat.loadHistory(true));
    requestAnimationFrame(() => { if (timeline) timeline.scrollTop += timeline.scrollHeight - height; });
  }

  beginEdit(message: Message) {
    this.reply.set(null);
    this.clearFile();
    this.editing.set(message);
    this.draft = message.content ?? '';
  }

  async send() {
    const id = this.chat.selected()?.conversation.id;
    if (!id || this.uploading() || this.recording()) return;
    const edit = this.editing();
    const file = this.file();
    const content = this.draft.trim();
    if (!content && !file && !edit?.attachment) return;
    await this.attempt(async () => {
      if (edit) {
        if (!this.chat.action('edit', {conversationId: id, messageId: edit.id, content})) return;
      } else {
        const generation = this.recordingGeneration;
        const replyToMessageId = this.reply()?.id;
        let attachment;
        if (file) {
          const controller = new AbortController();
          this.upload = controller;
          this.uploading.set(true);
          this.progress.set(null);
          try {
            attachment = await this.api.upload(id, file, percent => this.progress.set(percent), controller.signal);
            if (controller.signal.aborted || this.chat.selected()?.conversation.id !== id ||
                generation !== this.recordingGeneration) return;
          } catch (error) {
            if (controller.signal.aborted) return;
            throw error;
          } finally {
            if (this.upload === controller) {
              this.upload = undefined;
              this.uploading.set(false);
            }
          }
        }
        this.forcedScroll = true;
        this.chat.submit({conversationId: id, clientMessageId: crypto.randomUUID(), content,
          replyToMessageId, attachmentId: attachment?.id, attachmentName: attachment?.filename});
        requestAnimationFrame(() => {
          const timeline = this.timeline?.nativeElement;
          if (timeline) timeline.scrollTop = timeline.scrollHeight;
        });
      }
      this.draft = '';
      this.reply.set(null);
      this.editing.set(null);
      this.clearFile();
      this.stopTyping();
    });
  }

  pick(event: Event) {
    const input = event.target as HTMLInputElement;
    const file = input.files?.[0];
    if (file) this.choose(file);
    input.value = '';
  }

  clearFile() {
    this.upload?.abort();
    if (this.preview()) URL.revokeObjectURL(this.preview());
    this.preview.set('');
    this.file.set(null);
  }

  private choose(file: File) {
    this.clearFile();
    this.file.set(file);
    if (/^(image\/(png|jpeg|gif|webp)$|audio\/|video\/)/.test(file.type)) {
      this.preview.set(URL.createObjectURL(file));
    }
  }

  async toggleRecording() {
    if (this.recorder?.state === 'recording') {
      this.recorder.stop();
      return;
    }
    this.recordingError.set('');
    if (!navigator.mediaDevices?.getUserMedia || typeof MediaRecorder === 'undefined') {
      this.recordingError.set('ضبط میکروفن در دسترس نیست. فایل صوتی انتخاب کنید.');
      return;
    }
    const generation = ++this.recordingGeneration;
    try {
      const stream = await navigator.mediaDevices.getUserMedia({audio: true});
      if (this.destroyed || generation !== this.recordingGeneration) {
        stream.getTracks().forEach(track => track.stop());
        return;
      }
      this.stream = stream;
      const type = ['audio/webm;codecs=opus', 'audio/ogg;codecs=opus', 'audio/mp4']
        .find(mime => MediaRecorder.isTypeSupported(mime));
      const recorder = new MediaRecorder(stream, type ? {mimeType: type} : undefined);
      this.recorder = recorder;
      const pieces: Blob[] = [];
      let size = 0;
      recorder.ondataavailable = event => {
        size += event.data.size;
        if (size <= 50 * 1024 * 1024 && event.data.size) pieces.push(event.data);
        else if (recorder.state === 'recording') recorder.stop();
      };
      recorder.onstop = () => {
        stream.getTracks().forEach(track => track.stop());
        if (generation !== this.recordingGeneration) return;
        this.stream = undefined;
        this.recorder = undefined;
        this.recording.set(false);
        if (size > 50 * 1024 * 1024) {
          this.recordingError.set('حجم وویس ضبط‌شده بیش از حد مجاز است.');
        } else if (pieces.length) {
          const mime = recorder.mimeType;
          const extension = mime.includes('ogg') ? 'ogg' : mime.includes('mp4') ? 'm4a' : 'webm';
          this.choose(new File(pieces, 'voice-' + Date.now() + '.' + extension, {type: mime}));
        }
      };
      recorder.onerror = () => {
        if (generation !== this.recordingGeneration) return;
        this.clearRecording();
        this.recordingError.set('ضبط انجام نشد. دوباره تلاش کنید یا فایل صوتی انتخاب کنید.');
      };
      recorder.start(1000);
      this.recording.set(true);
    } catch {
      if (generation !== this.recordingGeneration) return;
      this.clearRecording();
      this.recordingError.set('دسترسی به میکروفن ممکن نشد. می‌توانید فایل صوتی انتخاب کنید.');
    }
  }

  typing() {
    if (!this.draft.trim()) { this.stopTyping(); return; }
    if (Date.now() - this.lastTyping > 1500) {
      this.chat.announceTyping(true);
      this.lastTyping = Date.now();
    }
    clearTimeout(this.typingTimeout);
    this.typingTimeout = setTimeout(() => this.stopTyping(), 2500);
  }

  private stopTyping() {
    if (this.lastTyping) this.chat.announceTyping(false);
    this.lastTyping = 0;
    clearTimeout(this.typingTimeout);
  }

  queueRead() {
    clearTimeout(this.readTimer);
    this.readTimer = setTimeout(() => {
      const timeline = this.timeline?.nativeElement;
      if (!timeline || document.visibilityState !== 'visible' || !document.hasFocus()) return;
      const bounds = timeline.getBoundingClientRect();
      const top = Math.max(0, bounds.top), bottom = Math.min(innerHeight, bounds.bottom);
      if (bottom <= top) return;
      const candidate = new Set(this.chat.messages().filter(message =>
        message.senderId !== this.api.user()?.id && !message.readAt && !message.deletedAt).map(message => message.id));
      const visible = [...timeline.querySelectorAll<HTMLElement>('[data-message-id]')].filter(node => {
        const rect = node.getBoundingClientRect();
        return candidate.has(Number(node.dataset['messageId'])) && rect.bottom > top && rect.top < bottom;
      });
      this.chat.markVisible(visible.map(node => Number(node.dataset['messageId'])));
    }, 250);
  }

  url(message: Message) {
    return `/api/conversations/${message.conversationId}/attachments/${message.attachment?.id}`;
  }

  label(message: Message) { return message.content || message.attachment?.filename || 'پیام حذف شده'; }

  initials(name: string) { return Array.from(name.trim()).slice(0, 2).join(''); }

  size(bytes: number) {
    return bytes < 1024 * 1024 ? (bytes / 1024).toFixed(1) + ' کیلوبایت' : (bytes / (1024 * 1024)).toFixed(1) + ' مگابایت';
  }

  time(value: string) {
    return new Intl.DateTimeFormat('fa', {hour: '2-digit', minute: '2-digit'}).format(new Date(value));
  }

  async attempt(task: () => Promise<unknown>) {
    this.chat.error.set('');
    try { await task(); } catch (error) { this.chat.report(error); }
  }

  private resetComposer() {
    this.stopTyping();
    this.clearRecording();
    this.clearFile();
    this.reply.set(null);
    this.editing.set(null);
    this.results.set([]);
    this.searchedMessages.set(false);
    this.searchingMessages.set(false);
    this.messageQuery = '';
    this.draft = '';
  }

  private clearRecording() {
    this.recordingGeneration++;
    if (this.recorder?.state === 'recording') this.recorder.stop();
    this.stream?.getTracks().forEach(track => track.stop());
    this.recorder = undefined;
    this.stream = undefined;
    this.recording.set(false);
  }
}
