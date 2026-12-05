"use strict";

const byId = id => document.getElementById(id);
const viewer = Number(document.querySelector('meta[name="viewer"]').content);
const csrf = document.querySelector('meta[name="csrf-token"]').content;
const csrfHeader = document.querySelector('meta[name="csrf-header"]').content;
const localKey = "webchat-pending-" + viewer;
const pending = new Map(JSON.parse(sessionStorage.getItem(localKey) || "[]"));
const rows = new Map();
const seen = new Map();
const liveRevisions = new Map();
const deliveries = new Map();
const thread = byId("messages");
let selected = null, reply = null, connecting = false, socket = null, ready = false;
let revision = null, refresh = null, heartbeat = null, lastFrame = 0, reconnect = null;
let tail = Promise.resolve(), conversationCursor = null, olderCursor = null, generation = 0;
let reading = null, deliveryTimer = null, typingTimer = null, lastTyping = 0;
let remoteTypingTimer = null, frameBuffer = "", reconnectDelay = 1000, syncQueued = false;

let chosenFile = null, previewUrl = null, uploadRequest = null, submitting = false;
let recorder = null, recordingStream = null, recordingAttempt = 0;

async function request(path, options = {}, retry = true) {
  const response = await fetch(path, {
    ...options,
    headers: {...options.headers, ...(options.method ? {[csrfHeader]: csrf} : {})}
  });
  if (response.status === 401 && retry) {
    const rotate = async () => {
      // A different tab may already have rotated the shared cookie.
      if ((await fetch("/api/users/me")).ok) return true;
      return (await fetch("/browser/refresh", {method: "POST", headers: {[csrfHeader]: csrf}})).ok;
    };
    refresh ??= (navigator.locks ? navigator.locks.request("webchat-refresh", rotate) : rotate())
      .finally(() => { refresh = null; });
    if (await refresh) return request(path, options, false);
    window.location.assign("/login");
  }
  if (!response.ok) {
    const problem = await response.json().catch(() => ({}));
    throw new Error(problem.code || "REQUEST_FAILED");
  }
  return response.status === 204 ? null : response.json();
}

function notice(message) {
  const label = byId("chat-error");
  label.hidden = !message;
  label.textContent = message || "";
}

function showError(error) {
  notice(error.message);
}

function button(label, action) {
  const element = document.createElement("button");
  element.type = "button";
  element.textContent = label;
  element.addEventListener("click", () => Promise.resolve().then(action).catch(showError));
  return element;
}

function item(list, content) {
  const node = document.createElement("li");
  node.append(content);
  list.append(node);
  return node;
}

function sendFrame(command, headers = {}, body = "") {
  const fields = Object.entries(headers).map(([name, value]) => name + ":" + value);
  socket.send([command, ...fields, "", body].join("\n") + "\0");
}

function command(destination, payload, correlationId = crypto.randomUUID()) {
  if (!ready || socket?.readyState !== WebSocket.OPEN) return false;
  sendFrame("SEND", {destination: "/app/chat." + destination, "content-type": "application/json"},
    JSON.stringify({...payload, correlationId}));
  return true;
}

async function connect() {
  if (connecting || socket) return;
  connecting = true;
  try {
    const {token} = await request("/api/socket-csrf");
    const scheme = location.protocol === "https:" ? "wss:" : "ws:";
    const current = new WebSocket(scheme + "//" + location.host + "/ws", "v12.stomp");
    socket = current;
    frameBuffer = "";
    current.onopen = () => sendFrame("CONNECT", {"accept-version": "1.2", host: location.host,
      "heart-beat": "10000,10000", "X-XSRF-TOKEN": token});
    current.onmessage = event => {
      lastFrame = Date.now();
      frameBuffer += event.data;
      if (frameBuffer.length > 262144) {
        current.close();
        return;
      }
      let end;
      while ((end = frameBuffer.indexOf("\0")) >= 0) {
        const frame = frameBuffer.slice(0, end).trimStart();
        frameBuffer = frameBuffer.slice(end + 1);
        handleFrame(frame);
      }
      if (!frameBuffer.trim()) frameBuffer = "";
    };
    current.onerror = () => current.close();
    current.onclose = () => {
      if (socket !== current) return;
      clearInterval(heartbeat);
      socket = null;
      ready = false;
      deliveries.clear();
      seen.clear();
      byId("connection").textContent = "اتصال قطع شد؛ در حال تلاش مجدد";
      clearTimeout(reconnect);
      reconnect = setTimeout(connect, reconnectDelay);
      reconnectDelay = Math.min(15000, reconnectDelay * 2);
    };
  } catch (error) {
    showError(error);
    reconnect = setTimeout(connect, reconnectDelay);
  } finally {
    connecting = false;
  }
}

function handleFrame(frame) {
  const separator = frame.indexOf("\n\n");
  if (separator < 0) return;
  const [type, ...headerRows] = frame.slice(0, separator).split("\n");
  const headers = Object.fromEntries(headerRows.map(header => {
    const split = header.indexOf(":");
    return [header.slice(0, split), header.slice(split + 1)];
  }));
  if (type === "CONNECTED") {
    const queues = ["messages", "message-status", "presence", "typing", "message-events", "errors"];
    for (const queue of queues) {
      sendFrame("SUBSCRIBE", {id: queue, destination: "/user/queue/" + queue, ack: "auto"});
    }
    const [serverSend, serverReceive] = (headers["heart-beat"] || "10000,10000").split(",").map(Number);
    const sendInterval = Math.max(10000, serverReceive);
    const receiveInterval = Math.max(10000, serverSend);
    heartbeat = setInterval(() => {
      if (serverSend && Date.now() - lastFrame > receiveInterval * 3.5) socket?.close();
      else if (serverReceive && socket?.readyState === WebSocket.OPEN) socket.send("\n");
    }, sendInterval);
    ready = true;
    reconnectDelay = 1000;
    byId("connection").textContent = "متصل";
    queueSync();
    return;
  }
  if (type === "ERROR") {
    socket?.close();
    return;
  }
  if (type !== "MESSAGE") return;
  try {
    const data = JSON.parse(frame.slice(separator + 2));
    if (data.revision != null) {
      if (data.message && data.conversationId === selected?.conversation.id
          && data.revision > (liveRevisions.get(data.messageId) ?? revision ?? 0)) {
        liveRevisions.set(data.messageId, data.revision);
        rows.set(data.messageId, data.message);
        trackDelivery(data.message);
        render();
      }
      queueSync();
    } else if (data.submission) {
      pending.delete(data.submission.clientMessageId);
      savePending();
      if (data.submission.message && selected?.conversation.id === data.submission.conversationId) {
        rows.set(data.submission.id, data.submission.message);
      }
      render();
    } else if (data.state && selected?.conversation.peerId === data.userId) {
      selected.presence = data.state;
      showPresence();
    } else if (data.type?.startsWith("TYPING_") && selected?.conversation.id === data.conversationId) {
      clearTimeout(remoteTypingTimer);
      byId("typing").textContent = data.type === "TYPING_STARTED" ? "در حال نوشتن…" : "";
      remoteTypingTimer = setTimeout(() => { byId("typing").textContent = ""; }, 5500);
    } else if (data.code) {
      for (const entry of pending.values()) if (entry.correlationId === data.correlationId) entry.failed = true;
      savePending();
      notice(data.code);
      render();
    }
  } catch (error) {
    showError(error);
  }
}

function enqueue(operation) {
  tail = tail.then(operation).catch(showError);
}

function queueSync() {
  if (syncQueued) return;
  syncQueued = true;
  enqueue(async () => {
    syncQueued = false;
    await synchronize();
  });
}

async function synchronize() {
  if (!ready) return;
  if (revision === null) {
    revision = (await request("/api/sync")).highWater;
    await refreshLists();
    if (selected) await loadNewest();
    // STOMP's simple broker does not provide SUBSCRIBE receipts. Reconcile over REST below and periodically.
  }
  let through, changed = false;
  try {
    do {
      const cursor = through === undefined ? "" : "&through=" + through;
      const page = await request("/api/sync?after=" + revision + cursor);
      through = page.highWater;
      const current = selected?.conversation.id;
      const updates = page.changes.filter(change => change.conversationId === current);
      if (updates.length) await applyChanges(current, updates);
      changed ||= page.changes.length > 0;
      revision = page.nextRevision;
    } while (revision < through);
    if (changed) await refreshLists();

    for (const entry of pending.values()) {
      if (entry.failed) continue;
      if (entry.lastSentSocket !== socket || Date.now() - entry.lastSentAt >= 12000) {
        if ((entry.attempts ?? 0) >= 3 && entry.lastSentSocket === socket) {
          entry.failed = true;
          savePending();
          render();
        } else {
          submitPending(entry);
        }
      }
    }
    flushDelivery();
    queueReads();
  } catch (error) {
    if (error.message !== "SYNC_RESET_REQUIRED") throw error;
    revision = null;
    rows.clear();
    await synchronize();
  }
}

async function applyChanges(conversationId, changes) {
  const updateIds = new Set(changes.filter(change => change.messageId != null).map(change => change.messageId));
  if (changes.some(change => change.kind === "READ_THROUGH")) {
    for (const id of rows.keys()) updateIds.add(id);
  }
  const ids = [...updateIds];
  for (let start = 0; start < ids.length; start += 100) {
    const batch = ids.slice(start, start + 100);
    const latest = await request("/api/conversations/" + conversationId + "/messages/lookup?ids=" + batch.join(","));
    if (selected?.conversation.id !== conversationId) return;
    for (const id of batch) {
      rows.delete(id);
      deliveries.delete(id);
    }
    for (const message of latest) {
      rows.set(message.id, message);
      trackDelivery(message);
    }
  }
  if (selected?.conversation.id !== conversationId) return;
  for (const change of changes) {
    if (!["HIDE", "DELETE", "EDIT"].includes(change.kind)) continue;
    byId("search-results").replaceChildren();
    if (reply === change.messageId) {
      reply = null;
      byId("reply").hidden = true;
    }
    for (const message of rows.values()) {
      if (message.replyToMessageId === change.messageId) {
        message.replyPreview = messageLabel(rows.get(change.messageId)).slice(0, 180) || null;
      }
    }
  }
  render();
}

async function refreshLists(append = false) {
  const earlier = append ? conversationCursor : null;
  const query = earlier ? "?before=" + encodeURIComponent(earlier.activityAt) + "&beforeId=" + earlier.id : "";
  const [list, count, blocks] = await Promise.all([
    request("/api/conversations" + query), request("/api/unread-count"), request("/api/blocks")
  ]);
  if (!append) byId("conversations").replaceChildren();
  for (const view of list) {
    const conversation = view.conversation;
    const label = conversation.displayName + (conversation.unread ? " (" + conversation.unread + ")" : "");
    item(byId("conversations"), button(label, () => select(view)));
    if (selected?.conversation.id === conversation.id) {
      selected = view;
      showPresence();
    }
  }
  conversationCursor = list.length === 30 ? list.at(-1).conversation : null;
  byId("more-conversations").hidden = !conversationCursor;
  byId("unread").textContent = count.count ? "(" + count.count + ")" : "";
  byId("blocks").replaceChildren();
  for (const user of blocks) {
    item(byId("blocks"), button("رفع مسدودی " + user.displayName, async () => {
      await request("/api/blocks/" + user.id, {method: "DELETE"});
      await refreshLists();
    }));
  }
}

async function select(view) {
  stopTyping();
  discardRecording();
  clearAttachment();
  selected = view;
  generation++;
  reply = null;
  byId("reply").hidden = true;
  byId("typing").textContent = "";
  byId("search-results").replaceChildren();
  rows.clear();
  liveRevisions.clear();
  seen.clear();
  deliveries.clear();
  byId("thread").hidden = false;
  byId("empty-chat").hidden = true;
  byId("peer-name").textContent = view.conversation.displayName;
  showPresence();
  await loadNewest();
  thread.scrollTop = thread.scrollHeight;
}

function showPresence() {
  const state = selected?.presence;
  byId("presence").textContent = state?.online ? "آنلاین" : state?.lastSeenAt
    ? "آخرین بازدید: " + new Date(state.lastSeenAt).toLocaleString("fa") : "";
}

async function loadNewest(before = null) {
  if (!selected) return;
  const current = generation;
  const id = selected.conversation.id;
  const query = before === null ? "" : "?beforeSequence=" + before;
  const list = await request("/api/conversations/" + id + "/messages" + query);
  if (current !== generation) return;
  for (const message of list) {
    rows.set(message.id, message);
    trackDelivery(message);
  }
  olderCursor = list.length === 30 ? list.at(-1).sequenceNumber : null;
  byId("older").hidden = !olderCursor;
  render();
}

function render() {
  if (!selected) return;
  const wasAtBottom = thread.scrollHeight - thread.scrollTop - thread.clientHeight < 48;
  for (const node of [...thread.children]) {
    if (!node.dataset.message || !rows.has(Number(node.dataset.message))) node.remove();
  }
  const previous = new Map([...thread.children].map(node => [node.dataset.message, node]));
  let position = thread.firstElementChild;
  for (const message of [...rows.values()].sort((a, b) => a.sequenceNumber - b.sequenceNumber)) {
    const key = String(message.id);
    let node = previous.get(key);
    previous.delete(key);
    const signature = JSON.stringify([message.content, message.deletedAt, message.replyPreview, message.attachment]);
    if (node?.dataset.signature === signature) {
      updateReceipt(node.querySelector(".receipt"), message);
      if (node !== position) thread.insertBefore(node, position);
      position = node.nextElementSibling;
      continue;
    }
    const replacement = document.createElement("li");
    if (node === position) position = node?.nextElementSibling ?? null;
    node?.remove();
    node = replacement;
    thread.insertBefore(node, position);
    node.dataset.message = key;
    node.dataset.signature = signature;
    if (message.senderId === viewer) node.classList.add("own");
    if (message.replyToMessageId && !message.deletedAt) {
      const preview = document.createElement("small");
      preview.textContent = message.replyPreview || "پیام مرجع در دسترس نیست";
      node.append(preview);
    }
    const body = document.createElement("p");
    body.textContent = message.deletedAt ? "پیام حذف شد" : message.content;
    if (body.textContent) node.append(body);
    if (message.attachment && !message.deletedAt) renderAttachment(node, message);
    if (message.senderId === viewer && !message.deletedAt) {
      const status = document.createElement("small");
      status.classList.add("receipt");
      updateReceipt(status, message);
      node.append(status);
    }
    if (!message.deletedAt) {
      node.append(button("پاسخ", () => {
        reply = message.id;
        byId("reply").replaceChildren(document.createTextNode("پاسخ به: " + messageLabel(message).slice(0, 100)),
          button("لغو", () => { reply = null; byId("reply").hidden = true; }));
        byId("reply").hidden = false;
        byId("draft").focus();
      }));
    }
    node.append(button("حذف برای من", () => command("delete", {
      conversationId: message.conversationId, messageId: message.id, mode: "DELETE_FOR_ME"
    })));
    if (message.senderId === viewer && !message.deletedAt) {
      node.append(button("ویرایش", () => {
        const edited = window.prompt("متن جدید", message.content);
        if (edited !== null && (edited.trim() || message.attachment)) command("edit", {conversationId: message.conversationId, messageId: message.id, content: edited});
      }), button("حذف برای همه", () => command("delete", {
        conversationId: message.conversationId, messageId: message.id, mode: "DELETE_FOR_EVERYONE"
      })));
    }
  }
  for (const node of previous.values()) node.remove();
  for (const entry of pending.values()) {
    if (entry.conversationId !== selected.conversation.id || [...rows.values()].some(row => row.clientMessageId === entry.clientMessageId)) continue;
    const node = item(thread, document.createTextNode((entry.content || entry.attachmentName || "") + (entry.failed ? " · ارسال ناموفق" : " · در انتظار ارسال")));
    node.classList.add("own");
    if (entry.failed) node.append(button("تلاش مجدد", () => {
      entry.attempts = 0;
      submitPending(entry);
    }));
  }
  if (wasAtBottom) thread.scrollTop = thread.scrollHeight;
  queueReads();
}

function savePending() {
  sessionStorage.setItem(localKey, JSON.stringify([...pending].map(([key, {lastSentSocket, ...entry}]) => [key, entry])));
}

function submitPending(entry) {
  entry.failed = false;
  entry.correlationId = crypto.randomUUID();
  const {clientMessageId, conversationId, content, replyToMessageId, attachmentId} = entry;
  if (command("send", {clientMessageId, conversationId, content, replyToMessageId, attachmentId}, entry.correlationId)) {
    entry.attempts = entry.lastSentSocket === socket ? (entry.attempts ?? 0) + 1 : 1;
    entry.lastSentSocket = socket;
    entry.lastSentAt = Date.now();
  }
  savePending();
  render();
}

function trackDelivery(message) {
  if (message.senderId === viewer || message.deletedAt || message.deliveredAt) {
    deliveries.delete(message.id);
    return;
  }
  if (!deliveries.has(message.id)) deliveries.set(message.id, 0);
  if (deliveryTimer === null) deliveryTimer = setTimeout(flushDelivery, 250);
}

function flushDelivery() {
  clearTimeout(deliveryTimer);
  deliveryTimer = null;
  if (!ready || !selected || !deliveries.size) return;
  const now = Date.now();
  const ids = [...deliveries].filter(([, last]) => now - last >= 12000).slice(0, 100).map(([id]) => id);
  if (ids.length && command("delivered", {conversationId: selected.conversation.id, messageIds: ids})) {
    ids.forEach(id => deliveries.set(id, now));
  }
}

function queueReads() {
  clearTimeout(reading);
  reading = setTimeout(() => {
    if (!ready || !selected || document.visibilityState !== "visible" || !document.hasFocus()) return;
    const viewport = thread.getBoundingClientRect();
    const visibleTop = Math.max(0, viewport.top);
    const visibleBottom = Math.min(window.innerHeight, viewport.bottom);
    if (visibleBottom <= visibleTop) return;
    const ids = [...thread.querySelectorAll("[data-message]")].filter(element => {
      const id = Number(element.dataset.message);
      const message = rows.get(id);
      const bounds = element.getBoundingClientRect();
      return message && message.senderId !== viewer && !message.deletedAt && !message.readAt && Date.now() - (seen.get(id) ?? 0) >= 12000
        && bounds.top < visibleBottom && bounds.bottom > visibleTop;
    }).map(element => Number(element.dataset.message)).slice(0, 100);
    if (ids.length && command("read", {conversationId: selected.conversation.id, messageIds: ids})) {
      ids.forEach(id => seen.set(id, Date.now()));
    }
  }, 300);
}

function stopTyping() {
  clearTimeout(typingTimer);
  if (selected && lastTyping) command("typing", {conversationId: selected.conversation.id, typing: false});
  lastTyping = 0;
}

function messageLabel(message) {
  return message?.content || message?.attachment?.filename || "";
}

function updateReceipt(status, message) {
  if (!status) return;
  status.textContent = message.deliveredAt ? "✓✓ " : "✓ ";
  status.classList.toggle("read", Boolean(message.readAt));
  status.title = message.readAt ? "خوانده شد" : message.deliveredAt ? "تحویل شد" : "ارسال شد";
}

function renderAttachment(node, message) {
  const attachment = message.attachment;
  const url = "/api/conversations/" + message.conversationId + "/attachments/" + attachment.id;
  const mediaTags = {IMAGE: "img", VOICE: "audio", VIDEO: "video"};
  if (mediaTags[attachment.kind]) {
    const media = document.createElement(mediaTags[attachment.kind]);
    if (attachment.kind === "IMAGE") {
      media.loading = "lazy";
      media.alt = attachment.filename;
    } else {
      media.controls = true;
      media.preload = "none";
    }
    media.classList.add("message-media");
    media.src = url;
    node.append(media);
  }
  const link = document.createElement("a");
  link.href = url + "?download=true";
  const size = new Intl.NumberFormat("fa", {maximumFractionDigits: 1})
    .format(attachment.sizeBytes < 1048576 ? Math.max(0.1, attachment.sizeBytes / 1024) : attachment.sizeBytes / 1048576);
  link.textContent = attachment.filename + " · " + size + (attachment.sizeBytes < 1048576 ? " کیلوبایت" : " مگابایت");
  link.className = "attachment-link";
  node.append(link);
}

function attachmentStatus(text) {
  byId("attachment-status").hidden = !text;
  byId("attachment-status").textContent = text;
}

function clearAttachment() {
  uploadRequest?.abort();
  chosenFile = null;
  if (previewUrl) URL.revokeObjectURL(previewUrl);
  previewUrl = null;
  byId("attachment-file").value = "";
  byId("attachment-preview").replaceChildren();
  byId("attachment-preview").hidden = true;
  byId("attachment-progress").hidden = true;
  attachmentStatus("");
}

function chooseFile(file) {
  if (!file) return;
  clearAttachment();
  chosenFile = file;
  const panel = byId("attachment-preview");
  panel.append(document.createTextNode(file.name + " "),
    button("حذف پیوست", clearAttachment));
  const tag = file.type.startsWith("audio/") ? "audio"
    : file.type.startsWith("video/") ? "video"
    : /^image\/(jpeg|png|gif|webp)$/.test(file.type) ? "img" : null;
  if (tag) {
    const preview = document.createElement(tag);
    preview.className = "message-media";
    preview.controls = tag !== "img";
    if (tag === "img") preview.alt = file.name;
    previewUrl = URL.createObjectURL(file);
    preview.src = previewUrl;
    panel.append(preview);
  }
  panel.hidden = false;
}

function upload(conversationId, file) {
  const data = new FormData();
  data.append("file", file);
  const progress = byId("attachment-progress");
  progress.hidden = false;
  progress.value = 0;
  attachmentStatus("در حال آپلود پیوست…");
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    uploadRequest = xhr;
    xhr.open("POST", "/api/conversations/" + conversationId + "/attachments");
    xhr.responseType = "json";
    xhr.setRequestHeader(csrfHeader, csrf);
    xhr.upload.onprogress = event => {
      if (event.lengthComputable) progress.value = 100 * event.loaded / event.total;
    };
    xhr.onload = () => {
      if (xhr.status === 201 && xhr.response?.id) resolve(xhr.response);
      else reject(new Error(xhr.status === 401 ? "ATTACHMENT_AUTH_EXPIRED"
        : xhr.response?.code || "ATTACHMENT_UPLOAD_FAILED"));
    };
    xhr.onerror = () => reject(new Error("ATTACHMENT_UPLOAD_FAILED"));
    xhr.onabort = () => reject(new DOMException("Upload cancelled", "AbortError"));
    xhr.onloadend = () => { if (uploadRequest === xhr) uploadRequest = null; };
    xhr.send(data);
  });
}

function discardRecording() {
  recordingAttempt++;
  if (recorder?.state === "recording") recorder.stop();
  recordingStream?.getTracks().forEach(track => track.stop());
  recorder = null;
  recordingStream = null;
  byId("record-voice").textContent = "ضبط وویس";
}

async function toggleRecording() {
  if (submitting) return;
  if (recorder?.state === "recording") {
    recorder.stop();
    return;
  }
  if (!navigator.mediaDevices?.getUserMedia || !window.MediaRecorder) {
    attachmentStatus("ضبط در این مرورگر در دسترس نیست. یک فایل صوتی انتخاب کنید.");
    return;
  }
  const attempt = ++recordingAttempt;
  const stream = await navigator.mediaDevices.getUserMedia({audio: true});
  if (attempt !== recordingAttempt) {
    stream.getTracks().forEach(track => track.stop());
    return;
  }
  recordingStream = stream;
  const mimeType = ["audio/webm;codecs=opus", "audio/ogg;codecs=opus", "audio/mp4"]
    .find(type => MediaRecorder.isTypeSupported(type));
  let active;
  try {
    active = new MediaRecorder(stream, mimeType ? {mimeType} : undefined);
  } catch (error) {
    discardRecording();
    throw error;
  }
  recorder = active;
  const chunks = [];
  let capturedBytes = 0;
  const maximum = Number(document.querySelector('meta[name="attachment-limit"]').content);
  active.ondataavailable = event => {
    capturedBytes += event.data.size;
    if (capturedBytes <= maximum) chunks.push(event.data);
    else if (active.state === "recording") active.stop();
  };
  active.onerror = () => {
    discardRecording();
    attachmentStatus("ضبط انجام نشد. یک فایل صوتی انتخاب کنید.");
  };
  active.onstop = () => {
    stream.getTracks().forEach(track => track.stop());
    if (attempt !== recordingAttempt) return;
    recorder = null;
    recordingStream = null;
    byId("record-voice").textContent = "ضبط وویس";
    if (capturedBytes > maximum) {
      attachmentStatus("حجم وویس از سقف مجاز بیشتر است.");
      return;
    }
    const type = active.mimeType;
    const ext = type.includes("ogg") ? "ogg" : type.includes("mp4") ? "m4a" : "webm";
    if (capturedBytes > 0) chooseFile(new File(chunks, "voice-" + Date.now() + "." + ext, {type}));
  };
  active.start(1000);
  byId("record-voice").textContent = "توقف ضبط";
  attachmentStatus("در حال ضبط وویس…");
}

byId("attachment-file").addEventListener("change", event => chooseFile(event.target.files[0]));
byId("record-voice").addEventListener("click", () => toggleRecording().catch(() => {
  attachmentStatus("دسترسی به میکروفن ممکن نشد. می‌توانید فایل صوتی انتخاب کنید.");
}));

byId("composer").addEventListener("submit", async event => {
  event.preventDefault();
  const draft = byId("draft");
  if (!selected || (!draft.value.trim() && !chosenFile) || submitting || recorder || pending.size >= 100) return;
  const current = generation;
  const file = chosenFile;
  const entry = {conversationId: selected.conversation.id, clientMessageId: crypto.randomUUID(),
    content: draft.value, replyToMessageId: reply};
  submitting = true;
  byId("send-message").disabled = true;
  try {
    if (file) {
      const maximum = Number(document.querySelector('meta[name="attachment-limit"]').content);
      if (file.size > maximum) throw new Error("ATTACHMENT_TOO_LARGE");
      let attachment;
      try {
        attachment = await upload(entry.conversationId, file);
      } catch (error) {
        if (error.message !== "ATTACHMENT_AUTH_EXPIRED") throw error;
        await request("/api/users/me");
        if (generation !== current || chosenFile !== file) return;
        attachment = await upload(entry.conversationId, file);
      }
      if (generation !== current || chosenFile !== file) return;
      entry.attachmentId = attachment.id;
      entry.attachmentName = attachment.filename;
    }
    pending.set(entry.clientMessageId, entry);
    clearAttachment();
    if (draft.value === entry.content) draft.value = "";
    reply = null;
    byId("reply").hidden = true;
    stopTyping();
    submitPending(entry);
  } catch (error) {
    if (error.name !== "AbortError" && current === generation) {
      attachmentStatus(error.message === "ATTACHMENT_TOO_LARGE" ? "حجم فایل از سقف مجاز بیشتر است."
        : "آپلود انجام نشد (" + error.message + "). برای تلاش مجدد ارسال را بزنید.");
    }
  } finally {
    submitting = false;
    byId("send-message").disabled = false;
    byId("attachment-progress").hidden = true;
  }
});

byId("draft").addEventListener("input", () => {
  if (!selected || !byId("draft").value.trim()) return stopTyping();
  const now = Date.now();
  if (now - lastTyping >= 1500 && command("typing", {conversationId: selected.conversation.id, typing: true})) lastTyping = now;
  clearTimeout(typingTimer);
  typingTimer = setTimeout(stopTyping, 3000);
});
byId("user-search").addEventListener("submit", event => {
  event.preventDefault();
  enqueue(async () => {
    const users = await request("/api/users/search?q=" + encodeURIComponent(byId("user-query").value));
    byId("people").replaceChildren();
    for (const user of users) item(byId("people"), button(user.displayName + " @" + user.username, async () => {
      const view = await request("/api/conversations", {method: "POST", headers: {"Content-Type": "application/json"},
        body: JSON.stringify({userId: user.id})});
      await select(view);
    }));
  });
});
byId("message-search").addEventListener("submit", event => {
  event.preventDefault();
  enqueue(async () => {
    const id = selected?.conversation.id;
    if (!id) return;
    const messages = await request("/api/conversations/" + id + "/messages/search?q=" + encodeURIComponent(byId("message-query").value));
    if (selected?.conversation.id !== id) return;
    byId("search-results").replaceChildren();
    for (const message of messages) item(byId("search-results"), document.createTextNode(messageLabel(message)));
  });
});
byId("block").addEventListener("click", () => enqueue(async () => {
  if (!selected) return;
  stopTyping();
  await request("/api/blocks/" + selected.conversation.peerId, {method: "PUT"});
  await refreshLists();
}));
byId("more-conversations").addEventListener("click", () => enqueue(() => refreshLists(true)));
byId("older").addEventListener("click", () => enqueue(() => loadNewest(olderCursor)));
thread.addEventListener("scroll", queueReads);
window.addEventListener("focus", queueReads);
document.addEventListener("visibilitychange", queueReads);
window.addEventListener("pagehide", () => { stopTyping(); discardRecording(); clearAttachment(); socket?.close(); });
setInterval(() => { if (ready) queueSync(); }, 8000);
enqueue(refreshLists);
void connect();
