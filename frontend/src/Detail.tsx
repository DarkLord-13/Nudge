import { useEffect, useState } from 'react';
import { api } from './api';
import type { Message } from './api';
import { Notice, Status } from './components';
import { errorMessage, formatDate } from './presentation';

export function Detail({ id }: { id: string }) {
  const [message, setMessage] = useState<Message>();
  const [error, setError] = useState('');
  const [reload, setReload] = useState(0);
  useEffect(() => {
    const controller = new AbortController();
    let timer: ReturnType<typeof setTimeout>;
    async function refresh() {
      try {
        const result = await api.detail(id, controller.signal);
        if (controller.signal.aborted) return;
        setMessage(result);
        setError('');
        if (!result.final) timer = setTimeout(() => void refresh(), 3000);
      } catch (failure) {
        if (!controller.signal.aborted) setError(errorMessage(failure));
      }
    }
    void refresh();
    return () => { controller.abort(); clearTimeout(timer); };
  }, [id, reload]);

  return <>
    <a href="#/">Back to notifications</a>
    <div className="heading"><h1>Notification detail</h1>
      <button className="secondary" onClick={() => setReload(value => value + 1)}>Refresh</button></div>
    <Notice>{error}</Notice>
    {!message && !error && <p role="status">Loading notification...</p>}
    {message && <>
      <section className="panel summary">
        <Status value={message.status} /><p className="message-id">{message.id}</p>
        {message.status_reason && <p>{message.status_reason.replaceAll('_', ' ')}</p>}
        <dl>
          <div><dt>Recipient</dt><dd>{message.recipient_masked}</dd></div>
          <div><dt>Channel</dt><dd>{message.channel}</dd></div>
          <div><dt>Priority</dt><dd>{message.priority}</dd></div>
          <div><dt>Template</dt><dd>{message.template.name ? `${message.template.name} (v${message.template.version})` : '-'}</dd></div>
          <div><dt>Created</dt><dd>{formatDate(message.created_at)}</dd></div>
          <div><dt>Updated</dt><dd>{formatDate(message.updated_at)}</dd></div>
        </dl>
      </section>
      <h2>Delivery timeline</h2>
      <ol className="timeline">
        <li className="panel"><strong>Queued</strong><small>{formatDate(message.created_at)}</small></li>
        {message.attempts.map(attempt => <li className="panel" key={attempt.attempt_no}>
          <div className="heading"><strong>Attempt {attempt.attempt_no} &middot; {attempt.provider}</strong><Status value={attempt.status} /></div>
          <small>{formatDate(attempt.created_at)}</small>
          {attempt.error_code && <p>{attempt.error_code.replaceAll('_', ' ')}</p>}
          {attempt.provider_message_id && <small className="message-id">Provider ID: {attempt.provider_message_id}</small>}
        </li>)}
      </ol>
    </>}
  </>;
}
