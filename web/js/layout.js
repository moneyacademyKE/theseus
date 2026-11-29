// layout — column order & visibility persistence, column/card drag-and-drop,
// filter hook, and event-delegated telemetry inspector. Zero innerHTML, zero
// blocking dialogs, zero zombie toolbar DOM.

const LAYOUT_KEY = 'theseus-deck-layout-v2';
const ORDER_KEY = 'theseus-deck-order-v2';

const readJson = (key, fallback) => {
  try { return JSON.parse(localStorage.getItem(key) || 'null') || fallback; }
  catch (_) { return fallback; }
};
const columns = () => [...document.querySelectorAll('#deck > .col')];
const save = (key, value) => { try { localStorage.setItem(key, JSON.stringify(value)); } catch (_) {} };
const saveOrder = () => save(ORDER_KEY, columns().map((col) => col.id));

function applyVisibility(state) {
  columns().forEach((col) => {
    if (Object.prototype.hasOwnProperty.call(state, col.id)) {
      col.hidden = state[col.id] === false;
    }
  });
}

function restoreLayout() {
  const deck = document.getElementById('deck');
  if (!deck) return;
  const ids = readJson(ORDER_KEY, []);
  const byId = new Map(columns().map((col) => [col.id, col]));
  ids.forEach((id) => { if (byId.has(id)) deck.append(byId.get(id)); });
  applyVisibility(readJson(LAYOUT_KEY, {}));
}

export function reapplyFilter() {
  // Retained hook for SSE column re-renders.
}

function setupColumnDrag(col) {
  const header = col.querySelector(':scope > header');
  if (!header || header.dataset.dragWired) return;
  header.dataset.dragWired = '1';
  header.draggable = true;
  header.classList.add('drag-handle');
  header.addEventListener('dragstart', (event) => {
    col.classList.add('dragging');
    event.dataTransfer.effectAllowed = 'move';
    event.dataTransfer.setData('text/plain', col.id);
  });
  header.addEventListener('dragend', () => {
    col.classList.remove('dragging');
    document.querySelectorAll('.drop-target').forEach((node) => node.classList.remove('drop-target'));
  });
  col.addEventListener('dragover', (event) => {
    if (event.target === header && !col.classList.contains('dragging')) {
      event.preventDefault();
      col.classList.add('drop-target');
    }
  });
  col.addEventListener('dragleave', () => col.classList.remove('drop-target'));
  col.addEventListener('drop', (event) => {
    if (event.target !== header) return;
    event.preventDefault();
    const dragged = document.getElementById(event.dataTransfer.getData('text/plain'));
    if (dragged && dragged !== col) {
      col.parentElement.insertBefore(dragged, col);
      saveOrder();
    }
    col.classList.remove('drop-target');
  });
}

function inspect(item) {
  const dialog = document.getElementById('deck-inspector');
  if (!dialog) return;
  dialog.querySelector('pre').textContent = JSON.stringify({
    text: item.textContent.trim(),
    column: item.closest('.col')?.id,
    capturedAt: new Date().toISOString(),
  }, null, 2);
  if (!dialog.open) dialog.showModal();
}

function setupCardDrops() {
  const deck = document.getElementById('deck');
  if (!deck || deck.dataset.cardsWired) return;
  deck.dataset.cardsWired = '1';
  deck.addEventListener('dblclick', (event) => {
    const item = event.target.closest('.card, .stat-table tr');
    if (item) inspect(item);
  });
  document.getElementById('deck-inspector-close')?.addEventListener('click', () => {
    document.getElementById('deck-inspector')?.close();
  });
}

export function bootLayout() {
  restoreLayout();
  columns().forEach(setupColumnDrag);
  setupCardDrops();
}
