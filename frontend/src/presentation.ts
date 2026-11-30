export function formatDate(date: string): string {
  return new Date(date).toLocaleString();
}

export function errorMessage(error: unknown): string {
  return error instanceof Error ? error.message : 'Something went wrong.';
}
