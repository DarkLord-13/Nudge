import { useState } from 'react';
import type { FormEvent } from 'react';
import { api, ApiError } from './api';
import { Notice } from './components';
import { errorMessage } from './presentation';

export function Login({ onLogin }: { onLogin: () => Promise<void> }) {
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const fields = new FormData(event.currentTarget);
    setBusy(true);
    setError('');
    try {
      await api.login(String(fields.get('email')), String(fields.get('password')));
      await onLogin();
    } catch (failure) {
      setError(failure instanceof ApiError && failure.status === 401
        ? 'Sign-in failed. Check your email and password.' : errorMessage(failure));
    } finally {
      setBusy(false);
    }
  }

  return <main className="sign-in panel">
    <p className="eyebrow">Nudge</p><h1>Sign in</h1><p>Track notifications and send a test to an address you control.</p>
    <form onSubmit={submit}>
      <label>Email<input name="email" type="email" autoComplete="username" required maxLength={254} /></label>
      <label>Password<input name="password" type="password" autoComplete="current-password" required /></label>
      <Notice>{error}</Notice>
      <button disabled={busy}>{busy ? 'Signing in...' : 'Sign in'}</button>
    </form>
    <p className="setup-link">New to Nudge? <a href="#/signup">Create an account</a></p>
  </main>;
}
