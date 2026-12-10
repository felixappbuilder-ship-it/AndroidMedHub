// scripts/pages/viewer.js

/**
 * Viewer Page — external file routing stub.
 * ============================================================================
 *
 * Routing target for external files (ACTION_VIEW intents, file picker
 * selections, drag-drop, share sheet handoffs). Its ONLY job is to call
 * `viewer.openPendingFile()`, which drains the pending payload and dispatches
 * it to native `MedvixPdfActivity` via the Capacitor `MedvixPdfViewer` plugin.
 *
 * There is no HTML viewer on this page anymore — PDF and image rendering is
 * performed entirely by the native Activity. The page's `<section>` is an
 * empty shell whose only purpose is to exist as a route destination that
 * bypasses the auth gate (data-auth="none").
 *
 * @module pages/viewer
 */

import * as router from '../router.js';
import * as auth from '../auth.js';
import * as viewer from '../viewer.js';

/**
 * Read auth state without throwing. Used only to pick a landing page when
 * this page is reached without a pending file.
 *
 * @private
 * @returns {boolean}
 */
function _isAuthed() {
  try {
    return auth.checkAuth() === true;
  } catch {
    return false;
  }
}

/**
 * Landing page when this route has no file to hand off.
 *
 * @private
 * @returns {string}
 */
function _defaultRoute() {
  return _isAuthed() ? 'subjects' : 'welcome';
}

/**
 * Page initializer. Called by page-manager after the section is injected.
 *
 * @param {object} context
 * @returns {Promise<void>}
 */
export async function init(context) {
  // Drain the pending payload (sessionStorage or File object held by
  // viewer.js) and dispatch it to native MedvixPdfActivity. Synchronous
  // dispatch — the native Activity opens before this function returns.
  let consumed = false;
  try {
    consumed = viewer.openPendingFile() === true;
  } catch (err) {
    console.error('[Viewer] openPendingFile failed:', err);
  }

  // No file? Bounce to the default landing page — do not show an empty page.
  if (!consumed) {
    try { router.navigateTo(_defaultRoute()); } catch { /* ignore */ }
    return;
  }

  // When the native viewer closes, viewer.js calls window.closeViewer()
  // from its _handleBack() chain. Route to a sensible landing page.
  window.closeViewer = () => {
    try { router.navigateTo(_defaultRoute()); } catch { /* ignore */ }
  };
}

/**
 * Page teardown. The native viewer owns its own lifecycle — nothing to
 * tear down here.
 *
 * @returns {void}
 */
export function destroy() {
  // No-op. Kept so page-manager's lifecycle contract is satisfied.
}