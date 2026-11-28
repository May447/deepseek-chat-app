package io.github.may447.chatdemo;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Log;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * 把导出文件流式写入系统「下载」目录：API 29+ 用 MediaStore，API 26–28 直写文件。
 *
 * <p>关键点是流式：POST body 直接从 socket 复制到目标流，不经过内存缓冲，
 * 也不经过 WebView 的 JS 桥。之前用 base64 把整份 zip 塞进 JS 桥会把 UI 线程卡死。
 */
final class DownloadStore {

    private static final String TAG = "ChatDemo";
    private static final int BUFFER_SIZE = 8192;

    private final Context context;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private Uri archiveUri;
    private File archiveFile;
    private OutputStream archiveStream;
    private String archiveMime;
    private String archiveName;

    DownloadStore(Context context) {
        this.context = context.getApplicationContext();
    }

    /** 流式保存；返回最终使用的文件名，失败时抛 IOException。 */
    String save(String fileName, String mimeType, InputStream body) throws IOException {
        String name = sanitizeFileName(fileName, mimeType);
        String type = mimeType == null || mimeType.isEmpty()
                ? "application/octet-stream" : mimeType;
        ContentResolver resolver = context.getContentResolver();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, name);
            values.put(MediaStore.Downloads.MIME_TYPE, type);
            values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            values.put(MediaStore.Downloads.IS_PENDING, 1);
            Uri target = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (target == null) {
                throw new IOException("无法创建下载记录");
            }
            try {
                OutputStream output = resolver.openOutputStream(target);
                if (output == null) {
                    throw new IOException("无法写入下载目录");
                }
                try {
                    copy(body, output);
                } finally {
                    output.close();
                }
            } catch (IOException | RuntimeException failure) {
                resolver.delete(target, null, null);
                if (failure instanceof IOException) {
                    throw (IOException) failure;
                }
                throw new IOException(failure);
            }
            ContentValues ready = new ContentValues();
            ready.put(MediaStore.Downloads.IS_PENDING, 0);
            resolver.update(target, ready, null, null);
        } else {
            File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (!dir.exists() && !dir.mkdirs()) {
                throw new IOException("无法创建下载目录");
            }
            File file = new File(dir, name);
            FileOutputStream output = new FileOutputStream(file);
            try {
                copy(body, output);
            } finally {
                output.close();
            }
            MediaScannerConnection.scanFile(context, new String[]{file.getAbsolutePath()},
                    new String[]{type}, null);
        }

        Log.i(TAG, "saved download: " + name + " (" + type + ")");
        notifySaved(name);
        return name;
    }

    /**
     * 开始一次分块导出的落盘（页面把 ZIP 逐块交给原生，不再在内存里拼整包 blob）。
     * 与 {@link #save} 不同，这里只打开目标流，由后续 chunk 逐块写入。
     */
    synchronized void beginArchive(String fileName, String mimeType) throws IOException {
        if (archiveStream != null) {
            abortArchive();
        }
        String name = sanitizeFileName(fileName, mimeType);
        String type = mimeType == null || mimeType.isEmpty() ? "application/zip" : mimeType;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, name);
            values.put(MediaStore.Downloads.MIME_TYPE, type);
            values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            values.put(MediaStore.Downloads.IS_PENDING, 1);
            Uri target = context.getContentResolver()
                    .insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (target == null) {
                throw new IOException("无法创建下载记录");
            }
            OutputStream stream = context.getContentResolver().openOutputStream(target);
            if (stream == null) {
                context.getContentResolver().delete(target, null, null);
                throw new IOException("无法写入下载目录");
            }
            archiveUri = target;
            archiveStream = stream;
        } else {
            File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (!dir.exists() && !dir.mkdirs()) {
                throw new IOException("无法创建下载目录");
            }
            File file = new File(dir, name);
            archiveFile = file;
            archiveStream = new FileOutputStream(file);
        }
        archiveMime = type;
        archiveName = name;
        Log.i(TAG, "archive begin: " + name);
    }

    synchronized void appendArchiveChunk(byte[] data) throws IOException {
        if (archiveStream == null) {
            throw new IOException("没有进行中的导出");
        }
        archiveStream.write(data);
    }

    synchronized void endArchive() throws IOException {
        if (archiveStream == null) {
            throw new IOException("没有进行中的导出");
        }
        try {
            archiveStream.flush();
        } finally {
            archiveStream.close();
            archiveStream = null;
        }
        if (archiveUri != null) {
            ContentValues ready = new ContentValues();
            ready.put(MediaStore.Downloads.IS_PENDING, 0);
            context.getContentResolver().update(archiveUri, ready, null, null);
            archiveUri = null;
        }
        if (archiveFile != null) {
            MediaScannerConnection.scanFile(context, new String[]{archiveFile.getAbsolutePath()},
                    new String[]{archiveMime}, null);
            archiveFile = null;
        }
        Log.i(TAG, "archive end: " + archiveName + " (" + archiveMime + ")");
        notifySaved(archiveName);
        archiveName = null;
    }

    synchronized void abortArchive() {
        if (archiveStream != null) {
            try {
                archiveStream.close();
            } catch (IOException ignored) {
                // 中断时关闭失败不影响清理
            }
            archiveStream = null;
        }
        if (archiveUri != null) {
            try {
                context.getContentResolver().delete(archiveUri, null, null);
            } catch (Throwable ignored) {
                // ContentResolver 可能已经随进程退出不可用
            }
            archiveUri = null;
        }
        if (archiveFile != null) {
            //noinspection ResultOfMethodCallIgnored
            archiveFile.delete();
            archiveFile = null;
        }
        archiveName = null;
    }

    private static void copy(InputStream body, OutputStream output) throws IOException {
        byte[] buffer = new byte[BUFFER_SIZE];
        int read;
        while ((read = body.read(buffer)) != -1) {
            output.write(buffer, 0, read);
        }
        output.flush();
    }

    private void notifySaved(final String name) {
        mainHandler.post(() -> Toast.makeText(context, "已保存到下载目录：" + name,
                Toast.LENGTH_LONG).show());
    }

    private static String sanitizeFileName(String name, String mimeType) {
        String base = name == null ? "" : name.trim();
        base = base.replaceAll("[\\\\/:*?\"<>|\\r\\n\\t]", "_");
        while (base.startsWith(".")) {
            base = base.substring(1);
        }
        if (base.isEmpty()) {
            base = "download";
        }
        if (base.length() > 128) {
            base = base.substring(0, 128);
        }
        if (!base.contains(".")) {
            String extension = android.webkit.MimeTypeMap.getSingleton()
                    .getExtensionFromMimeType(mimeType == null ? "" : mimeType);
            if (extension != null && !extension.isEmpty()) {
                base = base + "." + extension;
            }
        }
        return base;
    }
}
