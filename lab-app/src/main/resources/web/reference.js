document.querySelectorAll('.reference-form select').forEach(function (select) {
  select.addEventListener('change', function () {
    const form = select.form;
    if (!form) return;
    if (typeof form.requestSubmit === 'function') form.requestSubmit();
    else form.submit();
  });
});

function toggleFamily(button) {
  const open = button.getAttribute('aria-expanded') !== 'true';
  button.setAttribute('aria-expanded', String(open));
  button.querySelector('[data-family-icon]').textContent = open ? '▾' : '▸';
  document.querySelectorAll('#reference-coverage tr[data-in]').forEach(function (row) {
    if (row.dataset.in === button.dataset.family) row.hidden = !open;
  });
}

document.querySelectorAll('#reference-coverage tr.family').forEach(function (row) {
  const button = row.querySelector('.coverage-toggle');
  if (!button) return;
  row.addEventListener('click', function (event) {
    if (event.target.closest('a')) return;
    toggleFamily(button);
  });
});
