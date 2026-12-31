package com.xiaobai.quiz;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.view.PixelCopy;
import android.view.View;
import android.view.Window;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 职责：视觉线路的图片来源。
 *   - 截当前窗口：PixelCopy.request(activity.getWindow(), …)（API 24+），主线程回调 + CountDownLatch 同步等待
 *   - 题目图片：img.src 可能是 http(s):// 、// 协议相对地址、data:image/…；前两者下载后转 base64
 *   - 统一输出 data:image/png;base64,…（OpenAI 兼容的 image_url.url 格式）
 * 所有方法都在后台线程调用，别在 UI 线程里等。
 */
final class ScreenCapture {

    /** 截图长边上限（像素）：超过则等比缩小，控制请求体积。 */
    static final int MAX_SIDE_PX = 1280;
    /** 等 PixelCopy 回调的超时（毫秒）。 */
    static final long CAPTURE_TIMEOUT_MS = 1500L;
    /** 图片下载超时（秒）。 */
    static final int IMAGE_TIMEOUT_SEC = 10;
    /** 单张图片最大字节数。 */
    static final int MAX_IMAGE_BYTES = 4 * 1024 * 1024;

    private ScreenCapture() {
    }

    /** 截当前窗口并转成 data URL；任何一步失败返回 null。 */
    static String captureDataUrl(Activity activity) {
        Bitmap bmp = capture(activity, CAPTURE_TIMEOUT_MS);
        if (bmp == null) {
            return null;
        }
        try {
            return encodeDataUrl(bmp);
        } finally {
            try {
                bmp.recycle();
            } catch (Throwable ignored) {
            }
        }
    }

    /** PixelCopy 截屏（同步等待）。activity 的窗口不可见 / API 过低 → null。 */
    static Bitmap capture(final Activity activity, long timeoutMs) {
        if (activity == null || activity.getWindow() == null) {
            return null;
        }
        final Window window = activity.getWindow();
        final View decor = window.getDecorView();
        final int w = decor.getWidth();
        final int h = decor.getHeight();
        if (w <= 0 || h <= 0) {
            return null;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return null;
        }
        final Bitmap bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        final CountDownLatch latch = new CountDownLatch(1);
        final int[] result = new int[]{-1};
        try {
            PixelCopy.request(window, bitmap,
                    new PixelCopy.OnPixelCopyFinishedListener() {
                        public void onPixelCopyFinished(int copyResult) {
                            result[0] = copyResult;
                            latch.countDown();
                        }
                    }, new Handler(Looper.getMainLooper()));
        } catch (Throwable t) {
            HookLog.e("PixelCopy request failed", t);
            return null;
        }
        try {
            if (!latch.await(timeoutMs <= 0 ? CAPTURE_TIMEOUT_MS : timeoutMs, TimeUnit.MILLISECONDS)) {
                HookLog.i("PixelCopy timeout");
                return null;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        if (result[0] != PixelCopy.SUCCESS) {
            HookLog.i("PixelCopy result=" + result[0]);
            return null;
        }
        return scaleDown(bitmap);
    }

    private static Bitmap scaleDown(Bitmap src) {
        int w = src.getWidth();
        int h = src.getHeight();
        int longSide = Math.max(w, h);
        if (longSide <= MAX_SIDE_PX) {
            return src;
        }
        float ratio = MAX_SIDE_PX / (float) longSide;
        int nw = Math.max(1, (int) (w * ratio));
        int nh = Math.max(1, (int) (h * ratio));
        Bitmap out = Bitmap.createScaledBitmap(src, nw, nh, true);
        if (out != src) {
            src.recycle();
        }
        return out;
    }

    static String encodeDataUrl(Bitmap bmp) {
        if (bmp == null) {
            return null;
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream(1 << 16);
        if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, bos)) {
            return null;
        }
        return "data:image/png;base64," + Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
    }

    /**
     * 题目图片 → data URL。
     *   data:image/…  直接返回
     *   //host/path    补 https:
     *   http(s)://     下载后 base64
     */
    static String fetchImageDataUrl(String rawUrl) {
        if (rawUrl == null) {
            return null;
        }
        String url = rawUrl.trim();
        if (url.isEmpty()) {
            return null;
        }
        if (url.startsWith("data:image/")) {
            return url;
        }
        if (url.startsWith("//")) {
            url = "https:" + url;
        }
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return null;
        }
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(IMAGE_TIMEOUT_SEC * 1000);
            conn.setReadTimeout(IMAGE_TIMEOUT_SEC * 1000);
            conn.setInstanceFollowRedirects(true);
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                return null;
            }
            String mime = conn.getContentType();
            if (mime != null && mime.indexOf(';') > 0) {
                mime = mime.substring(0, mime.indexOf(';')).trim();
            }
            if (mime == null || !mime.startsWith("image/")) {
                mime = "image/png";
            }
            InputStream in = conn.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream(1 << 16);
            try {
                byte[] buf = new byte[8192];
                int n;
                int total = 0;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > MAX_IMAGE_BYTES) {
                        return null;
                    }
                    bos.write(buf, 0, n);
                }
            } finally {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
            return "data:" + mime + ";base64," + Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
        } catch (Throwable t) {
            HookLog.i("image download failed: " + url + " / " + t);
            return null;
        } finally {
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    // PixelFormat 常量仅作占位引用，保证导入不被打包器裁剪时不出错
    static int translucentFormat() {
        return PixelFormat.TRANSLUCENT;
    }
}
