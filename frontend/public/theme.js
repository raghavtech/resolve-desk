// Applies the saved theme before the app renders, so there is no flash of the wrong one. Light unless someone chose
// otherwise. A separate file, because the app's Content-Security-Policy allows no inline scripts.
try {
  document.documentElement.dataset.theme = localStorage.getItem('resolvedesk.theme') || 'light';
} catch {
  document.documentElement.dataset.theme = 'light';
}
