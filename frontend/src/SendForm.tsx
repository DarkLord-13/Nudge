import { useEffect, useRef, useState } from 'react';
import type { FormEvent } from 'react';
import { api } from './api';
import type { TemplateOption } from './api';
import { Notice } from './components';
import { errorMessage } from './presentation';

export function SendForm() {
  const [templates, setTemplates] = useState<TemplateOption[]>();
  const [channel, setChannel] = useState('EMAIL');
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const lastRequest = useRef<{ payload: string; key: string } | null>(null);

  useEffect(() => {
    api.templates().then(setTemplates).catch(failure => setError(errorMessage(failure)));
  }, []);

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const form = new FormData(event.currentTarget);
    setError('');
    let variables: unknown;
    try {
      variables = JSON.parse(String(form.get('variables')).trim() || '{}');
      if (!variables || typeof variables !== 'object' || Array.isArray(variables)
        || Object.values(variables).some(value => typeof value !== 'string')) {
        throw new TypeError('Expected string values');
      }
    } catch {
      setError('Template variables must be a JSON object with string values, such as {"name":"Alex"}.');
      return;
    }
    const payload = JSON.stringify({
      channel, template: form.get('template'), to: String(form.get('to')).trim(),
      priority: form.get('priority'), variables,
    });
    setBusy(true);
    try {
      // Keep the key for an unchanged retry if the original request reached the server.
      if (lastRequest.current?.payload !== payload) lastRequest.current = { payload, key: crypto.randomUUID() };
      const result = await api.send(payload, lastRequest.current.key);
      window.location.hash = `/messages/${result.id}`;
    } catch (failure) { setError(errorMessage(failure)); }
    finally { setBusy(false); }
  }

  const choices = templates?.filter(template => template.channel === channel);
  return <>
    <div className="heading"><div><p className="eyebrow">Validate a template</p><h1>Send a test notification</h1></div></div>
    <section className="panel send-panel">
      <p>This sends a real notification. Use an email address or phone number you control.</p>
      <form onSubmit={submit}>
        <label>Channel<select value={channel} onChange={event => setChannel(event.target.value)}>
          <option value="EMAIL">Email</option><option value="SMS">SMS</option></select></label>
        <label>Live template<select key={channel} name="template" required disabled={!choices?.length}>
          <option value="">{choices?.length ? 'Choose a template' : 'No live templates for this channel'}</option>
          {choices?.map(template => <option key={template.name}>{template.name}</option>)}</select></label>
        {choices && !choices.length && <p className="muted">No live templates yet. <a href="#/templates/new">Create a template</a> and publish it.</p>}
        <label>Recipient<input key={`${channel}-recipient`} name="to" type={channel === 'EMAIL' ? 'email' : 'tel'}
          placeholder={channel === 'EMAIL' ? 'you@example.com' : '+15551234567'} required /></label>
        <label>Priority<select name="priority" defaultValue="NORMAL">
          <option>NORMAL</option><option>LOW</option><option>HIGH</option></select></label>
        <label>Template variables (JSON)<textarea name="variables" rows={4} placeholder='{"name":"Alex"}' /></label>
        <Notice>{error}</Notice>
        <button disabled={busy || !choices?.length}>{busy ? 'Queuing...' : 'Queue test notification'}</button>
      </form>
    </section>
  </>;
}
