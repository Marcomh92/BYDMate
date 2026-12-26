package com.whatsapp;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Shader;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;

/** Draws a large test picture and serves it, readable only through the notification's grant. */
public final class LabPictures extends ContentProvider {
    private static final int WIDTH = 2400;
    private static final int HEIGHT = 1800;

    static Uri create(Context context) throws IOException {
        String name = "photo-" + System.currentTimeMillis() + ".jpg";
        Bitmap bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setShader(new LinearGradient(0, 0, 0, 1200, 0xFF3A7BD5, 0xFFF9D976, Shader.TileMode.CLAMP));
        canvas.drawRect(0, 0, WIDTH, HEIGHT, paint);
        paint.setShader(null);
        paint.setColor(0xFFFFF3C4);
        canvas.drawCircle(1800, 500, 180, paint);
        paint.setColor(0xFF2E7D32);
        canvas.drawRect(0, 1200, WIDTH, HEIGHT, paint);
        // The border shows whether the card cuts the picture off.
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(60);
        paint.setColor(Color.RED);
        canvas.drawRect(30, 30, WIDTH - 30, HEIGHT - 30, paint);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(Color.WHITE);
        paint.setTextSize(260);
        canvas.drawText("LAB PHOTO", 380, 1550, paint);
        try (FileOutputStream out = new FileOutputStream(new File(context.getCacheDir(), name))) {
            bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out);
        }
        bitmap.recycle();
        return Uri.parse("content://com.whatsapp.lab.pictures/" + name);
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File file = new File(getContext().getCacheDir(), new File(uri.getLastPathSegment()).getName());
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public String getType(Uri uri) {
        return "image/jpeg";
    }

    @Override
    public Cursor query(Uri uri, String[] columns, String selection, String[] args, String order) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] args) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] args) {
        return 0;
    }
}
