import { provideHttpClient, withNoXsrfProtection } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import { Api } from './api';

const user = {id: 42, username: 'alice', displayName: 'Alice'};

describe('browser session API', () => {
  let api: Api;
  let http: HttpTestingController;

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [provideHttpClient(withNoXsrfProtection()), provideHttpClientTesting()]
    });
    api = TestBed.inject(Api);
    http = TestBed.inject(HttpTestingController);
  });

  afterEach(() => http.verify());

  const tick = async () => { for (let i = 0; i < 12; i++) await Promise.resolve(); };

  it('sends the masked proof for login and keeps only the profile in application state', async () => {
    const login = api.login('alice', 'example-password');
    http.expectOne('/api/auth/browser/csrf').flush({headerName: 'X-XSRF-TOKEN', token: 'masked'});
    await tick();
    const request = http.expectOne('/api/auth/browser/login');
    expect(request.request.headers.get('X-XSRF-TOKEN')).toBe('masked');
    expect(request.request.body).toEqual({identifier: 'alice', password: 'example-password'});
    request.flush(null, {status: 204, statusText: 'No Content'});
    await tick();
    http.expectOne('/api/users/me').flush(user);
    await login;
    expect(api.user()).toEqual(user);
  });

  it('shares one rotation across concurrent requests and retries each request once', async () => {
    const a = api.get('/api/conversations');
    const b = api.get('/api/unread-count');
    const unauthorized = {status: 401, statusText: 'Unauthorized'};
    http.expectOne('/api/conversations').flush({}, unauthorized);
    http.expectOne('/api/unread-count').flush({}, unauthorized);
    await tick();
    http.expectOne('/api/users/me').flush({}, unauthorized);
    await tick();
    http.expectOne('/api/auth/browser/csrf').flush({headerName: 'X-XSRF-TOKEN', token: 'masked'});
    await tick();
    const refresh = http.expectOne('/api/auth/browser/refresh');
    expect(refresh.request.headers.get('X-XSRF-TOKEN')).toBe('masked');
    refresh.flush(null, {status: 204, statusText: 'No Content'});
    await tick();
    http.expectOne('/api/conversations').flush([]);
    http.expectOne('/api/unread-count').flush({count: 1});
    await expect(Promise.all([a, b])).resolves.toEqual([[], {count: 1}]);
  });

  it('renews a stale CSRF proof once after a denial', async () => {
    const login = api.login('alice', 'example-password');
    http.expectOne('/api/auth/browser/csrf').flush({headerName: 'X-XSRF-TOKEN', token: 'stale'});
    await tick();
    http.expectOne('/api/auth/browser/login').flush({code: 'ACCESS_DENIED'}, {status: 403, statusText: 'Forbidden'});
    await tick();
    http.expectOne('/api/auth/browser/csrf').flush({headerName: 'X-XSRF-TOKEN', token: 'fresh'});
    await tick();
    const retry = http.expectOne('/api/auth/browser/login');
    expect(retry.request.headers.get('X-XSRF-TOKEN')).toBe('fresh');
    retry.flush(null, {status: 204, statusText: 'No Content'});
    await tick();
    http.expectOne('/api/users/me').flush(user);
    await login;
  });

  it('unsubscribes from the multipart request when the upload is cancelled', async () => {
    const controller = new AbortController();
    const sending = api.upload(12, new File(['hello'], 'sample.txt'), () => {}, controller.signal);
    const assertion = expect(sending).rejects.toMatchObject({name: 'AbortError'});
    http.expectOne('/api/auth/browser/csrf').flush({headerName: 'X-XSRF-TOKEN', token: 'masked'});
    await tick();
    const upload = http.expectOne('/api/conversations/12/attachments');
    expect(upload.request.body).toBeInstanceOf(FormData);
    controller.abort();
    await assertion;
    expect(upload.cancelled).toBe(true);
  });
});
