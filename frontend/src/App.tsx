import { useEffect, useState } from 'react';
import { api, ApiError } from './api';
import type { Session } from './api';
import { Notice } from './components';
import { errorMessage } from './presentation';
import { Login } from './Login';
import { History } from './History';
import { Detail } from './Detail';
import { SendForm } from './SendForm';
import { Setup } from './Setup';
import { Templates } from './Templates';

export function App() {
  const [session, setSession] = useState<Session | null>();
  const [error, setError] = useState('');
  const [signingOut, setSigningOut] = useState(false);
  const [route, setRoute] = useState(window.location.hash.slice(1));

  async function loadSession() {
    setError('');
    try {
      setSession(await api.me());
    } catch (failure) {
      if (failure instanceof ApiError && failure.status === 401) setSession(null);
      else setError(errorMessage(failure));
    }
  }

  useEffect(() => {
    void loadSession();
    const navigate = () => setRoute(window.location.hash.slice(1));
    window.addEventListener('hashchange', navigate);
    return () => window.removeEventListener('hashchange', navigate);
  }, []);

  async function signOut() {
    setSigningOut(true);
    setError('');
    try {
      await api.logout();
      setSession(null);
    } catch (failure) {
      setError(errorMessage(failure));
    } finally {
      setSigningOut(false);
    }
  }

  if (session === undefined) return <main className="sign-in panel">
    <h1>Nudge</h1><Notice>{error}</Notice>
    {error ? <button onClick={() => void loadSession()}>Try again</button> : <p role="status">Loading dashboard...</p>}
  </main>;
  if (!session) {
    if (route === '/signup') {
      return <Setup onSetupComplete={() => {
        window.location.hash = '/';
        void loadSession();
      }} />;
    }
    return <Login onLogin={loadSession} />;
  }

  const match = /^\/messages\/([0-9A-HJKMNP-TV-Z]{26})$/.exec(route);
  return <>
    <header className="topbar">
      <a className="brand" href="#/">Nudge</a>
      <nav aria-label="Dashboard"><a href="#/">Notifications</a><a href="#/send">Send a test</a>
        <a href="#/templates">Templates</a></nav>
      <span className="tenant" title={session.email}>{session.tenantName}</span>
      <button className="secondary" disabled={signingOut} onClick={() => void signOut()}>
        {signingOut ? 'Signing out...' : 'Sign out'}
      </button>
    </header>
    <main className="workspace">
      <Notice>{error}</Notice>
      {route === '/send' ? <SendForm /> : route.startsWith('/templates') ? <Templates route={route} />
        : match ? <Detail key={match[1]} id={match[1]} /> : <History />}
    </main>
  </>;
}
