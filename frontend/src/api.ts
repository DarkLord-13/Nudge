export type Session = { email: string; tenantName: string };
export type MessageRow = {
  id: string; createdAt: string; channel: string; recipientMasked: string; priority: string; status: string;
};
export type HistoryPage = { items: MessageRow[]; nextCursor: string | null };
export type TemplateOption = { name: string; channel: string };
export type TemplateSummary = {
  name: string; channel: string; sensitive: boolean; liveVersion: number | null;
  latestVersion: number | null; latestStatus: 'DRAFT' | 'PUBLISHED' | null;
};
export type TemplateVersion = {
  version: number; status: 'DRAFT' | 'PUBLISHED'; subject: string | null;
  textBody: string; htmlBody: string | null; variables: string[];
};
export type TemplateDetails = {
  name: string; channel: string; sensitive: boolean; liveVersion: number | null;
  versions: TemplateVersion[];
};
export type SignupResult = { email: string; tenantName: string };
export type Message = {
  id: string; channel: string; priority: string; status: string; status_reason: string | null;
  recipient_masked: string; created_at: string; updated_at: string; final: boolean;
  template: { name?: string; version?: number };
  attempts: {
    attempt_no: number; provider: string; status: string; provider_message_id: string | null;
    error_code: string | null; created_at: string;
  }[];
};

export class ApiError extends Error {
  constructor(public readonly status: number, message: string) {
    super(message);
    this.name = 'ApiError';
  }
}

const errorMessages: Record<number, string> = {
  401: 'Sign in to continue.',
  403: 'Access denied or the session expired. Reload and try again.',
  429: 'Too many requests. Please try again shortly.',
};

async function request(path: string, options: RequestInit = {}): Promise<Response> {
  const response = await fetch(`/app/api${path}`, { ...options, credentials: 'same-origin', cache: 'no-store' });
  if (!response.ok) {
    const payload = response.headers.get('content-type')?.includes('application/json')
      ? await response.json().catch(() => null) : null;
    const fallback = errorMessages[response.status] ?? `Request failed (${response.status}).`;
    const message = payload?.error?.message;
    throw new ApiError(response.status, typeof message === 'string' ? message : fallback);
  }
  return response;
}

async function getJson<T>(path: string, options?: RequestInit): Promise<T> {
  return (await request(path, options)).json();
}

/** Spring Security rotates the token on sign-in and sign-out, so fetch it before each write. */
async function post(path: string, body?: BodyInit, headers?: HeadersInit): Promise<Response> {
  const csrf = await getJson<{ headerName: string; token: string }>('/csrf');
  const securedHeaders = new Headers(headers);
  securedHeaders.set(csrf.headerName, csrf.token);
  return request(path, { method: 'POST', body, headers: securedHeaders });
}

export const api = {
  me: () => getJson<Session>('/me'),
  async signup(organizationName: string, email: string, password: string): Promise<SignupResult> {
    const response = await post('/signup', JSON.stringify({ organizationName, email, password }), {
      'Content-Type': 'application/json',
    });
    return response.json();
  },
  async login(email: string, password: string): Promise<void> {
    await post('/login', new URLSearchParams({ email, password }));
  },
  async logout(): Promise<void> {
    await post('/logout');
  },
  templateList: () => getJson<TemplateSummary[]>('/templates'),
  templateDetail: (name: string) => getJson<TemplateDetails>(`/templates/${encodeURIComponent(name)}`),
  async createTemplate(payload: string): Promise<{ name: string; version: number; status: string }> {
    return (await post('/templates', payload, { 'Content-Type': 'application/json' })).json();
  },
  async addTemplateVersion(name: string): Promise<{ name: string; version: number; status: string }> {
    return (await post(`/templates/${encodeURIComponent(name)}/versions`)).json();
  },
  async saveTemplateDraft(name: string, version: number, payload: string): Promise<void> {
    const csrf = await csrfOptions();
    await request(`/templates/${encodeURIComponent(name)}/versions/${version}`, {
      method: 'PUT', body: payload,
      headers: { 'Content-Type': 'application/json', ...csrf.headers },
    });
  },
  async publishTemplate(name: string, version: number, live: boolean): Promise<void> {
    await post(`/templates/${encodeURIComponent(name)}/versions/${version}/publish`,
      JSON.stringify({ live }), { 'Content-Type': 'application/json' });
  },
  async setLiveTemplate(name: string, version: number): Promise<void> {
    const csrf = await csrfOptions();
    await request(`/templates/${encodeURIComponent(name)}/live`, {
      method: 'PUT', body: JSON.stringify({ version }),
      headers: { 'Content-Type': 'application/json', ...csrf.headers },
    });
  },
  history: (cursor?: string) =>
    getJson<HistoryPage>(cursor ? `/messages?cursor=${encodeURIComponent(cursor)}` : '/messages'),
  detail: (id: string, signal: AbortSignal) => getJson<Message>(`/messages/${encodeURIComponent(id)}`, { signal }),
  templates: () => getJson<TemplateOption[]>('/templates/live'),
  async send(payload: string, key: string): Promise<{ id: string }> {
    const response = await post('/messages', payload, {
      'Content-Type': 'application/json',
      'Idempotency-Key': key,
    });
    return response.json();
  },
};

async function csrfOptions(): Promise<{ headers: Record<string, string> }> {
  const csrf = await getJson<{ headerName: string; token: string }>('/csrf');
  return { headers: { [csrf.headerName]: csrf.token } };
}
