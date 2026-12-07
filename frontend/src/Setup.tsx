import { useState } from 'react';
import type { FormEvent } from 'react';
import { api } from './api';
import { Notice } from './components';
import { errorMessage } from './presentation';

export function Setup({ onSetupComplete }: { onSetupComplete: () => void }) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [created, setCreated] = useState<{ email: string; tenantName: string } | null>(null);

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const form = new FormData(event.currentTarget);
    const password = String(form.get('password'));
    const confirmation = String(form.get('confirmation'));

    if (password.length < 12) {
      setError('Password must be at least 12 characters.');
      return;
    }
    if (password !== confirmation) {
      setError('Passwords do not match.');
      return;
    }

    setBusy(true);
    setError('');
    try {
      const result = await api.signup(
        String(form.get('organizationName')).trim(),
        String(form.get('email')).trim(),
        password,
      );
      setCreated(result);
    } catch (failure) {
      setError(errorMessage(failure));
    } finally {
      setBusy(false);
    }
  }

  if (created) {
    return <main className="sign-in panel setup-panel">
      <p className="eyebrow">Account ready</p>
      <h1>Welcome to {created.tenantName}</h1>
      <p>Your account was created for <strong>{created.email}</strong>. Sign in to continue.</p>
      <button onClick={onSetupComplete}>Continue to sign in</button>
    </main>;
  }

  return <main className="sign-in panel setup-panel">
    <p className="eyebrow">Create an account</p>
    <h1>Start using Nudge</h1>
    <p>We will create your organization and dashboard account on the STARTER plan.</p>
    <form onSubmit={submit}>
      <label>Organization name
        <input name="organizationName" maxLength={200} autoComplete="organization" required
          placeholder="Example Company" />
      </label>
      <label>Dashboard email
        <input name="email" type="email" autoComplete="username" required maxLength={254} />
      </label>
      <label>Password
        <input name="password" type="password" autoComplete="new-password" required minLength={12} maxLength={72} />
      </label>
      <label>Confirm password
        <input name="confirmation" type="password" autoComplete="new-password" required minLength={12} maxLength={72} />
      </label>
      <Notice>{error}</Notice>
      <div className="form-actions">
        <button disabled={busy}>{busy ? 'Creating account...' : 'Create account'}</button>
        <a className="secondary-link" href="#/">Back to sign in</a>
      </div>
    </form>
  </main>;
}
