import { useEffect, useState } from 'react';
import type { FormEvent } from 'react';
import { api } from './api';
import type { TemplateDetails, TemplateSummary } from './api';
import { Notice, Status } from './components';
import { errorMessage } from './presentation';

export function Templates({ route }: { route: string }) {
  const isCreate = route === '/templates/new';
  const name = route.startsWith('/templates/') && !isCreate
    ? decodeURIComponent(route.slice('/templates/'.length)) : null;
  const [items, setItems] = useState<TemplateSummary[]>();
  const [detail, setDetail] = useState<TemplateDetails>();
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);

  async function loadList() {
    setError('');
    try {
      setItems(await api.templateList());
    } catch (failure) {
      setError(errorMessage(failure));
    }
  }

  async function loadDetail(templateName: string) {
    setError('');
    try {
      setDetail(await api.templateDetail(templateName));
    } catch (failure) {
      setError(errorMessage(failure));
    }
  }

  useEffect(() => {
    if (name) {
      setDetail(undefined);
      void loadDetail(name);
    } else {
      setItems(undefined);
      void loadList();
    }
  }, [route]);

  async function create(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const form = new FormData(event.currentTarget);
    setBusy(true);
    setError('');
    try {
      const result = await api.createTemplate(JSON.stringify({
        name: String(form.get('name')).trim(),
        channel: String(form.get('channel')),
        sensitive: form.get('sensitive') === 'on',
        subject: String(form.get('subject')).trim() || null,
        textBody: String(form.get('textBody')),
        htmlBody: String(form.get('htmlBody')).trim() || null,
      }));
      window.location.hash = `/templates/${encodeURIComponent(result.name)}`;
    } catch (failure) {
      setError(errorMessage(failure));
    } finally {
      setBusy(false);
    }
  }

  if (isCreate) {
    return <CreateTemplateForm onSubmit={create} busy={busy} error={error} />;
  }
  if (name) {
    return <TemplateDetail key={name} name={name} detail={detail} error={error}
      busy={busy} setBusy={setBusy} refresh={() => loadDetail(name)} />;
  }

  return <>
    <div className="heading">
      <div><p className="eyebrow">Content</p><h1>Templates</h1></div>
      <a className="button-link" href="#/templates/new">New template</a>
    </div>
    <Notice>{error}</Notice>
    {!items && !error && <p role="status">Loading templates...</p>}
    {items && (items.length ? <div className="panel table-wrap"><table>
      <thead><tr><th>Name</th><th>Channel</th><th>Live version</th><th>Latest</th><th>Sensitive</th></tr></thead>
      <tbody>{items.map(item => <tr key={item.name}>
        <td><a href={`#/templates/${encodeURIComponent(item.name)}`}>{item.name}</a></td>
        <td>{item.channel}</td>
        <td>{item.liveVersion ? `v${item.liveVersion}` : <span className="muted">Not live</span>}</td>
        <td>{item.latestVersion ? <>{`v${item.latestVersion}`} <Status value={item.latestStatus ?? 'DRAFT'} /></> : '—'}</td>
        <td>{item.sensitive ? 'Yes' : 'No'}</td>
      </tr>)}</tbody>
    </table></div> : <div className="panel empty">
      <h2>No templates yet</h2><p>Create a template to start sending messages from the dashboard.</p>
      <a className="button-link" href="#/templates/new">Create your first template</a>
    </div>)}
  </>;
}

function CreateTemplateForm({ onSubmit, busy, error }: {
  onSubmit: (event: FormEvent<HTMLFormElement>) => void; busy: boolean; error: string;
}) {
  const [channel, setChannel] = useState('EMAIL');
  return <>
    <div className="heading"><div><p className="eyebrow">Templates</p><h1>New template</h1></div></div>
    <section className="panel send-panel">
      <p>This creates version 1 as a draft. Review it, then publish it to make it available for sending.</p>
      <form onSubmit={onSubmit}>
        <label>Template name<input name="name" required maxLength={100} placeholder="welcome-email" /></label>
        <label>Channel<select name="channel" value={channel} onChange={event => setChannel(event.target.value)}>
          <option value="EMAIL">Email</option><option value="SMS">SMS</option></select></label>
        {channel === 'EMAIL' && <label>Subject<input name="subject" maxLength={1000}
          placeholder="Welcome, {{firstName}}" /></label>}
        <label>Text body<textarea name="textBody" rows={7} maxLength={20000} required
          placeholder={'Hi {{firstName}},\\n\\nThanks for joining us.'} /></label>
        {channel === 'EMAIL' && <label>HTML body (optional)<textarea name="htmlBody" rows={7} maxLength={20000}
          placeholder="<p>Hi {{firstName}},</p>" /></label>}
        <label className="check-label"><input name="sensitive" type="checkbox" /> Contains sensitive content</label>
        <p className="muted">Use variables like <code>{'{{firstName}}'}</code>. Their names are detected automatically.</p>
        <Notice>{error}</Notice>
        <div className="form-actions"><button disabled={busy}>{busy ? 'Creating...' : 'Create draft'}</button>
          <a className="secondary-link" href="#/templates">Cancel</a></div>
      </form>
    </section>
  </>;
}

function TemplateDetail({ name, detail, error, busy, setBusy, refresh }: {
  name: string; detail?: TemplateDetails; error: string; busy: boolean;
  setBusy: (busy: boolean) => void; refresh: () => Promise<void>;
}) {
  const [selectedVersion, setSelectedVersion] = useState<number>();
  const version = detail?.versions.find(item => item.version === selectedVersion);
  const [subject, setSubject] = useState('');
  const [textBody, setTextBody] = useState('');
  const [htmlBody, setHtmlBody] = useState('');
  const [actionError, setActionError] = useState('');

  useEffect(() => {
    if (detail) {
      setSelectedVersion(previous => detail.versions.some(item => item.version === previous)
        ? previous : detail.versions[0]?.version);
    }
  }, [detail]);
  useEffect(() => {
    if (version) {
      setSubject(version.subject ?? '');
      setTextBody(version.textBody);
      setHtmlBody(version.htmlBody ?? '');
    }
  }, [version?.version, version?.status, detail]);

  async function action(run: () => Promise<unknown>) {
    setBusy(true);
    setActionError('');
    try {
      await run();
      await refresh();
    } catch (failure) {
      setActionError(errorMessage(failure));
    } finally {
      setBusy(false);
    }
  }

  async function saveDraft(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!version) return;
    await action(() => api.saveTemplateDraft(name, version.version, JSON.stringify({
      subject: subject.trim() || null,
      textBody,
      htmlBody: htmlBody.trim() || null,
    })));
  }

  async function saveAndPublish(live: boolean) {
    if (!version) return;
    await action(async () => {
      await api.saveTemplateDraft(name, version.version, JSON.stringify({
        subject: subject.trim() || null,
        textBody,
        htmlBody: htmlBody.trim() || null,
      }));
      await api.publishTemplate(name, version.version, live);
    });
  }

  async function addVersion() {
    let newVersion: number | undefined;
    await action(async () => {
      const result = await api.addTemplateVersion(name);
      newVersion = result.version;
    });
    if (newVersion !== undefined) setSelectedVersion(newVersion);
  }

  if (!detail) return <><a href="#/templates">← Templates</a>
    {error ? <><Notice>{error}</Notice><button className="secondary" onClick={() => void refresh()}>Try again</button></>
      : <p role="status">Loading template...</p>}</>;

  const hasPublished = detail.versions.some(item => item.status === 'PUBLISHED');
  const isDraft = version?.status === 'DRAFT';
  return <>
    <a href="#/templates">← Templates</a>
    <div className="heading template-heading">
      <div><p className="eyebrow">{detail.channel}{detail.sensitive ? ' · Sensitive' : ''}</p>
        <h1>{detail.name}</h1></div>
      {hasPublished && <button className="secondary" disabled={busy} onClick={() => void addVersion()}>
        New version
      </button>}
    </div>
    <Notice>{error}</Notice>
    <section className="panel version-panel">
      <div className="version-toolbar">
        <label>Version<select value={selectedVersion ?? ''} onChange={event => {
          if (version && isDraft && (subject !== (version.subject ?? '')
            || textBody !== version.textBody || htmlBody !== (version.htmlBody ?? ''))
            && !window.confirm('Discard unsaved changes?')) return;
          setSelectedVersion(Number(event.target.value));
        }}>
          {detail.versions.map(item => <option key={item.version} value={item.version}>
            {`v${item.version} · ${item.status}${item.version === detail.liveVersion ? ' · LIVE' : ''}`}
          </option>)}
        </select></label>
        <div className="variable-list"><strong>Variables:</strong> {version?.variables.length
          ? <code>{version.variables.map(value => `{{${value}}}`).join(', ')}</code>
          : <span className="muted">None</span>}</div>
      </div>
      <Notice>{actionError}</Notice>
      {isDraft ? <form onSubmit={saveDraft} className="template-editor">
        {detail.channel === 'EMAIL' && <label>Subject<input value={subject} maxLength={1000}
          onChange={event => setSubject(event.target.value)} /></label>}
        <label>Text body<textarea value={textBody} rows={9} maxLength={20000} required
          onChange={event => setTextBody(event.target.value)} /></label>
        {detail.channel === 'EMAIL' && <label>HTML body<textarea value={htmlBody} rows={9} maxLength={20000}
          onChange={event => setHtmlBody(event.target.value)} /></label>}
        <div className="form-actions">
          <button disabled={busy}>{busy ? 'Saving...' : 'Save draft'}</button>
          <button type="button" className="secondary" disabled={busy}
            onClick={() => void saveAndPublish(false)}>Publish</button>
          <button type="button" disabled={busy}
            onClick={() => void saveAndPublish(true)}>Publish and make live</button>
        </div>
      </form> : version && <div className="template-preview">
        <p><Status value="PUBLISHED" /> {version.version === detail.liveVersion && <span className="live-label">Live version</span>}</p>
        {version.subject && <p><strong>Subject:</strong> {version.subject}</p>}
        <h2>Text body</h2><pre>{version.textBody}</pre>
        {version.htmlBody && <><h2>HTML body</h2><pre>{version.htmlBody}</pre></>}
        {version.version !== detail.liveVersion && <button disabled={busy} onClick={() => void action(
          () => api.setLiveTemplate(name, version.version))}>Make this the live version</button>}
      </div>}
    </section>
    <p className="muted template-footnote">Published versions cannot be edited. Create a new version to make changes. Only the live version is used when sending without an explicit version.</p>
  </>;
}
