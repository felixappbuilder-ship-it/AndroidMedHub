// scripts/pages/resource-browser.js
import * as ui from '../ui.js';
import * as router from '../router.js';
import * as auth from '../auth.js';
import * as subscription from '../subscription.js';
import * as resourceBrowser from '../resource-browser.js';
import * as viewer from '../viewer.js';

let $;

/**
 * Bound handler for the `native:file-arrived` event. Stored at module scope
 * so `destroy()` can remove exactly this reference. Re-creating it in each
 * init() would leak listeners across navigations.
 *
 * @type {(() => void) | null}
 */
let _fileArrivedHandler = null;

/**
 * Bound handler for the `native:share-arrived` event. Fired by app.js when
 * the Android WebView receives a new deep link while this page is already
 * the current page. Without this listener, a warm-start share would never
 * be consumed.
 *
 * @type {(() => void) | null}
 */
let _shareArrivedHandler = null;

/**
 * Bound handler for browser back/forward. The app uses query-string
 * routing (`?subject=X&type=Y`), not hash routing, so a history traversal
 * fires `popstate` — not `hashchange`.
 *
 * @type {(() => void) | null}
 */
let _popStateHandler = null;

export async function init(context) {
  $ = (sel) => context.root.querySelector(sel);

  ui.applyTheme();

  // ────────────────────────────────────────────────────────────────────
  // Warm-start listeners.
  // ────────────────────────────────────────────────────────────────────

  // ── File arrival ───────────────────────────────────────────────────
  // When a warm-start ACTION_VIEW fires while this page is current,
  // openPendingFile() drains the payload and opens native MedvixPdfActivity
  // on top of the WebView. There is nothing DOM-side to do beyond that —
  // no overlay to mount, no chrome to hide.
  _fileArrivedHandler = () => {
    try {
      viewer.openPendingFile();
    } catch (err) {
      console.warn('[ResourceBrowser] Warm-start file arrival failed:', err);
    }
  };
  document.addEventListener('native:file-arrived', _fileArrivedHandler);

  // ── Share arrival (native) ─────────────────────────────────────────
  _shareArrivedHandler = () => {
    _handleShareIfPresent().catch((err) =>
      console.warn('[ResourceBrowser] Warm-start share arrival failed:', err)
    );
  };
  document.addEventListener('native:share-arrived', _shareArrivedHandler);

  // ── Back/forward — share OR topic change ───────────────────────────
  _popStateHandler = () => {
    _handleShareIfPresent()
      .then((handledShare) => {
        if (handledShare) return;
        _handleTopicIfChanged();
      })
      .catch((err) =>
        console.warn('[ResourceBrowser] Popstate handler failed:', err)
      );
  };
  window.addEventListener('popstate', _popStateHandler);

  // ────────────────────────────────────────────────────────────────────
  // Detect file-open mode.
  //
  // The page hosts two flows:
  //
  //   1. External-file open — the OS handed us a file (Android intent),
  //      or the user picked one through the file picker / drag-drop.
  //      External files are NEVER subject to auth or the subscription
  //      preview policy.
  //
  //   2. Catalogue browse — the user tapped a subject or a deep link
  //      resolved to a catalogue route. This path requires auth and the
  //      subscription manager must be initialized.
  //
  // viewer.openPendingFile() drains both kinds of pending payloads:
  //   • sessionStorage.pendingFileOpen (native path/uri payload)
  //   • the module-level File object in viewer.js (file-picker / drag-drop)
  //
  // It returns true if a file was found and its native open was initiated.
  // In that case we hand off entirely to native MedvixPdfActivity and do
  // not initialize the catalogue.
  // ────────────────────────────────────────────────────────────────────

  let consumedFile = false;
  try {
    consumedFile = viewer.openPendingFile() === true;
  } catch (err) {
    console.warn('[ResourceBrowser] openPendingFile check failed:', err);
  }

  if (consumedFile) {
    _enterFileOpenMode();
    return;
  }

  // ────────────────────────────────────────────────────────────────────
  // Catalogue browse mode. Auth is required here.
  // ────────────────────────────────────────────────────────────────────

  if (!auth.checkAuth()) {
    router.navigateTo('login');
    return;
  }

  const params = new URLSearchParams(window.location.search);
  const subject = params.get('subject');
  const type = params.get('type');

  if (!subject || !type) {
    ui.showToast('Invalid resource request', 'error');
    router.navigateTo('subjects');
    return;
  }

  // Kick off the subscription refresh without blocking the first paint.
  // hasActiveSubscription() reads in-memory/IndexedDB/localStorage state;
  // the Open handler re-checks entitlement at the moment of use.
  subscription.initSubscription().catch((err) => {
    console.warn('[ResourceBrowser] subscription init failed; continuing with cached state', err);
  });

  // ── Back button ────────────────────────────────────────────────────
  const backBtn = $('#backBtn');
  if (backBtn) {
    backBtn.addEventListener('click', () => {
      if (resourceBrowser.isTopicActive()) {
        resourceBrowser.backToTopics();
      } else {
        router.navigateTo('subjects');
      }
    });
  }

  const themeBtn = $('#themeBtn');
  if (themeBtn) {
    themeBtn.addEventListener('click', ui.toggleTheme);
  }

  // Expose globals for viewer.js
  window.docMap = resourceBrowser.docMap;
  window.showViewer = resourceBrowser.showViewer;
  window.closeViewer = resourceBrowser.closeViewer;

  await resourceBrowser.initResourceBrowser(subject, type, true);

  console.log('[ResourceBrowser] Initialized (forced fresh load)');
}

/**
 * If the current URL is a share link, resolve and inject the shared
 * document into the grid as a normal card.
 *
 * @private
 * @returns {Promise<boolean>} true if a share was detected and handled
 */
async function _handleShareIfPresent() {
  const params = new URLSearchParams(window.location.search);

  if (params.get('share') !== '1') return false;

  const id = params.get('id');
  const subject = params.get('subject');
  const type = params.get('type');

  if (!id || !subject || !type) {
    console.warn('[ResourceBrowser] Share params incomplete:', {
      id: !!id,
      subject: !!subject,
      type: !!type,
    });
    return false;
  }

  if (!auth.checkAuth()) {
    router.navigateTo('login');
    return true;
  }

  console.log('[ResourceBrowser] Warm-start share detected', { subject, type, id });

  try {
    await resourceBrowser.initResourceBrowser(subject, type, true);
  } catch (err) {
    console.error('[ResourceBrowser] Share re-init failed:', err);
    ui.showToast('Could not open shared document', 'error');
  }
  return true;
}

/**
 * If the URL's `topic` param differs from the browser module's active
 * topic, ask the module to re-sync. Idempotent — a burst of popstate
 * events cannot cause double fetches.
 *
 * @private
 */
function _handleTopicIfChanged() {
  try {
    const params = new URLSearchParams(window.location.search);
    const urlTopic = params.get('topic') || null;

    const currentTopic = resourceBrowser.getCurrentTopic();
    if (currentTopic === urlTopic) return;

    resourceBrowser.syncTopicFromUrl(urlTopic);
  } catch (err) {
    console.warn('[ResourceBrowser] Topic change handler failed:', err);
  }
}

/**
 * File-open mode.
 *
 * The user arrived via an external ACTION_VIEW intent or picked a file
 * through the picker / drag-drop. viewer.openPendingFile() has already
 * dispatched the open to native MedvixPdfActivity; there is no HTML
 * viewer chrome on this page any more.
 *
 * This function's only job is to leave the page in a sensible state for
 * when the native viewer closes:
 *
 *   • Hide the (uninitialized) catalogue UI behind the native viewer so
 *     the user does not see a flash of an empty grid when they return.
 *   • Override window.closeViewer so that viewer.js's _handleBack()
 *     restores the catalogue chrome and navigates to the subjects page
 *     once the native viewer has actually closed. Without this override
 *     the user would be left staring at a blank page.
 *
 * @private
 */
function _enterFileOpenMode() {
  console.log('[ResourceBrowser] File-open mode — external file, native viewer');

  const appEl = document.getElementById('app');
  if (appEl) appEl.style.display = 'none';

  // viewer.js calls window.closeViewer() from its _handleBack() chain
  // after the native viewer promise settles. Since the HTML viewer is
  // gone, closeViewer must do the navigation itself.
  try {
    window.closeViewer = () => {
      const el = document.getElementById('app');
      if (el) el.style.display = '';
      try { router.navigateTo('subjects'); } catch { /* ignore */ }
    };
  } catch { /* ignore */ }
}

export function destroy() {
  if (_fileArrivedHandler) {
    try {
      document.removeEventListener('native:file-arrived', _fileArrivedHandler);
    } catch { /* ignore */ }
    _fileArrivedHandler = null;
  }

  if (_shareArrivedHandler) {
    try {
      document.removeEventListener('native:share-arrived', _shareArrivedHandler);
    } catch { /* ignore */ }
    _shareArrivedHandler = null;
  }

  if (_popStateHandler) {
    try {
      window.removeEventListener('popstate', _popStateHandler);
    } catch { /* ignore */ }
    _popStateHandler = null;
  }
}