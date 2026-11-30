import { useEffect, useState } from 'react';
import { api } from './api';
import type { HistoryPage } from './api';
import { Notice, Status } from './components';
import { errorMessage, formatDate } from './presentation';

export function History() {
  const [page, setPage] = useState<HistoryPage>();
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(true);

  async function load(cursor?: string) {
    setBusy(true);
    setError('');
    try {
      const result = await api.history(cursor);
      setPage(previous => cursor && previous ? { ...result, items: [...previous.items, ...result.items] } : result);
    } catch (failure) {
      setError(errorMessage(failure));
    } finally { setBusy(false); }
  }

  useEffect(() => { void load(); }, []);
  return <>
    <div className="heading"><div><p className="eyebrow">Delivery history</p><h1>Notifications</h1></div>
      <button className="secondary" disabled={busy} onClick={() => void load()}>Refresh</button></div>
    <Notice>{error}</Notice>
    {busy && !page && <p role="status">Loading notifications...</p>}
    {page && (page.items.length ? <div className="panel table-wrap"><table>
      <thead><tr><th>Recipient</th><th>Status</th><th>Channel</th><th>Priority</th><th>Created</th></tr></thead>
      <tbody>{page.items.map(row => <tr key={row.id}>
        <td><a href={`#/messages/${row.id}`}>{row.recipientMasked}</a><small>{row.id}</small></td>
        <td><Status value={row.status} /></td><td>{row.channel}</td><td>{row.priority}</td><td>{formatDate(row.createdAt)}</td>
      </tr>)}</tbody>
    </table></div> : <div className="panel empty"><h2>No notifications yet</h2><p><a href="#/send">Send a test notification</a> to see it here.</p></div>)}
    {page?.nextCursor && <button className="secondary more" disabled={busy}
      onClick={() => void load(page.nextCursor ?? undefined)}>{busy ? 'Loading...' : 'Load more'}</button>}
  </>;
}
