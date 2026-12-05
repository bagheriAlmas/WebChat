import { Component, inject, signal } from '@angular/core';
import { ActivatedRoute, Router, RouterLink } from '@angular/router';
import { FormBuilder, ReactiveFormsModule, Validators } from '@angular/forms';
import { Api, describeError } from './api';

@Component({
  imports: [ReactiveFormsModule, RouterLink],
  template: `
    <main class="auth-shell">
      <section class="auth-card">
        <div class="brand"><span class="brand-mark" aria-hidden="true">⌁</span> وب‌چت</div>
        <h1>{{ register ? 'ساخت حساب' : 'ورود به وب‌چت' }}</h1>
        @if (registered) { <p role="status" class="success">حساب ساخته شد. وارد شوید.</p> }
        <form [formGroup]="form" (ngSubmit)="submit()">
          @if (register) {
            <label>نام نمایشی<input formControlName="displayName" autocomplete="name" maxlength="100"></label>
          }
          <label>{{ register ? 'نام کاربری' : 'نام کاربری یا ایمیل' }}
            <input formControlName="identifier" dir="ltr" autocomplete="username">
          </label>
          @if (register) {
            <label>ایمیل<input type="email" formControlName="email" dir="ltr" autocomplete="email"></label>
          }
          <label>رمز عبور
            <input type="password" formControlName="password" dir="ltr" [autocomplete]="register ? 'new-password' : 'current-password'">
          </label>
          @if (error()) { <p role="alert" class="error">{{ error() }}</p> }
          <button class="primary" type="submit" [disabled]="busy()">{{ busy() ? 'در حال ارسال…' : register ? 'ثبت‌نام' : 'ورود' }}</button>
        </form>
        <p class="auth-switch">
          {{ register ? 'حساب دارید؟' : 'حساب ندارید؟' }}
          <a [routerLink]="register ? '/login' : '/register'">{{ register ? 'وارد شوید' : 'ثبت‌نام کنید' }}</a>
        </p>
      </section>
    </main>
  `
})
export class AuthPage {
  private readonly api = inject(Api);
  private readonly router = inject(Router);
  private readonly route = inject(ActivatedRoute);
  readonly register = this.route.snapshot.data['register'] === true;
  readonly registered = this.route.snapshot.queryParamMap.has('registered');
  readonly busy = signal(false);
  readonly error = signal('');
  readonly form = inject(FormBuilder).nonNullable.group({
    identifier: ['', this.register
      ? [Validators.required, Validators.pattern(/^[a-zA-Z0-9][a-zA-Z0-9_.-]{2,39}$/)]
      : [Validators.required, Validators.maxLength(254)]],
    displayName: ['', this.register ? [Validators.required, Validators.maxLength(100)] : []],
    email: ['', this.register ? [Validators.required, Validators.email, Validators.maxLength(254)] : []],
    password: ['', this.register
      ? [Validators.required, Validators.minLength(8), Validators.maxLength(72)]
      : [Validators.required, Validators.maxLength(72)]]
  });

  async submit() {
    if (this.busy()) return;
    if (this.form.invalid) {
      this.error.set('لطفاً اطلاعات فرم را بررسی کنید.');
      return;
    }
    const {identifier, displayName, email, password} = this.form.getRawValue();
    this.error.set('');
    this.busy.set(true);
    try {
      if (this.register) {
        await this.api.register({username: identifier, displayName, email, password});
        await this.router.navigate(['/login'], {queryParams: {registered: true}});
      } else {
        await this.api.login(identifier, password);
        await this.router.navigate(['/chat']);
      }
    } catch (error) {
      this.error.set(describeError(error));
    } finally {
      this.busy.set(false);
    }
  }
}
