import type { ReactNode } from 'react';

export function Notice({ children }: { children: ReactNode }) {
  return children ? <p className="notice" role="alert">{children}</p> : null;
}

export function Status({ value }: { value: string }) {
  return <span className={`status ${value.toLowerCase()}`}>{value.replaceAll('_', ' ')}</span>;
}
