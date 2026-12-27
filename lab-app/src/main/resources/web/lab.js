const liveMarkup = new WeakMap();
document.querySelectorAll('[data-live]').forEach(function (part) { liveMarkup.set(part, part.innerHTML); });
function applyResultFilters() {
  document.querySelectorAll('[data-result-list]').forEach(function (list) {
    const query = (list.querySelector('[data-result-query]')?.value || '').trim().toLowerCase();
    const arm = list.querySelector('[data-result-arm]')?.value;
    const status = list.querySelector('[data-result-status]')?.value;
    const differ = list.querySelector('#differ')?.checked;
    const disagreementsOnly = list.querySelector('#disagreements-only')?.checked;
    const rows = Array.from(list.querySelectorAll('[data-result-row]'));
    let count = 0;
    const limit = Number(list.dataset.resultShown || list.dataset.resultLimit) || Infinity;
    rows.forEach(function (row) {
      const matches = row.dataset.search.toLowerCase().includes(query) &&
        (!arm || row.dataset.arm === arm) && (!status || row.dataset.status === status) &&
        (!differ || row.dataset.differ === 'true') &&
        (!disagreementsOnly || row.dataset.disagreement === 'true');
      if (matches) count++;
      row.hidden = !matches || count > limit;
    });
    const counter = list.querySelector('[data-result-count]');
    if (counter) counter.textContent = Math.min(count, limit) + ' of ' + count + ' matching · ' + rows.length + ' total';
    const more = list.querySelector('[data-result-more]');
    if (more) more.hidden = count <= limit;
    const empty = list.querySelector('[data-result-empty]');
    if (empty) empty.hidden = count !== 0;
  });
}
['input', 'change'].forEach(function (name) {
  document.addEventListener(name, function (e) {
    const list = e.target.closest('[data-result-list]');
    if (list) { delete list.dataset.resultShown; applyResultFilters(); }
  });
});
document.addEventListener('click', function (e) {
  const more = e.target.closest('[data-result-more]');
  if (!more) return;
  const list = more.closest('[data-result-list]');
  list.dataset.resultShown = Number(list.dataset.resultShown || list.dataset.resultLimit) + Number(list.dataset.resultLimit);
  applyResultFilters();
});
applyResultFilters();
// A link to a <details data-open-on-hash="id"> opens it; opening is an explicit choice and survives live updates.
// The click covers a link to the hash already in the URL, which fires no hashchange.
function openOnHash(hash) {
  document.querySelectorAll('details[data-open-on-hash]').forEach(function (details) {
    if (hash === '#' + details.dataset.openOnHash) details.open = true;
  });
  if (hash && hash.startsWith('#case-')) {
    const target = document.getElementById(hash.slice(1));
    if (target && target.tagName === 'DETAILS') {
      target.hidden = false;
      target.open = true;
    }
  }
}
document.addEventListener('click', function (e) {
  const link = e.target.closest('a[href^="#"]');
  if (link) openOnHash(link.getAttribute('href'));
});
window.addEventListener('hashchange', function () { openOnHash(location.hash); });
openOnHash(location.hash);
async function act(path, body, ask) {
  if (ask && !confirm(ask)) return;
  try {
    const response = await fetch(path, body
      ? {method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(body)}
      : {method: 'POST'});
    if (!response.ok) alert(await response.text());
  } catch (error) {
    // A request that never reached the server changed nothing; a reload would hide why.
    alert(error.message);
    return;
  }
  location.reload();
}
let timer = null;
let refreshPending = null;
async function refresh(force = false) {
  // Slow responses must not accumulate another poll every ten seconds.
  if (refreshPending) {
    if (!force) return;
    await refreshPending;
    return refresh(true);
  }
  if (!force && (document.hidden || String(getSelection()).length)) return;
  if (!force && document.activeElement && document.activeElement.closest('[data-live]')) return;
  refreshPending = updateLiveParts();
  try { await refreshPending; }
  finally { refreshPending = null; }
}
// Scroll offsets, shown result counts, open disclosures and filter values survive a live part's new markup.
function replaceKeepingView(part, markup) {
  const filterFields = '[data-result-list] input[id], [data-result-list] select[id]';
  const scrolls = Array.from(part.querySelectorAll('.scroll')).map(function (el) { return {left: el.scrollLeft, top: el.scrollTop}; });
  const limits = new Map(Array.from(part.querySelectorAll('[data-result-list][id]')).map(function (el) { return [el.id, el.dataset.resultShown]; }));
  const disclosures = new Map(Array.from(part.querySelectorAll('details[id]')).map(function (el) { return [el.id, el.open]; }));
  const filters = new Map(Array.from(part.querySelectorAll(filterFields)).map(function (el) {
    return [el.id, {value: el.value, checked: el.checked}];
  }));
  part.innerHTML = markup;
  part.querySelectorAll('[data-result-list][id]').forEach(function (el) { if (limits.get(el.id)) el.dataset.resultShown = limits.get(el.id); });
  part.querySelectorAll('details[id]').forEach(function (el) { if (disclosures.has(el.id)) el.open = disclosures.get(el.id); });
  part.querySelectorAll(filterFields).forEach(function (el) {
    const state = filters.get(el.id);
    if (state) { el.value = state.value; el.checked = state.checked; }
  });
  part.querySelectorAll('.scroll').forEach(function (el, i) { el.scrollLeft = scrolls[i]?.left || 0; el.scrollTop = scrolls[i]?.top || 0; });
}
async function updateLiveParts() {
  const controller = new AbortController();
  const timeout = setTimeout(function () { controller.abort(); }, 30000);
  try {
    const response = await fetch(location.href, {headers: {Accept: 'text/html'}, signal: controller.signal});
    if (!response.ok) return;
    const fresh = new DOMParser().parseFromString(await response.text(), 'text/html');
    let historyChanged = false;
    fresh.querySelectorAll('[data-live]').forEach(function (part) {
      const old = document.getElementById(part.id);
      if (old) {
        const markup = part.innerHTML;
        if (liveMarkup.get(old) === markup) return;
        replaceKeepingView(old, markup);
        liveMarkup.set(old, markup);
        if (part.id === 'history') historyChanged = true;
      }
    });
    if (historyChanged && typeof applyFilter === 'function') applyFilter();
    applyResultFilters();
    if (!fresh.body.hasAttribute('data-refresh')) clearInterval(timer);
  } catch (e) {}
  finally { clearTimeout(timeout); }
}
if (document.body.hasAttribute('data-refresh')) {
  timer = setInterval(refresh, 10000);
  document.addEventListener('visibilitychange', function () {
    if (!document.hidden) refresh();
  });
}
