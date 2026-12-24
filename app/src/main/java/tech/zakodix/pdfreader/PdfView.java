package tech.zakodix.pdfreader;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.content.ContentResolver;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.util.AttributeSet;
import android.view.GestureDetector;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.animation.DecelerateInterpolator;
import android.widget.OverScroller;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * A minimal, dependency-free PDF viewer view built on top of {@link PdfRenderer}.
 * It supports continuous vertical scrolling, pinch to zoom, double tap zoom and fling.
 */
public class PdfView extends View {

    public interface Listener {
        void onDocumentOpened(int pageCount);

        void onDocumentOpenFailed();

        void onPageChanged(int pageIndex, int pageCount);

        void onTap();
    }

    private static final int STATE_EMPTY = 0;
    private static final int STATE_LOADING = 1;
    private static final int STATE_READY = 2;
    private static final int STATE_ERROR = 3;

    private static final float MAX_ZOOM = 5f;
    private static final float DOUBLE_TAP_ZOOM = 2.5f;
    private static final float UNDER_QUALITY_RATIO = 0.86f;
    private static final float OVER_QUALITY_RATIO = 2.2f;
    // Defensive limits against malicious providers / crafted documents (resource exhaustion).
    private static final long MAX_CACHE_COPY_BYTES = 512L * 1024L * 1024L;
    private static final int MAX_PAGE_COUNT = 20_000;

    private Listener listener;

    // ---- Document state (main thread) ----
    private int state = STATE_EMPTY;
    private volatile int docToken = 0;
    private volatile int qualityEpoch = 0;
    private volatile boolean destroyed = false;

    private int pageCount = 0;
    private float[] pageW;          // page widths in points
    private float[] pageH;          // page heights in points
    private float[] topFit;         // page top at zoom = 1 (in fit-width pixels)
    private float[] heightFit;      // page height at zoom = 1 (in fit-width pixels)
    private float totalFitH = 0f;
    private boolean layoutValid = false;

    private Bitmap[] bitmaps;
    private float[] renderedScale;  // rendered pixels per page point
    private boolean[] renderFailed;

    private float zoom = 1f;
    private float scrollX = 0f;
    private float scrollY = 0f;
    private int lastNotifiedPage = -1;

    // ---- Rendering ----
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "pdf-render");
        t.setPriority(Thread.NORM_PRIORITY);
        return t;
    });
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private PdfRenderer renderer;                 // executor thread only
    private ParcelFileDescriptor rendererPfd;     // executor thread only
    private final File cacheDir;
    private final File cacheFile;

    private final Set<Integer> queuedPages = new HashSet<>();
    private final List<Future<?>> pendingFutures = new ArrayList<>();
    private boolean qualityDirty = true;

    private int maxBitmapPixels;
    private long cacheBudgetBytes;
    private final int touchSlop;
    private final int minFlingVelocity;
    private final int maxFlingVelocity;
    private final int gapPx;
    private final float density;

    // ---- Drawing ----
    private final Paint pagePaint = new Paint();
    private final Paint bitmapPaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
    private final RectF pageRect = new RectF();
    private final int backgroundColor;

    // ---- Gestures ----
    private final OverScroller scroller;
    private final ScaleGestureDetector scaleDetector;
    private final GestureDetector tapDetector;
    private VelocityTracker velocityTracker;
    private ValueAnimator zoomAnimator;
    private int activePointerId = MotionEvent.INVALID_POINTER_ID;
    private float lastTouchX;
    private float lastTouchY;
    private float downX;
    private float downY;
    private boolean dragging = false;
    private boolean pinchActive = false;

    private final Runnable qualityRunnable = new Runnable() {
        @Override
        public void run() {
            if (destroyed || state != STATE_READY || pageCount == 0 || getWidth() == 0 || !layoutValid) {
                return;
            }
            qualityDirty = false;
            startNewQualityEpoch();
        }
    };

    public PdfView(Context context) {
        this(context, null);
    }

    public PdfView(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public PdfView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        density = getResources().getDisplayMetrics().density;
        backgroundColor = getResources().getColor(R.color.bg, context.getTheme());
        pagePaint.setColor(Color.WHITE);
        gapPx = Math.round(8f * density);
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        minFlingVelocity = ViewConfiguration.get(context).getScaledMinimumFlingVelocity();
        maxFlingVelocity = ViewConfiguration.get(context).getScaledMaximumFlingVelocity();
        scroller = new OverScroller(context);

        long maxMemory = Runtime.getRuntime().maxMemory();
        maxBitmapPixels = maxMemory >= 384L * 1024L * 1024L ? 8_000_000 : 6_000_000;
        cacheBudgetBytes = Math.min(96L * 1024L * 1024L, Math.max(32L * 1024L * 1024L, maxMemory / 5L));

        File cache = context.getApplicationContext().getCacheDir();
        cacheDir = cache;
        cacheFile = new File(cache, "current.pdf");

        scaleDetector = new ScaleGestureDetector(context, new ScaleListener());
        scaleDetector.setQuickScaleEnabled(false);
        tapDetector = new GestureDetector(context, new TapListener(), mainHandler);
        tapDetector.setIsLongpressEnabled(false);

        setOverScrollMode(OVER_SCROLL_NEVER);
        setFocusable(true);
        setClickable(true);
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    // ---------------------------------------------------------------------
    // Document opening / closing
    // ---------------------------------------------------------------------

    public void open(Uri uri) {
        if (destroyed) return;
        final int token = ++docToken;
        ++qualityEpoch;
        mainHandler.removeCallbacks(qualityRunnable);
        cancelZoomAnimation();
        scroller.forceFinished(true);
        cancelPendingFutures();
        clearBitmaps();
        queuedPages.clear();

        state = STATE_LOADING;
        qualityDirty = true;
        layoutValid = false;
        pageCount = 0;
        pageW = null;
        pageH = null;
        topFit = null;
        heightFit = null;
        bitmaps = null;
        renderedScale = null;
        renderFailed = null;
        totalFitH = 0f;
        zoom = 1f;
        scrollX = 0f;
        scrollY = 0f;
        lastNotifiedPage = -1;
        invalidate();

        final Context appContext = getContext().getApplicationContext();
        executor.submit(() -> {
            closeRendererOnExecutor();
            if (destroyed || token != docToken) return;

            PdfRenderer newRenderer = null;
            ParcelFileDescriptor newPfd = null;
            try {
                OpenedDoc doc = openDocumentOnExecutor(appContext, uri);
                newRenderer = doc.renderer;
                newPfd = doc.pfd;

                final int n = newRenderer.getPageCount();
                if (n <= 0) throw new IOException("PDF has no pages");
                if (n > MAX_PAGE_COUNT) throw new IOException("PDF has too many pages");
                final float[] ws = new float[n];
                final float[] hs = new float[n];
                for (int i = 0; i < n; i++) {
                    PdfRenderer.Page page = newRenderer.openPage(i);
                    try {
                        float w = page.getWidth();
                        float h = page.getHeight();
                        if (w <= 0 || h <= 0) throw new IOException("Invalid page size");
                        ws[i] = w;
                        hs[i] = h;
                    } finally {
                        page.close();
                    }
                }

                // All good: hand the renderer over to the executor-owned fields.
                renderer = newRenderer;
                rendererPfd = newPfd;
                newRenderer = null;
                newPfd = null;
                mainHandler.post(() -> onDocumentReady(token, ws, hs));
            } catch (Throwable t) {
                closeQuietly(newRenderer);
                closeQuietly(newPfd);
                mainHandler.post(() -> onDocumentFailed(token));
            }
        });
    }

    public void shutdown() {
        destroyed = true;
        mainHandler.removeCallbacks(qualityRunnable);
        cancelZoomAnimation();
        cancelPendingFutures();
        clearBitmaps();
        try {
            executor.submit(this::closeRendererOnExecutor);
        } catch (RuntimeException ignored) {
            // executor already shut down
        }
        executor.shutdown();
    }

    private void onDocumentReady(int token, float[] ws, float[] hs) {
        if (destroyed || token != docToken) return;

        pageW = ws;
        pageH = hs;
        pageCount = ws.length;
        bitmaps = new Bitmap[pageCount];
        renderedScale = new float[pageCount];
        renderFailed = new boolean[pageCount];
        queuedPages.clear();
        zoom = 1f;
        scrollX = 0f;
        scrollY = 0f;
        lastNotifiedPage = -1;
        state = STATE_READY;
        qualityDirty = true;
        rebuildLayout();
        clampScroll();

        if (listener != null) listener.onDocumentOpened(pageCount);
        scheduleQualityUpdate(0);
        updateCurrentPage();
        invalidate();
    }

    private void onDocumentFailed(int token) {
        if (destroyed || token != docToken) return;
        state = STATE_ERROR;
        pageCount = 0;
        layoutValid = false;
        if (listener != null) listener.onDocumentOpenFailed();
        invalidate();
    }

    private static final class OpenedDoc {
        final PdfRenderer renderer;
        final ParcelFileDescriptor pfd;

        OpenedDoc(PdfRenderer renderer, ParcelFileDescriptor pfd) {
            this.renderer = renderer;
            this.pfd = pfd;
        }
    }

    /**
     * Executor thread only. Opens a seekable file descriptor and a PdfRenderer for it.
     * Providers that hand out non-seekable pipes are handled by copying to the app cache.
     */
    private OpenedDoc openDocumentOnExecutor(Context ctx, Uri uri) throws IOException {
        String scheme = uri.getScheme();
        if (!"content".equalsIgnoreCase(scheme) && !"file".equalsIgnoreCase(scheme)) {
            throw new IOException("Unsupported URI scheme");
        }
        if ("file".equalsIgnoreCase(scheme)) {
            String path = uri.getPath();
            if (path == null) throw new IOException("Bad file URI");
            ParcelFileDescriptor pfd = ParcelFileDescriptor.open(new File(path), ParcelFileDescriptor.MODE_READ_ONLY);
            try {
                return new OpenedDoc(new PdfRenderer(pfd), pfd);
            } catch (Throwable t) {
                closeQuietly(pfd);
                throw toIo(t);
            }
        }

        ContentResolver cr = ctx.getContentResolver();
        ParcelFileDescriptor direct = null;
        try {
            direct = cr.openFileDescriptor(uri, "r");
            if (direct != null && direct.getStatSize() > 0) {
                try {
                    return new OpenedDoc(new PdfRenderer(direct), direct);
                } catch (SecurityException se) {
                    if (isPasswordError(se)) {
                        closeQuietly(direct);
                        throw se;
                    }
                    // Non-seekable / odd descriptor: fall through to a local copy.
                } catch (IOException | IllegalArgumentException e) {
                    // Non-seekable / odd descriptor: fall through to a local copy.
                }
                closeQuietly(direct);
                direct = null;
            } else if (direct != null) {
                closeQuietly(direct);
                direct = null;
            }
        } catch (SecurityException se) {
            closeQuietly(direct);
            direct = null;
            if (isPasswordError(se)) throw se;
        } catch (IOException e) {
            closeQuietly(direct);
            direct = null;
        }

        // Copy the stream into the app cache so PdfRenderer always gets a seekable file.
        if (cacheFile.exists()) {
            //noinspection ResultOfMethodCallIgnored
            cacheFile.delete();
        }
        try (InputStream in = cr.openInputStream(uri);
             OutputStream out = new FileOutputStream(cacheFile)) {
            if (in == null) throw new IOException("No input stream for " + uri);
            byte[] buffer = new byte[64 * 1024];
            long copied = 0;
            int read;
            while ((read = in.read(buffer)) > 0) {
                copied += read;
                if (copied > MAX_CACHE_COPY_BYTES) {
                    throw new IOException("PDF is too large to cache");
                }
                out.write(buffer, 0, read);
            }
        } catch (IOException | SecurityException e) {
            //noinspection ResultOfMethodCallIgnored
            cacheFile.delete();
            throw toIo(e);
        }

        ParcelFileDescriptor copied = ParcelFileDescriptor.open(cacheFile, ParcelFileDescriptor.MODE_READ_ONLY);
        try {
            return new OpenedDoc(new PdfRenderer(copied), copied);
        } catch (Throwable t) {
            closeQuietly(copied);
            throw toIo(t);
        }
    }

    private void closeRendererOnExecutor() {
        if (renderer != null) {
            try {
                renderer.close();
            } catch (RuntimeException ignored) {
                // ignore
            }
            renderer = null;
        }
        if (rendererPfd != null) {
            closeQuietly(rendererPfd);
            rendererPfd = null;
        }
        if (cacheFile != null && cacheFile.exists()) {
            //noinspection ResultOfMethodCallIgnored
            cacheFile.delete();
        }
    }

    private static boolean isPasswordError(Throwable t) {
        String message = t.getMessage();
        return message != null && message.toLowerCase(Locale.ROOT).contains("password");
    }

    private static IOException toIo(Throwable t) {
        return (t instanceof IOException) ? (IOException) t : new IOException(t);
    }

    private static void closeQuietly(ParcelFileDescriptor pfd) {
        if (pfd != null) {
            try {
                pfd.close();
            } catch (IOException | RuntimeException ignored) {
                // ignore
            }
        }
    }

    private static void closeQuietly(PdfRenderer r) {
        if (r != null) {
            try {
                r.close();
            } catch (RuntimeException ignored) {
                // ignore
            }
        }
    }

    // ---------------------------------------------------------------------
    // Layout / zoom / scrolling math
    // ---------------------------------------------------------------------

    private void rebuildLayout() {
        int w = getWidth();
        if (w <= 0 || pageCount == 0 || pageW == null) {
            layoutValid = false;
            return;
        }
        if (topFit == null || topFit.length != pageCount) {
            topFit = new float[pageCount];
            heightFit = new float[pageCount];
        }
        float y = 0f;
        float pageWpx = w;
        for (int i = 0; i < pageCount; i++) {
            topFit[i] = y;
            heightFit[i] = pageWpx * (pageH[i] / pageW[i]);
            y += heightFit[i] + gapPx;
        }
        totalFitH = y - gapPx;
        layoutValid = true;
    }

    private float minZoom() {
        if (!layoutValid) return 1f;
        float maxPageH = 0f;
        for (int i = 0; i < pageCount; i++) {
            if (heightFit[i] > maxPageH) maxPageH = heightFit[i];
        }
        if (maxPageH <= 0f) return 1f;
        float fitPage = getHeight() / maxPageH;
        return Math.max(0.2f, Math.min(1f, fitPage));
    }

    private float originX() {
        float contentW = getWidth() * zoom;
        return Math.max(0f, (getWidth() - contentW) * 0.5f) - scrollX;
    }

    private float originY() {
        float contentH = totalFitH * zoom;
        return Math.max(0f, (getHeight() - contentH) * 0.5f) - scrollY;
    }

    private float maxScrollX() {
        return Math.max(0f, getWidth() * zoom - getWidth());
    }

    private float maxScrollY() {
        if (!layoutValid) return 0f;
        return Math.max(0f, totalFitH * zoom - getHeight());
    }

    private void clampScroll() {
        scrollX = clamp(scrollX, 0f, maxScrollX());
        scrollY = clamp(scrollY, 0f, maxScrollY());
    }

    private void setZoomAround(float newZoom, float focusX, float focusY) {
        float min = minZoom();
        newZoom = clamp(newZoom, min, MAX_ZOOM);
        if (Math.abs(newZoom - zoom) < 0.0001f) return;

        // Keep the content point under the focus stationary on screen.
        float cx = (focusX - originX()) / zoom;
        float cy = (focusY - originY()) / zoom;
        zoom = newZoom;

        float contentW = getWidth() * zoom;
        float contentH = totalFitH * zoom;
        float wantedOriginX = focusX - cx * zoom;
        float wantedOriginY = focusY - cy * zoom;

        scrollX = clamp(-wantedOriginX, 0f, Math.max(0f, contentW - getWidth()));
        scrollY = clamp(-wantedOriginY, 0f, Math.max(0f, contentH - getHeight()));
        invalidate();
    }

    private void scrollByPixels(float dx, float dy) {
        scrollX = clamp(scrollX + dx, 0f, maxScrollX());
        scrollY = clamp(scrollY + dy, 0f, maxScrollY());
        invalidate();
    }

    private int currentPageIndex() {
        if (!layoutValid || pageCount == 0) return 0;
        float y = (getHeight() * 0.5f - originY()) / zoom;
        return pageIndexAtFitY(y);
    }

    private int pageIndexAtFitY(float y) {
        if (y <= 0f) return 0;
        for (int i = 0; i < pageCount; i++) {
            if (y < topFit[i] + heightFit[i]) return i;
        }
        return pageCount - 1;
    }

    private void updateCurrentPage() {
        if (state != STATE_READY || !layoutValid || pageCount == 0) return;
        int page = currentPageIndex();
        if (page != lastNotifiedPage) {
            lastNotifiedPage = page;
            if (listener != null) listener.onPageChanged(page, pageCount);
        }
    }

    private static float clamp(float value, float min, float max) {
        return value < min ? min : (value > max ? max : value);
    }

    // ---------------------------------------------------------------------
    // View callbacks
    // ---------------------------------------------------------------------

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (state != STATE_READY || pageCount == 0) return;

        if (oldw == 0 || w != oldw) {
            int anchorPage = (oldw > 0 && layoutValid) ? pageIndexAtFitY((0f - originY()) / zoom) : 0;
            rebuildLayout();
            zoom = clamp(zoom, minZoom(), MAX_ZOOM);
            scrollX = 0f;
            scrollY = (oldw > 0 && layoutValid) ? topFit[anchorPage] * zoom : 0f;
            clampScroll();
            qualityDirty = true;
            scheduleQualityUpdate(0);
            updateCurrentPage();
            invalidate();
        } else {
            float newZoom = clamp(zoom, minZoom(), MAX_ZOOM);
            if (Math.abs(newZoom - zoom) > 0.0001f) {
                zoom = newZoom;
                qualityDirty = true;
                scheduleQualityUpdate(0);
            }
            clampScroll();
            invalidate();
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        canvas.drawColor(backgroundColor);
        if (state != STATE_READY || !layoutValid || pageCount == 0) return;

        float ox = originX();
        float oy = originY();
        float pageWidth = getWidth() * zoom;
        int first = firstVisiblePage();
        int last = lastVisiblePage(first);
        if (first < 0) return;

        for (int i = first; i <= last; i++) {
            float top = oy + topFit[i] * zoom;
            float bottom = top + heightFit[i] * zoom;
            pageRect.set(ox, top, ox + pageWidth, bottom);
            Bitmap bitmap = (bitmaps != null && i < bitmaps.length) ? bitmaps[i] : null;
            if (bitmap != null && !bitmap.isRecycled()) {
                canvas.drawBitmap(bitmap, null, pageRect, bitmapPaint);
            } else {
                canvas.drawRect(pageRect, pagePaint);
            }
        }
        updateCurrentPage();
        scheduleVisibleRenders();
    }

    private int firstVisiblePage() {
        if (!layoutValid) return -1;
        float topY = (0f - originY()) / zoom;
        float bottomY = (getHeight() - originY()) / zoom;
        for (int i = 0; i < pageCount; i++) {
            if (topFit[i] + heightFit[i] > topY && topFit[i] < bottomY) return i;
        }
        return -1;
    }

    private int lastVisiblePage(int first) {
        if (first < 0) return -1;
        float bottomY = (getHeight() - originY()) / zoom;
        int last = first;
        for (int i = first; i < pageCount; i++) {
            if (topFit[i] < bottomY) last = i;
            else break;
        }
        return last;
    }

    // ---------------------------------------------------------------------
    // Bitmap rendering
    // ---------------------------------------------------------------------

    private float desiredScaleFor(int page, float targetZoom) {
        float w = (float) getWidth() * targetZoom;
        float h = w * (pageH[page] / pageW[page]);
        double pixels = (double) w * (double) h;
        if (pixels > maxBitmapPixels) {
            float factor = (float) Math.sqrt(maxBitmapPixels / pixels);
            w *= factor;
        }
        if (w < 1f) w = 1f;
        return w / pageW[page];
    }

    private boolean needsRender(int page) {
        if (renderFailed != null && renderFailed[page]) return false;
        Bitmap bitmap = bitmaps != null ? bitmaps[page] : null;
        if (bitmap == null || bitmap.isRecycled()) return true;
        float want = desiredScaleFor(page, zoom);
        float have = renderedScale[page];
        return have < want * UNDER_QUALITY_RATIO || have > want * OVER_QUALITY_RATIO;
    }

    private void scheduleQualityUpdate(long delayMs) {
        mainHandler.removeCallbacks(qualityRunnable);
        if (delayMs <= 0) mainHandler.post(qualityRunnable);
        else mainHandler.postDelayed(qualityRunnable, delayMs);
    }

    private void startNewQualityEpoch() {
        if (state != STATE_READY || !layoutValid) return;
        ++qualityEpoch;
        cancelPendingFutures();
        queuedPages.clear();
        if (renderFailed != null) Arrays.fill(renderFailed, false);
        scheduleVisibleRenders();
    }

    private void scheduleVisibleRenders() {
        if (state != STATE_READY || qualityDirty || !layoutValid || pageCount == 0
                || getWidth() == 0 || bitmaps == null || zoomAnimator != null) {
            return;
        }
        int first = firstVisiblePage();
        if (first < 0) return;
        int last = lastVisiblePage(first);

        float topY = (0f - originY()) / zoom;
        float bottomY = (getHeight() - originY()) / zoom;
        float centerY = (topY + bottomY) * 0.5f;

        int from = Math.max(0, first - 1);
        int to = Math.min(pageCount - 1, last + 1);
        List<Integer> candidates = new ArrayList<>(to - from + 1);
        for (int i = from; i <= to; i++) candidates.add(i);

        final float[] weights = new float[pageCount];
        for (int i = from; i <= to; i++) {
            weights[i] = Math.abs(topFit[i] + heightFit[i] * 0.5f - centerY);
        }
        candidates.sort((a, b) -> Float.compare(weights[a], weights[b]));

        for (int page : candidates) {
            if (queuedPages.contains(page)) continue;
            if (!needsRender(page)) continue;
            enqueueRender(page, zoom);
        }
    }

    private void enqueueRender(final int page, final float targetZoom) {
        if (destroyed || renderer == null) return;
        final int token = docToken;
        final int epoch = qualityEpoch;
        final int viewWidth = getWidth();
        final float pw = pageW[page];
        final float ph = pageH[page];
        queuedPages.add(page);

        Future<?> future = executor.submit(() -> {
            Bitmap result = null;
            if (!destroyed && token == docToken && renderer != null) {
                try {
                    float w = (float) viewWidth * targetZoom;
                    float h = w * (ph / pw);
                    double pixels = (double) w * (double) h;
                    if (pixels > maxBitmapPixels) {
                        float factor = (float) Math.sqrt(maxBitmapPixels / pixels);
                        w *= factor;
                        h *= factor;
                    }
                    int bitmapW = Math.max(1, Math.round(w));
                    int bitmapH = Math.max(1, Math.round(h));

                    PdfRenderer.Page renderPage = renderer.openPage(page);
                    try {
                        Bitmap bitmap = Bitmap.createBitmap(bitmapW, bitmapH, Bitmap.Config.ARGB_8888);
                        bitmap.eraseColor(Color.WHITE);
                        try {
                            Matrix matrix = new Matrix();
                            matrix.setScale(bitmapW / pw, bitmapH / ph);
                            renderPage.render(bitmap, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                            result = bitmap;
                        } catch (Throwable t) {
                            bitmap.recycle();
                            throw t;
                        }
                    } finally {
                        renderPage.close();
                    }
                } catch (Throwable t) {
                    result = null;
                }
            }
            final Bitmap rendered = result;
            mainHandler.post(() -> onPageRendered(token, epoch, page, rendered));
        });
        pendingFutures.add(future);
    }

    private void onPageRendered(int token, int epoch, int page, Bitmap bitmap) {
        if (destroyed || token != docToken || epoch != qualityEpoch || state != STATE_READY) {
            if (bitmap != null && !bitmap.isRecycled()) bitmap.recycle();
            return;
        }
        queuedPages.remove(page);
        if (bitmap == null) {
            if (renderFailed != null && page < renderFailed.length) renderFailed[page] = true;
            return;
        }
        if (bitmaps == null || page >= bitmaps.length || pageW == null || page >= pageW.length) {
            bitmap.recycle();
            return;
        }
        Bitmap old = bitmaps[page];
        bitmaps[page] = bitmap;
        renderedScale[page] = bitmap.getWidth() / pageW[page];
        if (old != null && old != bitmap && !old.isRecycled()) old.recycle();
        evictCache();
        invalidate();
    }

    private void evictCache() {
        if (bitmaps == null) return;
        long total = 0;
        for (Bitmap b : bitmaps) {
            if (b != null && !b.isRecycled()) total += b.getAllocationByteCount();
        }
        if (total <= cacheBudgetBytes) return;

        int first = firstVisiblePage();
        int last = lastVisiblePage(first);
        int center = currentPageIndex();
        int n = bitmaps.length;
        Integer[] candidates = new Integer[n];
        for (int i = 0; i < n; i++) candidates[i] = i;
        Arrays.sort(candidates, (a, b) -> Integer.compare(Math.abs(b - center), Math.abs(a - center)));

        for (int idx : candidates) {
            if (total <= cacheBudgetBytes) break;
            boolean visible = first >= 0 && idx >= first && idx <= last;
            if (visible) continue;
            Bitmap b = bitmaps[idx];
            if (b == null || b.isRecycled()) continue;
            total -= b.getAllocationByteCount();
            b.recycle();
            bitmaps[idx] = null;
            renderedScale[idx] = 0f;
        }
    }

    private void cancelPendingFutures() {
        for (Future<?> f : pendingFutures) {
            f.cancel(false);
        }
        pendingFutures.clear();
    }

    private void clearBitmaps() {
        if (bitmaps != null) {
            for (int i = 0; i < bitmaps.length; i++) {
                Bitmap b = bitmaps[i];
                if (b != null && !b.isRecycled()) b.recycle();
                bitmaps[i] = null;
            }
        }
    }

    // ---------------------------------------------------------------------
    // Gestures
    // ---------------------------------------------------------------------

    private final class ScaleListener extends ScaleGestureDetector.SimpleOnScaleGestureListener {
        @Override
        public boolean onScaleBegin(ScaleGestureDetector detector) {
            scroller.forceFinished(true);
            cancelZoomAnimation();
            pinchActive = true;
            dragging = false;
            return true;
        }

        @Override
        public boolean onScale(ScaleGestureDetector detector) {
            qualityDirty = true;
            setZoomAround(zoom * detector.getScaleFactor(), detector.getFocusX(), detector.getFocusY());
            return true;
        }

        @Override
        public void onScaleEnd(ScaleGestureDetector detector) {
            pinchActive = false;
            qualityDirty = true;
            scheduleQualityUpdate(140);
        }
    }

    private final class TapListener extends GestureDetector.SimpleOnGestureListener {
        @Override
        public boolean onDown(MotionEvent e) {
            return true;
        }

        @Override
        public boolean onSingleTapConfirmed(MotionEvent e) {
            if (state == STATE_READY) performClick();
            return true;
        }

        @Override
        public boolean onDoubleTap(MotionEvent e) {
            if (state == STATE_READY) handleDoubleTap(e.getX(), e.getY());
            return true;
        }
    }

    private void handleDoubleTap(float focusX, float focusY) {
        if (!layoutValid) return;
        scroller.forceFinished(true);
        cancelZoomAnimation();
        mainHandler.removeCallbacks(qualityRunnable);
        float target = zoom > 1.08f ? 1f : Math.min(DOUBLE_TAP_ZOOM, MAX_ZOOM);
        if (Math.abs(target - zoom) < 0.001f) return;

        qualityDirty = true;
        final float start = zoom;
        ValueAnimator animator = ValueAnimator.ofFloat(start, target);
        animator.setDuration(220);
        animator.setInterpolator(new DecelerateInterpolator());
        animator.addUpdateListener(a -> setZoomAround((float) a.getAnimatedValue(), focusX, focusY));
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (zoomAnimator == animation) zoomAnimator = null;
                if (state == STATE_READY) {
                    qualityDirty = true;
                    scheduleQualityUpdate(40);
                }
            }
        });
        zoomAnimator = animator;
        animator.start();
    }

    private void cancelZoomAnimation() {
        ValueAnimator animator = zoomAnimator;
        if (animator != null) {
            zoomAnimator = null;
            animator.cancel();
        }
    }

    private void recycleVelocityTracker() {
        if (velocityTracker != null) {
            velocityTracker.recycle();
            velocityTracker = null;
        }
    }

    @Override
    public boolean performClick() {
        super.performClick();
        if (state == STATE_READY && listener != null) listener.onTap();
        return true;
    }

    @SuppressLint("ClickableViewAccessibility") // taps are dispatched to performClick() via GestureDetector
    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (state != STATE_READY) return false;

        final int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            // Reset before GestureDetector sees the event: its onDoubleTap callback may start a new zoom animation.
            scroller.forceFinished(true);
            cancelZoomAnimation();
            recycleVelocityTracker();
            velocityTracker = VelocityTracker.obtain();
            activePointerId = event.getPointerId(0);
            lastTouchX = event.getX();
            lastTouchY = event.getY();
            downX = lastTouchX;
            downY = lastTouchY;
            dragging = false;
            pinchActive = false;
        }

        scaleDetector.onTouchEvent(event);
        tapDetector.onTouchEvent(event);

        switch (action) {
            case MotionEvent.ACTION_DOWN:
                if (velocityTracker != null) velocityTracker.addMovement(event);
                break;

            case MotionEvent.ACTION_POINTER_DOWN:
                pinchActive = true;
                dragging = false;
                break;

            case MotionEvent.ACTION_MOVE: {
                if (pinchActive || scaleDetector.isInProgress()) break;
                int index = event.findPointerIndex(activePointerId);
                if (index < 0) break;
                float x = event.getX(index);
                float y = event.getY(index);
                float dx = x - lastTouchX;
                float dy = y - lastTouchY;
                if (!dragging && (Math.abs(x - downX) > touchSlop || Math.abs(y - downY) > touchSlop)) {
                    dragging = true;
                    if (zoomAnimator != null) cancelZoomAnimation();
                }
                if (dragging) {
                    scrollByPixels(-dx, -dy);
                }
                lastTouchX = x;
                lastTouchY = y;
                if (velocityTracker != null) velocityTracker.addMovement(event);
                break;
            }

            case MotionEvent.ACTION_POINTER_UP: {
                int pointerId = event.getPointerId(event.getActionIndex());
                if (event.getPointerCount() == 2) {
                    // Pinch finished, one finger remains. Continue as a clean single-finger drag.
                    pinchActive = false;
                    dragging = false;
                    recycleVelocityTracker();
                    velocityTracker = VelocityTracker.obtain();
                    int newIndex = event.getActionIndex() == 0 ? 1 : 0;
                    activePointerId = event.getPointerId(newIndex);
                    lastTouchX = event.getX(newIndex);
                    lastTouchY = event.getY(newIndex);
                    downX = lastTouchX;
                    downY = lastTouchY;
                } else if (pointerId == activePointerId) {
                    int newIndex = event.getActionIndex() == 0 ? 1 : 0;
                    if (newIndex < event.getPointerCount()) {
                        activePointerId = event.getPointerId(newIndex);
                        lastTouchX = event.getX(newIndex);
                        lastTouchY = event.getY(newIndex);
                    }
                }
                break;
            }

            case MotionEvent.ACTION_UP: {
                if (!pinchActive && dragging && velocityTracker != null && zoomAnimator == null) {
                    velocityTracker.computeCurrentVelocity(1000, maxFlingVelocity);
                    float vx = velocityTracker.getXVelocity(activePointerId);
                    float vy = velocityTracker.getYVelocity(activePointerId);
                    if (Math.abs(vx) > minFlingVelocity || Math.abs(vy) > minFlingVelocity) {
                        int startX = Math.round(scrollX);
                        int startY = Math.round(scrollY);
                        int maxX = (int) Math.ceil(maxScrollX());
                        int maxY = (int) Math.ceil(maxScrollY());
                        scroller.fling(startX, startY, Math.round(-vx), Math.round(-vy), 0, maxX, 0, maxY);
                        postInvalidateOnAnimation();
                    }
                }
                dragging = false;
                pinchActive = false;
                activePointerId = MotionEvent.INVALID_POINTER_ID;
                recycleVelocityTracker();
                break;
            }

            case MotionEvent.ACTION_CANCEL:
                dragging = false;
                pinchActive = false;
                activePointerId = MotionEvent.INVALID_POINTER_ID;
                recycleVelocityTracker();
                break;

            default:
                break;
        }
        return true;
    }

    @Override
    public void computeScroll() {
        if (scroller.computeScrollOffset()) {
            scrollX = clamp(scroller.getCurrX(), 0f, maxScrollX());
            scrollY = clamp(scroller.getCurrY(), 0f, maxScrollY());
            postInvalidateOnAnimation();
        }
    }

    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        if (state == STATE_READY && event.getAction() == MotionEvent.ACTION_SCROLL
                && event.isFromSource(InputDevice.SOURCE_MOUSE)) {
            float v = event.getAxisValue(MotionEvent.AXIS_VSCROLL);
            float h = event.getAxisValue(MotionEvent.AXIS_HSCROLL);
            if (v != 0f || h != 0f) {
                float step = 64f * density;
                scrollByPixels(-h * step, -v * step);
                return true;
            }
        }
        return super.onGenericMotionEvent(event);
    }
}
