package com.thinker91130.camport;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.YuvImage;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 落盘出口：照片进 Pictures/CamPort，录像进 Movies/CamPort，都让系统相册可见。
 * Android 10 起走 MediaStore 的 RELATIVE_PATH，更老的版本退回公共目录 + 扫描。
 */
public final class MediaSink {

    private static final String PHOTO_DIR = "CamPort";
    private static final String VIDEO_DIR = "CamPort";

    private MediaSink() {
    }

    public static String stamp() {
        return new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
    }

    /** 存一张 YUY2 帧（已按当前旋转角摆正）。 */
    public static String saveJpeg(Context ctx, byte[] yuy2, int length, int width, int height,
                                  int rotation) {
        return saveJpeg(ctx, yuy2, length, width, height, rotation, false, false);
    }

    /**
     * 存一张 YUY2 帧。
     *
     * @param flipVertical CPU/YuvImage 行序与 GL 预览纹理方向不一致时，在编码前按行翻转。
     * @param mirrorHorizontal 匹配预览的水平镜像（如内窥镜自动镜像）。
     */
    public static String saveJpeg(Context ctx, byte[] yuy2, int length, int width, int height,
                                  int rotation, boolean flipVertical,
                                  boolean mirrorHorizontal) {
        String name = "CamPort_" + stamp() + ".jpg";
        try {
            if (flipVertical) {
                flipYuy2Rows(yuy2, width, height);
            }
            YuvImage image = new YuvImage(yuy2, ImageFormat.YUY2, width, height, null);
            ByteArrayOutputStream jpg = new ByteArrayOutputStream(length / 4);
            image.compressToJpeg(new android.graphics.Rect(0, 0, width, height), 92, jpg);

            byte[] out;
            int turn = ((rotation % 360) + 360) % 360;
            if (turn == 0 && !mirrorHorizontal) {
                out = jpg.toByteArray();
            } else {
                Bitmap src = BitmapFactory.decodeByteArray(jpg.toByteArray(), 0, jpg.size());
                if (src == null) {
                    return null;
                }
                Matrix m = new Matrix();
                /* 镜像作用在原始帧坐标，旋转仍在最后，与预览“先纹理翻转、再几何旋转”一致。 */
                if (mirrorHorizontal) {
                    m.postScale(-1f, 1f);
                }
                if (turn != 0) {
                    m.postRotate(turn);
                }
                Bitmap dst = Bitmap.createBitmap(src, 0, 0, src.getWidth(), src.getHeight(), m, true);
                ByteArrayOutputStream again = new ByteArrayOutputStream(length / 4);
                dst.compress(Bitmap.CompressFormat.JPEG, 92, again);
                out = again.toByteArray();
                if (dst != src) {
                    dst.recycle();
                }
                src.recycle();
            }

            Uri uri = insert(ctx, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, name, "image/jpeg",
                    out.length, Environment.DIRECTORY_PICTURES + "/" + PHOTO_DIR);
            if (uri == null) {
                return null;
            }
            if ("file".equals(uri.getScheme())) {
                if (!writeDirect(uri, out)) {
                    return null;
                }
            } else {
                try (OutputStream os = ctx.getContentResolver().openOutputStream(uri)) {
                    if (os == null) {
                        return null;
                    }
                    os.write(out);
                }
            }
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues done = new ContentValues();
                done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                ctx.getContentResolver().update(uri, done, null, null);
            }
            return name;
        } catch (Throwable t) {
            return null;
        }
    }

    /** YUY2 整行上下翻转；行内 Y/U/V 字节顺序保持不变。 */
    private static void flipYuy2Rows(byte[] yuy2, int width, int height) {
        final int rowBytes = width * 2;
        if (rowBytes <= 0 || height <= 1 || yuy2.length < rowBytes * height) {
            return;
        }
        byte[] tmp = new byte[rowBytes];
        for (int top = 0, bottom = (height - 1) * rowBytes;
             top < bottom;
             top += rowBytes, bottom -= rowBytes) {
            System.arraycopy(yuy2, top, tmp, 0, rowBytes);
            System.arraycopy(yuy2, bottom, yuy2, top, rowBytes);
            System.arraycopy(tmp, 0, yuy2, bottom, rowBytes);
        }
    }

    /** 录像：先占一条 MediaStore 记录拿到 fd，编完再清 IS_PENDING */
    public static final class Video {
        public final ParcelFileDescriptor pfd;
        final Uri uri;
        final String name;
        final File file;      // 仅 Android 9 及以下有值

        Video(ParcelFileDescriptor pfd, Uri uri, String name, File file) {
            this.pfd = pfd;
            this.uri = uri;
            this.name = name;
            this.file = file;
        }
    }

    public static Video openVideo(Context ctx, String name) {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                Uri uri = insert(ctx, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, name,
                        "video/mp4", 0, Environment.DIRECTORY_MOVIES + "/" + VIDEO_DIR);
                if (uri == null) {
                    return null;
                }
                ParcelFileDescriptor pfd = ctx.getContentResolver().openFileDescriptor(uri, "rw");
                if (pfd == null) {
                    return null;
                }
                return new Video(pfd, uri, name, null);
            }
            File folder = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_MOVIES), VIDEO_DIR);
            if (!folder.exists() && !folder.mkdirs()) {
                return null;
            }
            File file = new File(folder, name);
            ParcelFileDescriptor pfd = ParcelFileDescriptor.open(file,
                    ParcelFileDescriptor.MODE_READ_WRITE | ParcelFileDescriptor.MODE_CREATE
                            | ParcelFileDescriptor.MODE_TRUNCATE);
            return new Video(pfd, Uri.fromFile(file), name, file);
        } catch (Throwable t) {
            return null;
        }
    }

    public static void finishVideo(Context ctx, Video video) {
        if (video == null) {
            return;
        }
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues done = new ContentValues();
                done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                ctx.getContentResolver().update(video.uri, done, null, null);
            } else if (video.file != null) {
                MediaScannerConnection.scanFile(ctx, new String[]{video.file.getAbsolutePath()},
                        new String[]{"video/mp4"}, null);
            }
        } catch (Throwable ignored) {
        }
    }

    private static Uri insert(Context ctx, Uri collection, String name, String mime, long size,
                              String relativeDir) {
        ContentResolver cr = ctx.getContentResolver();
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            cv.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            cv.put(MediaStore.MediaColumns.RELATIVE_PATH, relativeDir);
            cv.put(MediaStore.MediaColumns.IS_PENDING, 1);
            return cr.insert(collection, cv);
        }
        /* Android 9 及以下：直接写公共目录，再通知相册扫描 */
        try {
            String dir = relativeDir.substring(relativeDir.indexOf('/') + 1);
            File folder = new File(Environment.getExternalStoragePublicDirectory(
                    relativeDir.startsWith("Pictures") ? Environment.DIRECTORY_PICTURES
                            : Environment.DIRECTORY_MOVIES), dir);
            if (!folder.exists() && !folder.mkdirs()) {
                return null;
            }
            File file = new File(folder, name);
            if (!file.createNewFile() && !file.exists()) {
                return null;
            }
            Uri uri = Uri.fromFile(file);
            MediaScannerConnection.scanFile(ctx, new String[]{file.getAbsolutePath()},
                    new String[]{mime}, null);
            return uri;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 老系统上 openOutputStream 对 file:// 不可用，这里补一个直写分支 */
    static boolean writeDirect(Uri uri, byte[] data) {
        try (FileOutputStream fos = new FileOutputStream(uri.getPath())) {
            fos.write(data);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }
}
