import { HttpClient, HttpErrorResponse, HttpEventType } from '@angular/common/http';
import { inject, Injectable, signal } from '@angular/core';
import { firstValueFrom, filter, map, takeUntil, fromEvent } from 'rxjs';
import { Attachment, User } from './contracts';

interface Csrf { headerName: string; token: string }
const browserAuth = '/api/auth/browser';

@Injectable({providedIn: 'root'})
export class Api {
  private readonly http = inject(HttpClient);
  readonly user = signal<User | null>(null);
  private proof?: Promise<Csrf>;
  private rotation?: Promise<void>;
  private sessionCheck?: Promise<boolean>;

  private csrf() {
    return this.proof ??= firstValueFrom(this.http.get<Csrf>(browserAuth + '/csrf'))
      .catch(error => { this.proof = undefined; throw error; });
  }

  private async withCsrf<T>(send: (csrf: Csrf) => Promise<T>): Promise<T> {
    const current = this.csrf();
    try {
      return await send(await current);
    } catch (error) {
      // The HttpOnly CSRF cookie may have changed in another tab.
      if (!(error instanceof HttpErrorResponse) || error.status !== 403 || error.error?.code !== 'ACCESS_DENIED') {
        throw error;
      }
      if (this.proof === current) this.proof = undefined;
      return send(await this.csrf());
    }
  }

  private direct<T>(method: string, url: string, body?: unknown): Promise<T> {
    if (method === 'GET') return firstValueFrom(this.http.get<T>(url));
    return this.withCsrf(csrf => firstValueFrom(this.http.request<T>(method, url, {
      body, headers: {[csrf.headerName]: csrf.token}
    })));
  }

  async request<T>(method: string, url: string, body?: unknown): Promise<T> {
    try {
      return await this.direct<T>(method, url, body);
    } catch (error) {
      if (!(error instanceof HttpErrorResponse) || error.status !== 401) throw error;
      await this.refresh();
      return this.direct<T>(method, url, body);
    }
  }

  get<T>(url: string) { return this.request<T>('GET', url); }

  private refresh(): Promise<void> {
    const rotate = async () => {
      // Another tab can have rotated the shared cookie while this tab waited for the lock.
      try {
        this.user.set(await this.direct<User>('GET', '/api/users/me'));
        return;
      } catch (error) {
        if (!(error instanceof HttpErrorResponse) || error.status !== 401) throw error;
      }
      await this.direct<void>('POST', browserAuth + '/refresh');
    };
    return this.rotation ??= (navigator.locks ? navigator.locks.request('webchat-refresh', rotate) : rotate())
      .catch(error => {
        if (error instanceof HttpErrorResponse && error.status === 401) this.user.set(null);
        throw error;
      }).finally(() => { this.rotation = undefined; });
  }

  restore(): Promise<boolean> {
    if (this.user()) return Promise.resolve(true);
    return this.sessionCheck ??= this.get<User>('/api/users/me').then(user => {
      this.user.set(user);
      return true;
    }).catch(error => {
      if (error instanceof HttpErrorResponse && error.status === 401) return false;
      throw error;
    }).finally(() => { this.sessionCheck = undefined; });
  }

  async login(identifier: string, password: string) {
    await this.direct<void>('POST', browserAuth + '/login', {identifier, password});
    this.user.set(await this.direct<User>('GET', '/api/users/me'));
  }

  register(input: {username: string; displayName: string; email: string; password: string}) {
    return this.direct<void>('POST', '/api/auth/register', input);
  }

  async logout() {
    await this.direct<void>('POST', browserAuth + '/logout');
    this.user.set(null);
    this.proof = undefined;
  }

  async upload(id: number, file: File, progress: (value: number | null) => void, signal: AbortSignal) {
    const attempt = () => this.withCsrf(async csrf => {
      signal.throwIfAborted();
      const body = new FormData();
      body.append('file', file);
      return firstValueFrom(this.http.post<Attachment>(`/api/conversations/${id}/attachments`, body, {
        observe: 'events', reportProgress: true, headers: {[csrf.headerName]: csrf.token}
      }).pipe(
        takeUntil(fromEvent(signal, 'abort')),
        filter(event => {
          if (event.type === HttpEventType.UploadProgress) {
            progress(event.total ? Math.round(100 * event.loaded / event.total) : null);
          }
          return event.type === HttpEventType.Response;
        }),
        map(event => event.body!)
      ));
    });
    try {
      return await attempt();
    } catch (error) {
      signal.throwIfAborted();
      if (!(error instanceof HttpErrorResponse) || error.status !== 401) throw error;
      await this.refresh();
      return attempt();
    }
  }
}

const errors: Record<string, string> = {
  INVALID_AUTHENTICATION: 'نام کاربری یا رمز عبور درست نیست، یا نشست منقضی شده است.',
  ACCOUNT_ALREADY_EXISTS: 'نام کاربری یا ایمیل قبلاً ثبت شده است.',
  INTERACTION_BLOCKED: 'ارسال پیام در این گفت‌وگو امکان‌پذیر نیست.',
  ATTACHMENT_TOO_LARGE: 'حجم فایل از سقف مجاز بیشتر است.',
  ATTACHMENT_NOT_AVAILABLE: 'پیوست در دسترس نیست. آن را دوباره انتخاب کنید.',
  RATE_LIMITED: 'تعداد درخواست‌ها زیاد است. کمی بعد دوباره تلاش کنید.',
  INVALID_REQUEST: 'اطلاعات واردشده را بررسی کنید.'
};

export function describeError(error: unknown) {
  const code = error instanceof HttpErrorResponse ? error.error?.code : error;
  return typeof code === 'string' && errors[code] ? errors[code] : 'عملیات انجام نشد. دوباره تلاش کنید.';
}
