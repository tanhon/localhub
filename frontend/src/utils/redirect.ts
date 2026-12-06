const internalOrigin = 'https://localhub.invalid'
const unsafePathCharacters = /[\\\u0000-\u001f\u007f]/

export function safeRedirect(value: unknown): string {
  if (
    typeof value !== 'string' ||
    !value.startsWith('/') ||
    value.startsWith('//') ||
    unsafePathCharacters.test(value)
  ) {
    return '/'
  }

  try {
    const url = new URL(value, internalOrigin)
    const path = decodeURIComponent(url.pathname)
    if (url.origin === internalOrigin && !path.startsWith('//') && !unsafePathCharacters.test(path)) {
      return url.pathname + url.search + url.hash
    }
  } catch {
    // Malformed URL or path encoding.
  }

  return '/'
}
