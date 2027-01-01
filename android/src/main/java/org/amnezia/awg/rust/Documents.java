package org.amnezia.awg.rust;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.provider.OpenableColumns;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.integration.android.IntentIntegrator;
import com.google.zxing.qrcode.QRCodeReader;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/** Picker results are handled once. Never retain URI grants, key data or decoded images in state. */
@SuppressWarnings("deprecation")
final class Documents {
    private static final int FILE = 10, IMAGE = 11, EXPORT = 12, SCAN = 13;
    private static final int LIMIT = 8 * 1024 * 1024;
    private static final Executor WORKER = Executors.newSingleThreadExecutor();
    private final MainActivity host;

    Documents(MainActivity host) {
        this.host = host;
    }

    void open(String type) {
        try {
            if ("scan".equals(type)) {
                new IntentIntegrator(host)
                        .setRequestCode(SCAN)
                        .setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
                        .setPrompt("Наведите камеру на QR-код туннеля")
                        .setOrientationLocked(false)
                        .setBeepEnabled(false)
                        .setBarcodeImageEnabled(false)
                        .initiateScan();
                return;
            }
            int code;
            switch (type) {
                case "file": code = FILE; break;
                case "image": code = IMAGE; break;
                case "export": code = EXPORT; break;
                default: return;
            }
            Intent picker = new Intent(code == EXPORT ? Intent.ACTION_CREATE_DOCUMENT : Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                    .setType(code == EXPORT ? "application/zip" : code == IMAGE ? "image/*" : "*/*");
            if (code == EXPORT) picker.putExtra(Intent.EXTRA_TITLE, "amneziawg-export.zip");
            host.startActivityForResult(picker, code);
        } catch (RuntimeException ignored) {
            host.message("Не удалось открыть камеру или выбор файла.");
        }
    }

    boolean result(int code, int result, Intent data) {
        if (code != FILE && code != IMAGE && code != EXPORT && code != SCAN) return false;
        if (result != Activity.RESULT_OK || data == null) return true;
        if (code == SCAN) {
            String text = IntentIntegrator.parseActivityResult(result, data).getContents();
            if (text == null || text.isEmpty()) host.message("QR-код пуст.");
            else host.event("qr", "", text, new byte[0]);
            return true;
        }
        Uri uri = data.getData();
        if (uri == null || !ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) {
            host.message("Выберите локальный документ.");
            return true;
        }
        WORKER.execute(() -> process(code, uri));
        return true;
    }

    private void deliver(Runnable action) {
        host.runOnUiThread(() -> {
            if (!host.isFinishing() && !host.isDestroyed()) action.run();
        });
    }

    private void process(int code, Uri uri) {
        ContentResolver resolver = host.getContentResolver();
        try {
            if (code == EXPORT) {
                byte[] zip = MainActivity.exportZip();
                if (zip == null || zip.length == 0) {
                    deliver(() -> host.message("Нет профилей для экспорта или не удалось создать ZIP."));
                    return;
                }
                try (OutputStream out = resolver.openOutputStream(uri, "wt")) {
                    if (out == null) throw new IOException();
                    out.write(zip);
                } finally {
                    Arrays.fill(zip, (byte) 0);
                }
                deliver(() -> host.message("Архив сохранён."));
                return;
            }
            byte[] source;
            try (InputStream in = resolver.openInputStream(uri)) {
                if (in == null) throw new IOException();
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                byte[] chunk = new byte[16384];
                int count;
                while ((count = in.read(chunk)) != -1) {
                    if (bytes.size() + count > LIMIT) {
                        deliver(() -> host.message("Выберите файл не больше 8 МиБ."));
                        return;
                    }
                    bytes.write(chunk, 0, count);
                }
                source = bytes.toByteArray();
            }
            if (code == IMAGE) {
                String payload = decode(source);
                deliver(() -> host.event("qr", "", payload, new byte[0]));
            } else {
                String filename = name(resolver, uri);
                deliver(() -> host.event("import", filename, "", source));
            }
        } catch (Exception ignored) {
            deliver(() -> host.message(code == IMAGE ? "Не удалось прочитать QR-код на изображении."
                    : code == EXPORT ? "Не удалось сохранить ZIP." : "Не удалось прочитать файл."));
        }
    }

    private static String name(ContentResolver resolver, Uri uri) {
        try (Cursor c = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String label = c.getString(0);
                if (label != null && !label.isEmpty() && label.length() <= 255) return label;
            }
        } catch (RuntimeException ignored) {
            // Some document providers allow reading but do not supply metadata.
        }
        return "Tunnel.conf";
    }

    private static String decode(byte[] source) throws Exception {
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(source, 0, source.length, opts);
        int edge = Math.max(opts.outWidth, opts.outHeight);
        if (opts.outWidth <= 0 || opts.outHeight <= 0 || edge > 65535) throw new IOException();
        opts.inSampleSize = 1;
        while (edge > 2048 * opts.inSampleSize) opts.inSampleSize *= 2;
        opts.inPreferredConfig = Bitmap.Config.RGB_565;
        opts.inJustDecodeBounds = false;
        Bitmap bmp = BitmapFactory.decodeByteArray(source, 0, source.length, opts);
        if (bmp == null) throw new IOException();
        try {
            int w = bmp.getWidth(), h = bmp.getHeight();
            if (w > 2048 || h > 2048) throw new IOException();
            int[] pixels = new int[w * h];
            bmp.getPixels(pixels, 0, w, 0, 0, w, h);
            RGBLuminanceSource grey = new RGBLuminanceSource(w, h, pixels);
            BinaryBitmap input = new BinaryBitmap(new HybridBinarizer(grey));
            return new QRCodeReader().decode(input,
                    Collections.singletonMap(DecodeHintType.TRY_HARDER, Boolean.TRUE)).getText();
        } finally {
            bmp.recycle();
        }
    }
}
