export const MIN_NEW_PASSWORD = 15;
export const MAX_PASSWORD = 128;

/**
 * The length rule the server enforces, checked before sending. The server also refuses common,
 * leaked and username-like passwords and explains why, so those reasons come from its reply.
 */
export function newPasswordProblem(password: string): string {
  if (password.length < MIN_NEW_PASSWORD) {
    return `Use at least ${MIN_NEW_PASSWORD} characters (you have ${password.length}). A short sentence is easy to remember.`;
  }
  if (password.length > MAX_PASSWORD) return `Use at most ${MAX_PASSWORD} characters.`;
  return '';
}
