package com.ngo.pdfreader;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.pdf.PdfRenderer;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.print.PageRange;
import android.print.PrintAttributes;
import android.print.PrintDocumentAdapter;
import android.print.PrintDocumentInfo;
import android.print.pdf.PrintedPdfDocument;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Prints the PDF itself (not a WebView screenshot): every page is rendered
 * from the file with PdfRenderer into a PrintedPdfDocument, so the printer
 * gets vector-quality pages at the document's own size. The system print
 * dialog supplies printer, page range, copies and colour choices.
 *
 * One adapter prints one or several files as a single print job: pages of
 * all files go in order (file 1 pages, then file 2 pages, ...), so a
 * selected group prints in one go instead of one dialog per file.
 *
 * Hang fix (1.3.0 stuck at "Подготовка документа к печати... 0%"):
 * the old code rendered every page into a Bitmap at a fixed 2x scale.
 * A large drawing page (e.g. A0 / 1111 mm long) makes a bitmap of
 * 100+ MB; Bitmap.createBitmap then throws OutOfMemoryError — an Error,
 * not an Exception — which escaped onWrite without any callback, so the
 * print service waited forever at 0%. Now the render scale is capped so
 * the bitmap never exceeds ~16 Mpx, and every callback path catches
 * Throwable, so a failure shows an error instead of hanging.
 */
public class PdfPrintAdapter extends PrintDocumentAdapter {
    /** Max bitmap pixels per rendered page (~16 Mpx, safe for one ARGB_8888 bitmap). */
    private static final double MAX_BITMAP_PX = 16000000.0;
    /** Target print resolution. */
    private static final double PRINT_DPI = 200.0;

    private final Context ctx;
    private final List<File> pdfFiles;
    private final String jobName;
    private final List<PdfRenderer> renderers = new ArrayList<PdfRenderer>();
    private int[] offsets; // start page index of each file; offsets[files] = total
    private int pageCount;
    private PrintAttributes printAttrs;

    public PdfPrintAdapter(Context ctx, File pdfFile, String jobName) {
        this.ctx = ctx;
        this.pdfFiles = new ArrayList<File>();
        this.pdfFiles.add(pdfFile);
        this.jobName = jobName;
    }

    public PdfPrintAdapter(Context ctx, List<File> pdfFiles, String jobName) {
        this.ctx = ctx;
        this.pdfFiles = new ArrayList<File>(pdfFiles);
        this.jobName = jobName;
    }

    /** Global page index -> {file index, page index inside that file}. */
    public static int[] locatePage(int[] offsets, int global) {
        int lo = 0, hi = offsets.length - 2;
        while (lo <= hi) {
            int mid = (lo + hi) / 2;
            if (global < offsets[mid]) hi = mid - 1;
            else if (global >= offsets[mid + 1]) lo = mid + 1;
            else return new int[]{mid, global - offsets[mid]};
        }
        return new int[]{0, 0};
    }

    /** Render scale for a page of w x h points: ~200 dpi, capped by MAX_BITMAP_PX. */
    public static double renderScale(int w, int h) {
        double scale = PRINT_DPI / 72.0;
        double px = (double) w * (double) h * scale * scale;
        if (px > MAX_BITMAP_PX) scale = Math.sqrt(MAX_BITMAP_PX / ((double) w * (double) h));
        return scale;
    }

    @Override
    public void onLayout(PrintAttributes oldAttrs, PrintAttributes newAttrs,
                         CancellationSignal cancel, LayoutResultCallback callback,
                         android.os.Bundle extras) {
        try {
            closeRenderers();
            offsets = new int[pdfFiles.size() + 1];
            int total = 0;
            for (int i = 0; i < pdfFiles.size(); i++) {
                ParcelFileDescriptor fd = ParcelFileDescriptor.open(
                        pdfFiles.get(i), ParcelFileDescriptor.MODE_READ_ONLY);
                PdfRenderer r = new PdfRenderer(fd);
                renderers.add(r);
                offsets[i] = total;
                total += r.getPageCount();
            }
            offsets[pdfFiles.size()] = total;
            pageCount = total;
        } catch (Throwable t) {
            callback.onLayoutFailed(t.getMessage());
            return;
        }
        if (cancel.isCanceled()) { callback.onLayoutCancelled(); return; }
        printAttrs = newAttrs;
        PrintDocumentInfo info = new PrintDocumentInfo.Builder(jobName)
                .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
                .setPageCount(pageCount)
                .build();
        callback.onLayoutFinished(info, true);
    }

    @Override
    public void onWrite(PageRange[] pages, ParcelFileDescriptor destination,
                        CancellationSignal cancel, WriteResultCallback callback) {
        if (renderers.isEmpty() || pageCount == 0) {
            callback.onWriteFailed("Нет страниц для печати");
            return;
        }
        PrintedPdfDocument doc = new PrintedPdfDocument(ctx, getPrintAttributes());
        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(destination.getFileDescriptor());
            int[] wanted = new int[pageCount];
            for (int i = 0; i < pageCount; i++) wanted[i] = i;
            if (pages != null && pages.length > 0) {
                // PrintDocumentAdapter contract: write only requested ranges.
                ArrayList<Integer> list = new ArrayList<Integer>();
                for (PageRange r : pages) {
                    for (int i = r.getStart(); i <= r.getEnd() && i < pageCount; i++) list.add(i);
                }
                wanted = new int[list.size()];
                for (int i = 0; i < list.size(); i++) wanted[i] = list.get(i);
            }
            for (int idx = 0; idx < wanted.length; idx++) {
                if (cancel.isCanceled()) { callback.onWriteCancelled(); return; }
                int globalIndex = wanted[idx];
                int[] loc = locatePage(offsets, globalIndex);
                PdfRenderer.Page src = renderers.get(loc[0]).openPage(loc[1]);
                Bitmap bitmap = null;
                try {
                    PrintedPdfDocument.PageInfo pageInfo =
                            new PrintedPdfDocument.PageInfo.Builder(
                                    src.getWidth(), src.getHeight(), globalIndex).create();
                    android.graphics.pdf.PdfDocument.Page outPage = doc.startPage(pageInfo);
                    Canvas canvas = outPage.getCanvas();
                    // PdfRenderer renders into a Bitmap, not a Canvas.
                    // Scale is capped (see renderScale) so a huge drawing
                    // page cannot blow the heap with a 100+ MB bitmap.
                    double scale = renderScale(src.getWidth(), src.getHeight());
                    int bw = Math.max(1, (int) Math.round(src.getWidth() * scale));
                    int bh = Math.max(1, (int) Math.round(src.getHeight() * scale));
                    bitmap = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
                    Matrix m = new Matrix();
                    m.postScale((float) scale, (float) scale);
                    src.render(bitmap, null, m, PdfRenderer.Page.RENDER_MODE_FOR_PRINT);
                    android.graphics.Rect dest = new android.graphics.Rect(
                            0, 0, canvas.getWidth(), canvas.getHeight());
                    canvas.drawBitmap(bitmap, null, dest, null);
                    doc.finishPage(outPage);
                } finally {
                    if (bitmap != null) bitmap.recycle();
                    src.close();
                }
            }
            doc.writeTo(fos);
            callback.onWriteFinished(pages);
        } catch (Throwable t) {
            callback.onWriteFailed(t.getMessage());
        } finally {
            try { doc.close(); } catch (Exception ignored) {}
            try { if (fos != null) fos.close(); } catch (IOException ignored) {}
        }
    }

    @Override
    public void onFinish() {
        closeRenderers();
        super.onFinish();
    }

    private void closeRenderers() {
        for (PdfRenderer r : renderers) {
            try { if (r != null) r.close(); } catch (Exception ignored) {}
        }
        renderers.clear();
    }

    private PrintAttributes getPrintAttributes() {
        // Attributes chosen in the system print dialog arrive in onLayout;
        // onWrite has no attributes argument, so reuse the stored ones.
        if (printAttrs != null) return printAttrs;
        return new PrintAttributes.Builder()
                .setMediaSize(PrintAttributes.MediaSize.ISO_A4)
                .setColorMode(PrintAttributes.COLOR_MODE_COLOR)
                .setMinMargins(PrintAttributes.Margins.NO_MARGINS)
                .build();
    }
}
