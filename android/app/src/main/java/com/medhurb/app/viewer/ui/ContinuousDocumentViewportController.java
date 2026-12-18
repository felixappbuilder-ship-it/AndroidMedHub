package com.medhurb.app.viewer.ui;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.graphics.PointF;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.view.OneShotPreDrawListener;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

/**
 * ContinuousDocumentViewportController
 * ============================================================================
 * Coordinates document-wide zoom, shared horizontal pan, animated zoom, and
 * post-layout vertical focal-point preservation for VERTICAL_CONTINUOUS PDF
 * mode while leaving rendering, page recycling, and vertical scrolling to
 * RecyclerView and DocumentCanvasView.
 */
public final class ContinuousDocumentViewportController {

    private static final long ZOOM_ANIMATION_DURATION_MS = 220L;

    @NonNull private final RecyclerView recyclerView;
    @NonNull private final LinearLayoutManager layoutManager;
    @NonNull private final PdfPageAdapter adapter;

    private int anchorPageIndex = -1;
    @Nullable private PointF anchorPdfPoint;
    private float latestFocusY;
    private boolean pinchActive;
    private boolean correctionScheduled;
    private long gestureGeneration;

    @Nullable private ValueAnimator zoomAnimator;
    private boolean released;

    public ContinuousDocumentViewportController(@NonNull RecyclerView recyclerView,
                                                @NonNull LinearLayoutManager layoutManager,
                                                @NonNull PdfPageAdapter adapter) {
        this.recyclerView = recyclerView;
        this.layoutManager = layoutManager;
        this.adapter = adapter;
    }

    // ── Pinch Zoom ───────────────────────────────────────────────────────────

    public void beginPinch(@NonNull DocumentCanvasView source,
                           int pageIndex,
                           @NonNull PointF pdfAnchor) {
        if (released || pageIndex < 0) return;
        cancelActiveAnimation();
        gestureGeneration++;
        correctionScheduled = false;
        pinchActive = true;
        anchorPageIndex = pageIndex;
        anchorPdfPoint = new PointF(pdfAnchor.x, pdfAnchor.y);
    }

    public void updatePinch(@NonNull DocumentCanvasView source,
                            float scaleFactor,
                            float focusX,
                            float focusY) {
        if (released || anchorPdfPoint == null || anchorPageIndex < 0) {
            return;
        }
        if (Float.isNaN(scaleFactor) || Float.isInfinite(scaleFactor) || scaleFactor <= 0f) {
            return;
        }

        float newZoom = clamp(
                adapter.getSharedZoomScale() * scaleFactor,
                DocumentCanvasView.MIN_ZOOM_FACTOR,
                DocumentCanvasView.MAX_ZOOM_FACTOR
        );

        float normalizedX = source.getNormalizedPanXForPdfAnchor(
                anchorPdfPoint.x,
                anchorPdfPoint.y,
                focusX,
                newZoom
        );

        latestFocusY = source.getTop() + focusY;

        adapter.setContinuousViewportState(newZoom, normalizedX);
        scheduleAnchorCorrection();
    }

    public void endPinch() {
        pinchActive = false;
        if (!correctionScheduled && (zoomAnimator == null || !zoomAnimator.isRunning())) {
            anchorPdfPoint = null;
            anchorPageIndex = -1;
        }
    }

    // ── Animated Zoom (Double-Tap, Snap-Back, Toolbar) ───────────────────────

    public void animateToViewportCenter(float targetZoom) {
        if (released || adapter.getItemCount() <= 0) return;

        float centerX = recyclerView.getWidth() * 0.5f;
        float centerY = recyclerView.getHeight() * 0.5f;

        View hit = recyclerView.findChildViewUnder(centerX, centerY);
        if (!(hit instanceof DocumentCanvasView)) {
            hit = findClosestPageToY(centerY);
        }

        if (hit instanceof DocumentCanvasView) {
            DocumentCanvasView page = (DocumentCanvasView) hit;
            float localX = clamp(centerX - page.getLeft(), 0f, Math.max(0f, page.getWidth()));
            float localY = clamp(centerY - page.getTop(), 0f, Math.max(0f, page.getHeight()));
            animateToZoom(page, targetZoom, localX, localY, true);
        } else {
            cancelActiveGesture();
            adapter.setContinuousViewportState(targetZoom, adapter.getSharedNormalizedScrollX());
        }
    }

    public void animateToZoom(@NonNull DocumentCanvasView source,
                              float targetZoom,
                              float focusX,
                              float focusY,
                              boolean anchorToCenter) {
        if (released) return;
        int pageIndex = source.getPageIndex();
        if (pageIndex < 0 || pageIndex >= adapter.getItemCount()) return;

        final float startZoom = adapter.getSharedZoomScale();
        final float clampedTarget = clamp(
                targetZoom,
                DocumentCanvasView.MIN_ZOOM_FACTOR,
                DocumentCanvasView.MAX_ZOOM_FACTOR
        );
        if (Math.abs(clampedTarget - startZoom) <= 0.001f) {
            return;
        }

        cancelActiveAnimation();
        pinchActive = false;
        gestureGeneration++;
        correctionScheduled = false;

        PointF captured = source.capturePdfAnchor(focusX, focusY);
        anchorPageIndex = pageIndex;
        anchorPdfPoint = new PointF(captured.x, captured.y);

        final float startFocusX = focusX;
        final float startFocusYInRv = source.getTop() + focusY;
        final float endFocusX = anchorToCenter
                ? recyclerView.getWidth() * 0.5f
                : startFocusX;
        final float endFocusYInRv = anchorToCenter
                ? recyclerView.getHeight() * 0.5f
                : startFocusYInRv;

        final long generation = gestureGeneration;

        ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(ZOOM_ANIMATION_DURATION_MS);
        animator.setInterpolator(new DecelerateInterpolator());
        animator.addUpdateListener(anim -> {
            if (released || generation != gestureGeneration || anchorPdfPoint == null) {
                anim.cancel();
                return;
            }
            float t = (Float) anim.getAnimatedValue();
            float currentZoom = startZoom + (clampedTarget - startZoom) * t;
            float currentFocusX = startFocusX + (endFocusX - startFocusX) * t;
            float currentFocusYInRv = startFocusYInRv + (endFocusYInRv - startFocusYInRv) * t;

            DocumentCanvasView anchorPage = findAnchorPageView(anchorPageIndex);
            float normalizedX = (anchorPage != null)
                    ? anchorPage.getNormalizedPanXForPdfAnchor(
                            anchorPdfPoint.x,
                            anchorPdfPoint.y,
                            currentFocusX,
                            currentZoom)
                    : adapter.getSharedNormalizedScrollX();

            latestFocusY = currentFocusYInRv;
            adapter.setContinuousViewportState(currentZoom, normalizedX);
            scheduleAnchorCorrection();
        });
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (zoomAnimator == animation) {
                    zoomAnimator = null;
                }
                if (!pinchActive && !correctionScheduled && generation == gestureGeneration) {
                    anchorPdfPoint = null;
                    anchorPageIndex = -1;
                }
            }

            @Override
            public void onAnimationCancel(Animator animation) {
                if (zoomAnimator == animation) {
                    zoomAnimator = null;
                }
            }
        });

        zoomAnimator = animator;
        animator.start();
    }

    // ── Saved Continuous Position Restore ────────────────────────────────────

    /**
     * Restores the saved page and vertical page fraction [0..1] scrolled past
     * the top of the RecyclerView viewport once the page height is measured.
     */
    public void restorePosition(int pageIndex, float normalizedOffset) {
        if (released || adapter.getItemCount() <= 0) return;

        cancelActiveGesture();

        final int targetPage = Math.max(0, Math.min(adapter.getItemCount() - 1, pageIndex));
        final float fraction = clamp(normalizedOffset, 0f, 1f);
        final long generation = gestureGeneration;

        layoutManager.scrollToPositionWithOffset(targetPage, 0);

        OneShotPreDrawListener.add(recyclerView, () -> {
            if (released || generation != gestureGeneration) {
                return;
            }
            View page = layoutManager.findViewByPosition(targetPage);
            if (page == null || page.getHeight() <= 0) {
                return;
            }
            int desiredTop = recyclerView.getPaddingTop()
                    - Math.round(fraction * page.getHeight());
            int correction = page.getTop() - desiredTop;
            if (correction != 0) {
                recyclerView.scrollBy(0, correction);
            }
        });

        recyclerView.requestLayout();
    }

    // ── Lifecycle & Cleanup ──────────────────────────────────────────────────

    public void cancelActiveGesture() {
        cancelActiveAnimation();
        gestureGeneration++;
        pinchActive = false;
        correctionScheduled = false;
        anchorPdfPoint = null;
        anchorPageIndex = -1;
    }

    public void release() {
        released = true;
        cancelActiveGesture();
    }

    // ── Internal Post-Layout Vertical Anchor Correction ──────────────────────

    private void scheduleAnchorCorrection() {
        if (correctionScheduled || anchorPdfPoint == null || released) {
            return;
        }

        correctionScheduled = true;
        final long generation = gestureGeneration;

        OneShotPreDrawListener.add(recyclerView, () -> {
            if (generation != gestureGeneration) {
                return;
            }
            correctionScheduled = false;

            if (released || anchorPdfPoint == null) {
                return;
            }

            DocumentCanvasView anchorPage = findAnchorPageView(anchorPageIndex);
            if (anchorPage != null) {
                PointF currentPoint = anchorPage.getCanvasPointForPdfAnchor(
                        anchorPdfPoint.x,
                        anchorPdfPoint.y
                );
                float actualY = anchorPage.getTop() + currentPoint.y;
                int correction = Math.round(actualY - latestFocusY);
                if (correction != 0) {
                    recyclerView.scrollBy(0, correction);
                }
            }

            if (!pinchActive && (zoomAnimator == null || !zoomAnimator.isRunning())) {
                anchorPdfPoint = null;
                anchorPageIndex = -1;
            }
        });

        recyclerView.requestLayout();
    }

    @Nullable
    private DocumentCanvasView findAnchorPageView(int pageIndex) {
        if (pageIndex < 0) return null;
        RecyclerView.ViewHolder holder = recyclerView.findViewHolderForAdapterPosition(pageIndex);
        if (holder != null && holder.itemView instanceof DocumentCanvasView) {
            return (DocumentCanvasView) holder.itemView;
        }
        return null;
    }

    @Nullable
    private DocumentCanvasView findClosestPageToY(float targetY) {
        DocumentCanvasView closest = null;
        float bestDistance = Float.MAX_VALUE;
        for (int i = 0; i < recyclerView.getChildCount(); i++) {
            View child = recyclerView.getChildAt(i);
            if (!(child instanceof DocumentCanvasView)) continue;
            float dist = (targetY < child.getTop())
                    ? child.getTop() - targetY
                    : (targetY > child.getBottom() ? targetY - child.getBottom() : 0f);
            if (dist < bestDistance) {
                bestDistance = dist;
                closest = (DocumentCanvasView) child;
            }
        }
        return closest;
    }

    private void cancelActiveAnimation() {
        if (zoomAnimator != null) {
            ValueAnimator anim = zoomAnimator;
            zoomAnimator = null;
            anim.cancel();
        }
    }

    private static float clamp(float value, float min, float max) {
        if (Float.isNaN(value) || Float.isInfinite(value)) return min;
        return Math.max(min, Math.min(max, value));
    }
}