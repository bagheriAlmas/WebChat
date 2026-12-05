import { inject, Injectable, signal } from '@angular/core';
import { Client } from '@stomp/stompjs';
import { Api } from './api';

const queues = ['messages', 'message-status', 'message-events', 'presence', 'typing', 'errors'];

@Injectable({providedIn: 'root'})
export class ChatSocket {
  private readonly api = inject(Api);
  readonly connected = signal(false);
  private client?: Client;

  start(receive: (queue: string, body: unknown) => void, reconnect: () => void) {
    const url = new URL('/ws', location.href);
    url.protocol = location.protocol === 'https:' ? 'wss:' : 'ws:';
    const client = new Client({
      brokerURL: url.href,
      reconnectDelay: 2000,
      maxReconnectDelay: 15000,
      connectionTimeout: 10000,
      heartbeatIncoming: 10000,
      heartbeatOutgoing: 10000,
      beforeConnect: async () => {
        try {
          const ticket = await this.api.get<{token: string}>('/api/socket-csrf');
          client.connectHeaders = {'X-XSRF-TOKEN': ticket.token};
        } catch {
          await client.deactivate();
          if (this.client === client && this.api.user()) {
            setTimeout(() => { if (this.client === client && this.api.user()) client.activate(); }, 2500);
          }
        }
      },
      onConnect: () => {
        for (const queue of queues) {
          client.subscribe('/user/queue/' + queue, message => receive(queue, JSON.parse(message.body)));
        }
        this.connected.set(true);
        reconnect();
      },
      onWebSocketClose: () => { if (this.client === client) this.connected.set(false); },
      onStompError: () => { if (this.client === client) this.connected.set(false); }
    });
    this.client = client;
    client.activate();
  }

  send(action: string, body: object, correlationId = crypto.randomUUID()) {
    if (!this.client?.connected) return false;
    this.client.publish({
      destination: '/app/chat.' + action,
      headers: {'content-type': 'application/json'},
      body: JSON.stringify({...body, correlationId})
    });
    return true;
  }

  stop() {
    const old = this.client;
    this.client = undefined;
    this.connected.set(false);
    if (old) void old.deactivate();
  }
}
