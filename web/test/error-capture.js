window.addEventListener('error', (event) => {
  const result = document.getElementById('result');
  if (!result || !result.textContent.startsWith('NM_VECTOR_RESULT:WAITING')) return;
  const detail = event.error && event.error.stack ? event.error.stack : event.message || 'script error';
  result.textContent = `NM_VECTOR_RESULT:FAIL ${detail}`;
});

window.addEventListener('unhandledrejection', (event) => {
  const result = document.getElementById('result');
  if (!result || !result.textContent.startsWith('NM_VECTOR_RESULT:WAITING')) return;
  const reason = event.reason && event.reason.stack ? event.reason.stack : String(event.reason);
  result.textContent = `NM_VECTOR_RESULT:FAIL ${reason}`;
});
