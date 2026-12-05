import { provideHttpClient, withNoXsrfProtection, withXhr } from '@angular/common/http';
import { Component, inject } from '@angular/core';
import { bootstrapApplication } from '@angular/platform-browser';
import { provideRouter, Router, RouterOutlet } from '@angular/router';
import { Api } from './app/api';

@Component({selector: 'webchat-root', imports: [RouterOutlet], template: '<router-outlet />'})
class App {}

bootstrapApplication(App, {
  providers: [
    provideHttpClient(withXhr(), withNoXsrfProtection()),
    provideRouter([
      {path: 'login', loadComponent: () => import('./app/auth-page').then(page => page.AuthPage)},
      {path: 'register', data: {register: true}, loadComponent: () => import('./app/auth-page').then(page => page.AuthPage)},
      {
        path: 'chat',
        canActivate: [async () => {
          const api = inject(Api);
          const router = inject(Router);
          try {
            return await api.restore() || router.createUrlTree(['/login']);
          } catch {
            return router.createUrlTree(['/login']);
          }
        }],
        loadComponent: () => import('./app/chat-page').then(page => page.ChatPage)
      },
      {path: '**', redirectTo: 'chat'}
    ])
  ]
}).catch(error => console.error(error));
