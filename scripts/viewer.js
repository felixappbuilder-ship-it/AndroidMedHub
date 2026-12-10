// frontend-user/scripts/viewer.js

/**
 * Universal Document Viewer - Entry Point (Native Android Only)
 * ============================================================================
 *
 * Public facade of the viewer subsystem. All PDF and image rendering is
 * performed by the native Android MedvixPdfActivity via the Capacitor
 * `MedvixPdfViewer` plugin. There is no Web/PWA PDF engine in this build:
 * `./viewer/core.js` and `./viewer/ui-internal.js` are never imported, no
 * DOM chrome is mounted, and no JS PDF renderer is loaded.
 *
 * Routing paths:
 *
 *   Catalogue resource tap
 *     → resource-browser.js::showViewer
 *     → viewer.showEmbeddedViewer(docId, title, fileType, opts)
 *     → plugin.openDocument({ resourceId, ... }) → MedvixPdfActivity
 *
 *   External ACTION_VIEW (cold start / warm start)
 *     → MainActivity / plugin 'externalDocumentOpened' listener
 *     → viewer._openExternalPayloadNative → plugin.openDocument({ uri|path })
 *
 *   sessionStorage intent queue
 *     → viewer.openPendingFile() (called from pages/viewer.js::init)
 *     → plugin.openDocument({ uri|path }) → MedvixPdfActivity
 *
 *   <input type="file"> / drag-drop
 *     → viewer._handleLocalFileOpen(file)
 *     → Capacitor Filesystem.writeFile(CACHE)
 *     → plugin.openDocument({ absolutePath }) → MedvixPdfActivity
 *
 * Public exports (unchanged surface):
 *   * loadDocumentInPage(docId)
 *   * openDocument(docId, title?, fileType?, opts?)
 *   * showEmbeddedViewer(docId, title?, fileType?, opts?)
 *   * closeEmbeddedViewer()
 *   * openDocumentModal(docId)
 *   * openPendingFile()
 *   * isNativeViewerAvailable()
 *   * getNativeDocumentInfo(params)
 *   * getNativeThumbnailUrl(params, maxDimension?)
 *   * exportNativeAnnotations(params)
 *
 * @module viewer
 */

'use strict';

// ============================================================================
// APP-LEVEL IMPORTS (only file permitted to import these)
// ============================================================================

import * as content from './content.js';
import * as subscription from './subscription.js';
import * as ui from './ui.js';
import * as router from './router.js';

// ============================================================================
// MODULE-PRIVATE STATE
// ============================================================================

/** Cached Capacitor MedvixPdfViewer plugin (undefined = unprobed). @private */
let _nativePlugin;

/** True once Capacitor plugin listeners (e.g. externalDocumentOpened) are wired. @private */
let _nativeListenersWired = false;

/** The docId currently being displayed, if any. @private @type {string|null} */
let _currentDocId = null;

/** True when the current document came from a local/external file. @private */
let _isLocalFile = false;

/**
 * sessionStorage key used to stash a native FileOpen / ACTION_VIEW payload
 * between the page that received it and the page that drains it on init.
 *
 * @private @constant {string}
 */
const PENDING_FILE_KEY = 'pendingFileOpen';

/** Extension-to-MIME lookup for native viewer hints. @private */
const EXTENSION_MIME_MAP = Object.freeze({
  pdf: 'application/pdf',
  png: 'image/png',
  jpg: 'image/jpeg',
  jpeg: 'image/jpeg',
  webp: 'image/webp',
  gif: 'image/gif',
  svg: 'image/svg+xml',
  bmp: 'image/bmp',
  heic: 'image/heic',
  heif: 'image/heif',
});

// ============================================================================
// 1. CAPACITOR NATIVE BRIDGE RESOLUTION
// ============================================================================

/**
 * Safely retrieve `window.Capacitor` without throwing in SSR/worker contexts.
 * @private
 * @returns {any|null}
 */
function _getCapacitor() {
  try {
    if (typeof window !== 'undefined' && window.Capacitor) {
      return window.Capacitor;
    }
  } catch { /* ignore */ }
  return null;
}

/**
 * Resolve the native Android `MedvixPdfViewer` Capacitor plugin if running on
 * Android and registered in MainActivity. Cached after first probe.
 *
 * @private
 * @returns {any|null}
 */
function _getNativeViewerPlugin() {
  if (_nativePlugin !== undefined) return _nativePlugin;

  const cap = _getCapacitor();
  if (!cap) {
    _nativePlugin = null;
    return null;
  }

  try {
    const platform = typeof cap.getPlatform === 'function' ? cap.getPlatform() : '';
    const isNative = typeof cap.isNativePlatform === 'function'
      ? cap.isNativePlatform()
      : platform === 'android';

    if (!isNative || platform !== 'android') {
      _nativePlugin = null;
      return null;
    }

    const available = typeof cap.isPluginAvailable === 'function'
      ? cap.isPluginAvailable('MedvixPdfViewer')
      : Boolean(cap.Plugins && cap.Plugins.MedvixPdfViewer);

    if (!available) {
      _nativePlugin = null;
      return null;
    }

    let plugin = null;
    if (cap.Plugins && cap.Plugins.MedvixPdfViewer) {
      plugin = cap.Plugins.MedvixPdfViewer;
    } else if (typeof cap.registerPlugin === 'function') {
      plugin = cap.registerPlugin('MedvixPdfViewer');
    }

    _nativePlugin = plugin || null;
    if (_nativePlugin) {
      _wireNativePluginListeners(_nativePlugin);
    }
    return _nativePlugin;
  } catch {
    _nativePlugin = null;
    return null;
  }
}

/**
 * Attach one-time native Capacitor event listeners for warm-start ACTION_VIEW
 * intents delivered while the app is already running.
 *
 * @private
 * @param {any} plugin
 */
function _wireNativePluginListeners(plugin) {
  if (_nativeListenersWired || !plugin || typeof plugin.addListener !== 'function') {
    return;
  }
  _nativeListenersWired = true;

  try {
    plugin.addListener('externalDocumentOpened', (eventData) => {
      if (!eventData || !eventData.uri) return;
      _openExternalPayloadNative(plugin, {
        uri: eventData.uri,
        mimeType: eventData.mimeType || null,
        name: eventData.name || 'Document',
      }).catch(() => { /* handled internally */ });
    });
  } catch { /* ignore */ }
}

// ============================================================================
// 2. PUBLIC CAPABILITY / METADATA QUERIES
// ============================================================================

/**
 * True when the native Android `MedvixPdfViewer` engine is available.
 *
 * @returns {boolean}
 */
export function isNativeViewerAvailable() {
  return _getNativeViewerPlugin() !== null;
}

/**
 * Query file existence, byte size, saved reading progress, bookmarks count,
 * and annotations count on native Android without opening the viewer UI.
 *
 * @param {{ resourceId?: string, relativePath?: string, absolutePath?: string, uri?: string }} params
 * @returns {Promise<object>}
 */
export async function getNativeDocumentInfo(params) {
  const plugin = _getNativeViewerPlugin();
  if (!plugin || !params) return { exists: false };
  try {
    return await plugin.getDocumentInfo(params);
  } catch {
    return { exists: false };
  }
}

/**
 * Generate or fetch a cached WebP cover thumbnail on native Android and
 * return a WebView-renderable URL via `Capacitor.convertFileSrc()`.
 *
 * @param {{ resourceId?: string, relativePath?: string, absolutePath?: string, uri?: string, password?: string }} params
 * @param {number} [maxDimension=360]
 * @returns {Promise<string|null>}
 */
export async function getNativeThumbnailUrl(params, maxDimension = 360) {
  const plugin = _getNativeViewerPlugin();
  const cap = _getCapacitor();
  if (!plugin || !cap || !params) return null;

  try {
    const res = await plugin.generateThumbnail({
      ...params,
      maxDimension,
    });
    if (!res || !res.path) return null;
    return typeof cap.convertFileSrc === 'function'
      ? cap.convertFileSrc(res.path)
      : res.path;
  } catch {
    return null;
  }
}

/**
 * Export all saved bookmarks, highlights, notes, and ink strokes for a
 * document from its native sidecar store as JSON for cloud backup/sync.
 *
 * @param {{ resourceId?: string, relativePath?: string, absolutePath?: string, uri?: string }} params
 * @returns {Promise<{ slugId: string, annotationsJson: string }|null>}
 */
export async function exportNativeAnnotations(params) {
  const plugin = _getNativeViewerPlugin();
  if (!plugin || !params) return null;
  try {
    return await plugin.exportAnnotations(params);
  } catch {
    return null;
  }
}

// ============================================================================
// 3. HELPERS
// ============================================================================

/**
 * Normalize an extension or MIME hint into a valid MIME type string.
 * @private
 * @param {string|null|undefined} fileTypeOrExt
 * @param {string|null|undefined} [fallbackMime=null]
 * @returns {string|undefined}
 */
function _resolveMimeType(fileTypeOrExt, fallbackMime = null) {
  if (fileTypeOrExt && typeof fileTypeOrExt === 'string') {
    const trimmed = fileTypeOrExt.trim().toLowerCase();
    if (trimmed.includes('/')) return trimmed;
    const ext = trimmed.startsWith('.') ? trimmed.slice(1) : trimmed;
    if (EXTENSION_MIME_MAP[ext]) return EXTENSION_MIME_MAP[ext];
  }
  if (fallbackMime && typeof fallbackMime === 'string' && fallbackMime.includes('/')) {
    return fallbackMime.trim().toLowerCase();
  }
  return undefined;
}

/**
 * Extract the lowercased extension from a file name, or null.
 * @private
 * @param {string|null|undefined} name
 * @returns {string|null}
 */
function _fileExtension(name) {
  if (!name || typeof name !== 'string') return null;
  const parts = name.split('.');
  return parts.length > 1 ? parts.pop().toLowerCase() : null;
}

/**
 * Escape unsafe characters from a file name before writing it to the cache.
 * @private
 * @param {string} name
 * @returns {string}
 */
function _sanitizeFileName(name) {
  return String(name || 'document')
    .replace(/[^a-zA-Z0-9._-]/g, '_')
    .slice(0, 120) || 'document';
}

/**
 * Encode a browser File as base64 for Capacitor Filesystem.writeFile.
 * Chunked to avoid "Maximum call stack size exceeded" on large files.
 * @private
 * @param {File|Blob} file
 * @returns {Promise<string>}
 */
async function _blobToBase64(file) {
  const buf = await file.arrayBuffer();
  const bytes = new Uint8Array(buf);
  let binary = '';
  const chunkSize = 0x8000;
  for (let i = 0; i < bytes.length; i += chunkSize) {
    const chunk = bytes.subarray(i, i + chunkSize);
    binary += String.fromCharCode.apply(null, chunk);
  }
  return btoa(binary);
}

/**
 * Fallback chain for the viewer's back button or closing the standalone
 * viewer page.
 * @private
 */
function _handleBack() {
  // 1. Host-app-provided hook.
  try {
    if (typeof window !== 'undefined' && typeof window.closeViewer === 'function') {
      window.closeViewer();
      return;
    }
  } catch { /* ignore */ }

  // 2. Browser history, if any.
  try {
    if (typeof window !== 'undefined' && window.history && window.history.length > 1) {
      window.history.back();
      return;
    }
  } catch { /* ignore */ }

  // 3. Fallback route.
  try {
    router.navigateTo('subjects');
  } catch { /* ignore */ }
}

/**
 * Handle the structured ActivityResult returned when `MedvixPdfActivity` closes.
 * Emits DOM custom events for UI progress updates and triggers subscription
 * navigation if the user tapped "Unlock Full" inside preview mode.
 *
 * @private
 * @param {string|null} docId
 * @param {any} result
 * @returns {boolean} True if subscription navigation was triggered
 */
function _handleNativeViewerResult(docId, result) {
  const lastPageIndex = result && typeof result.lastPageIndex === 'number' ? result.lastPageIndex : 0;
  const totalPages = result && typeof result.totalPages === 'number' ? result.totalPages : 0;
  const unlockRequested = Boolean(
    result && (result.unlockRequested || result.action === 'unlock_subscription')
  );

  try {
    if (typeof window !== 'undefined') {
      window.dispatchEvent(new CustomEvent('medvix:viewer-closed', {
        detail: {
          docId: docId || (result && result.resourceId) || null,
          lastPageIndex,
          totalPages,
          unlockRequested,
        },
      }));
    }
  } catch { /* ignore */ }

  if (unlockRequested) {
    try {
      if (typeof window !== 'undefined') {
        window.dispatchEvent(new CustomEvent('medvix:preview-subscribe-requested', {
          detail: {
            docId: docId || (result && result.resourceId) || null,
            lastPageIndex,
            totalPages,
          },
        }));
      }
    } catch { /* ignore */ }

    try {
      router.navigateTo('subscription');
    } catch { /* ignore */ }
    return true;
  }

  return false;
}

// ============================================================================
// 4. NATIVE DOCUMENT OPEN HELPERS (Zero-Copy Disk & URI Paths)
// ============================================================================

/**
 * Resolve and open a catalogue resource in native `MedvixPdfActivity`.
 * Downloads the resource first if not yet present on device storage.
 *
 * @private
 * @param {any} plugin
 * @param {string} docId
 * @param {string} title
 * @param {string|null} fileType
 * @param {{ previewMode?: boolean, initialPage?: number }|null} opts
 * @returns {Promise<{ unlockTriggered: boolean }>}
 */
async function _openCatalogueDocumentNative(plugin, docId, title, fileType, opts) {
  const mimeHint = _resolveMimeType(fileType);

  let info = null;
  try {
    info = await plugin.getDocumentInfo({
      resourceId: docId,
      title: title || undefined,
      mimeType: mimeHint,
    });
  } catch {
    info = null;
  }

  if (!info || !info.exists) {
    if (typeof navigator !== 'undefined' && navigator.onLine === false) {
      throw new Error('File missing from device storage. Please delete and re-download when online.');
    }

    try { ui.showLoading('Downloading document...'); } catch { /* ignore */ }
    let success = false;
    try {
      success = await content.downloadResource(docId);
    } finally {
      try { ui.hideLoading(); } catch { /* ignore */ }
    }

    if (!success) {
      throw new Error('Download failed');
    }

    try {
      info = await plugin.getDocumentInfo({
        resourceId: docId,
        title: title || undefined,
        mimeType: mimeHint,
      });
    } catch {
      info = null;
    }
  }

  if (!info || !info.exists) {
    throw new Error('File not found after download');
  }

  const resolvedTitle = title && title !== 'Document'
    ? title
    : (info.displayName || title || 'Document');

  const result = await plugin.openDocument({
    resourceId: docId,
    title: resolvedTitle,
    mimeType: _resolveMimeType(fileType, info.mimeType),
    previewMode: Boolean(opts && opts.previewMode),
    initialPage: opts && typeof opts.initialPage === 'number' ? opts.initialPage : undefined,
  });

  const unlockTriggered = _handleNativeViewerResult(docId, result);
  return { unlockTriggered };
}

/**
 * Open an external Android intent payload (`uri` or `path`) directly in
 * native `MedvixPdfActivity` without reading the file into WebView memory.
 *
 * @private
 * @param {any} plugin
 * @param {{ path?: string, uri?: string, name?: string, mimeType?: string|null }} payload
 * @returns {Promise<void>}
 */
async function _openExternalPayloadNative(plugin, payload) {
  if (!payload || (!payload.uri && !payload.path)) return;

  _currentDocId = null;
  _isLocalFile = true;

  const ext = _fileExtension(payload.name) || '';

  try {
    const result = await plugin.openDocument({
      uri: payload.uri || undefined,
      absolutePath: payload.path || undefined,
      title: payload.name || 'Document',
      mimeType: _resolveMimeType(ext, payload.mimeType),
      previewMode: false,
    });
    _handleNativeViewerResult(null, result);
  } catch (err) {
    const message = err && err.message ? err.message : 'Failed to open file';
    try { ui.showToast('Failed to open file: ' + message, 'error'); } catch { /* ignore */ }
    throw err;
  }
}

// ============================================================================
// 5. LOCAL FILE OBJECT BRIDGE (file input, drag-drop) → NATIVE
// ============================================================================

/**
 * Open a browser `File` object in the viewer.
 *
 * Writes the file into Capacitor's cache directory and opens it in native
 * `MedvixPdfActivity` via absolutePath. There is no Web viewer to mount.
 *
 * @private
 * @param {File} file
 * @returns {Promise<void>}
 */
async function _handleLocalFileOpen(file) {
  if (!file) return;

  const cap = _getCapacitor();
  const plugin = _getNativeViewerPlugin();
  const fs = cap && cap.Plugins ? cap.Plugins.Filesystem : null;

  if (!plugin) {
    try { ui.showToast('Native viewer is not available on this device', 'error'); } catch { /* ignore */ }
    return;
  }

  if (!fs || typeof fs.writeFile !== 'function') {
    try {
      ui.showToast(
        'Opening local files is not supported on this build. ' +
        'Please use the app file picker instead.',
        'error'
      );
    } catch { /* ignore */ }
    return;
  }

  try { ui.showLoading('Preparing file...'); } catch { /* ignore */ }

  try {
    const name = file.name || 'document';
    const ext = _fileExtension(name);
    const cachePath = `pending-opens/${Date.now()}-${_sanitizeFileName(name)}`;
    const base64 = await _blobToBase64(file);

    const writeResult = await fs.writeFile({
      path: cachePath,
      data: base64,
      directory: 'CACHE',
      recursive: true,
    });

    const absolutePath = String(writeResult.uri || '').replace(/^file:\/\//, '');
    if (!absolutePath) {
      throw new Error('Could not resolve temporary file path');
    }

    const result = await plugin.openDocument({
      absolutePath,
      title: name,
      mimeType: _resolveMimeType(ext, file.type || null),
      previewMode: false,
    });
    _handleNativeViewerResult(null, result);
  } catch (err) {
    const message = err && err.message ? err.message : 'Failed to open file';
    try { ui.showToast('Failed to open file: ' + message, 'error'); } catch { /* ignore */ }
  } finally {
    try { ui.hideLoading(); } catch { /* ignore */ }
  }
}

// ============================================================================
// 6. PUBLIC API - loadDocumentInPage
// ============================================================================

/**
 * Load a document identified by `docId` into the native viewer.
 *
 * Enforces the active subscription gate. Preview mode is not applied here.
 *
 * @param {string} docId
 * @returns {Promise<void>}
 */
export async function loadDocumentInPage(docId) {
  _currentDocId = docId;
  _isLocalFile = false;

  const nativePlugin = _getNativeViewerPlugin();
  if (!nativePlugin) {
    try { ui.showToast('Native viewer is not available on this device', 'error'); } catch { /* ignore */ }
    return;
  }

  try {
    const hasActive = await subscription.hasActiveSubscription();
    if (!hasActive) {
      try { ui.showToast('Subscription required', 'warning'); } catch { /* ignore */ }
      try { router.navigateTo('subscription'); } catch { /* ignore */ }
      return;
    }

    const outcome = await _openCatalogueDocumentNative(
      nativePlugin, docId, 'Document', null, { previewMode: false }
    );
    if (!outcome.unlockTriggered) {
      _handleBack();
    }
  } catch (err) {
    try {
      ui.showToast(
        (err && err.message) ? err.message : 'Failed to open document',
        'error'
      );
    } catch { /* ignore */ }
  } finally {
    _currentDocId = null;
  }
}

// ============================================================================
// 7. PUBLIC API - openDocument
// ============================================================================

/**
 * Open a document from another page. Delegates to `window.showViewer` if
 * the host app defines it (e.g. `resource-browser.js`); otherwise opens
 * the file in the native viewer if it is locally cached, or routes to the
 * catalogue page.
 *
 * @param {string} docId
 * @param {string} [title='Document']
 * @param {string|null} [fileType=null]
 * @param {{ previewMode?: boolean, initialPage?: number }|null} [opts=null]
 * @returns {Promise<void>}
 */
export async function openDocument(docId, title = 'Document', fileType = null, opts = null) {
  if (typeof window !== 'undefined' && typeof window.showViewer === 'function') {
    await window.showViewer(docId, title, fileType, opts);
    return;
  }

  const nativePlugin = _getNativeViewerPlugin();
  if (nativePlugin) {
    try {
      const info = await getNativeDocumentInfo({ resourceId: docId });
      if (info && info.exists) {
        const hasActive = await subscription.hasActiveSubscription();
        const previewMode = opts && typeof opts.previewMode === 'boolean'
          ? opts.previewMode
          : !hasActive;
        await _openCatalogueDocumentNative(
          nativePlugin, docId, title, fileType, { ...opts, previewMode }
        );
        return;
      }
    } catch (err) {
      try {
        ui.showToast(
          (err && err.message) ? err.message : 'Failed to open document',
          'error'
        );
      } catch { /* ignore */ }
      // Fall through to catalogue route.
    }
  }

  try {
    router.navigateTo('resource-browser');
  } catch { /* ignore */ }
}

// ============================================================================
// 8. PUBLIC API - showEmbeddedViewer
// ============================================================================

/**
 * Open a catalogue resource in the native viewer.
 *
 * Kept as a Promise-returning function for API stability. On native Android,
 * launches `MedvixPdfActivity` directly over the on-disk file. There is no
 * Web/PWA fallback path in this build.
 *
 * A silent `.catch(() => {})` is attached so fire-and-forget callers never
 * emit unhandled-rejection warnings, while awaiting callers still receive
 * the rejection.
 *
 * @param {string} docId
 * @param {string} [title='Document']
 * @param {string|null} [fileType=null]
 * @param {{ previewMode?: boolean, initialPage?: number }|null} [opts=null]
 * @returns {Promise<void>}
 */
export function showEmbeddedViewer(docId, title = 'Document', fileType = null, opts = null) {
  _currentDocId = docId;
  _isLocalFile = false;

  const nativePlugin = _getNativeViewerPlugin();

  if (!nativePlugin) {
    const err = new Error('Native viewer is not available on this device');
    try { ui.showToast(err.message, 'error'); } catch { /* ignore */ }
    const rejected = Promise.reject(err);
    rejected.catch(() => { /* silence for fire-and-forget callers */ });
    return rejected;
  }

  const nativePromise = (async () => {
    try {
      await _openCatalogueDocumentNative(nativePlugin, docId, title, fileType, opts);
    } catch (err) {
      // Surface the failure as a toast (fire-and-forget callers get UI
      // feedback), then re-throw so awaiting callers still receive the
      // rejection and can react (e.g. stay on the catalogue page).
      try {
        ui.showToast(
          (err && err.message) ? err.message : 'Failed to open document',
          'error'
        );
      } catch { /* ignore */ }
      throw err;
    } finally {
      _currentDocId = null;
    }
  })();

  nativePromise.catch(() => { /* silence for fire-and-forget callers */ });
  return nativePromise;
}

// ============================================================================
// 9. PUBLIC API - closeEmbeddedViewer & openDocumentModal
// ============================================================================

/**
 * No-op in the native-only build.
 *
 * Historically destroyed the Web viewer core and unmounted the DOM chrome.
 * Now that MedvixPdfActivity owns its own lifecycle, callers that invoke
 * this can continue to do so safely; the function simply clears local
 * bookkeeping.
 *
 * @returns {void}
 */
export function closeEmbeddedViewer() {
  _currentDocId = null;
  _isLocalFile = false;
}

/**
 * Legacy alias for `openDocument(docId)`.
 *
 * @param {string} docId
 * @returns {Promise<void>}
 */
export async function openDocumentModal(docId) {
  return openDocument(docId);
}

// ============================================================================
// 10. PUBLIC API - openPendingFile
// ============================================================================

/**
 * Drain a pending external file and open it in the native viewer.
 *
 * Called by `pages/viewer.js` from its `init()`. Reads the intent payload
 * stashed in `sessionStorage.pendingFileOpen` by whichever page received the
 * ACTION_VIEW / FileOpen event, and routes it through the native viewer.
 *
 * @returns {boolean} True if a pending file was found and initiated
 */
export function openPendingFile() {
  try {
    const raw = sessionStorage.getItem(PENDING_FILE_KEY);
    if (!raw) return false;

    sessionStorage.removeItem(PENDING_FILE_KEY);
    let payload = null;
    try { payload = JSON.parse(raw); } catch { return false; }
    if (!payload || (!payload.uri && !payload.path)) return false;

    const nativePlugin = _getNativeViewerPlugin();
    if (!nativePlugin) {
      try { ui.showToast('Native viewer is not available on this device', 'error'); } catch { /* ignore */ }
      return true;
    }

    _openExternalPayloadNative(nativePlugin, payload)
      .then(() => {
        // Only navigate back after the native viewer actually closed
        // on a successful open. On failure, stay on the current page
        // so the error toast remains visible.
        _handleBack();
      })
      .catch(() => {
        // _openExternalPayloadNative already toasted the failure.
      });

    return true;
  } catch { /* ignore parse errors */ }

  return false;
}

// ============================================================================
// 11. DEBUG NAMESPACE
// ============================================================================

/**
 * QA / dev-tools diagnostics. Reports only native-path state; the Web core
 * is gone in this build.
 */
export const __debug = {
  report() {
    return {
      engineMode: isNativeViewerAvailable() ? 'native-android' : 'unavailable',
      nativePluginAvailable: isNativeViewerAvailable(),
      docId: _currentDocId,
      isLocalFile: _isLocalFile,
    };
  },
};