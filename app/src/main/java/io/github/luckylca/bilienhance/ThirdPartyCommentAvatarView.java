package io.github.luckylca.bilienhance;

import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;

import io.github.luckylca.bilienhance.data.catalog.AvatarLayerPolicy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Draws the portrait within the host avatar slot on a synthetic review row. */
final class ThirdPartyCommentAvatarView extends ImageView {
    private static final int MAX_BYTES = 512 * 1024;
    private static final int MAX_DECODE_SIDE = 192;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final LruCache<String, Bitmap> BITMAPS = new LruCache<>(48);
    private static final ThreadPoolExecutor LOADER = new ThreadPoolExecutor(2, 2,
            20, TimeUnit.SECONDS, new ArrayBlockingQueue<>(24), worker -> {
                Thread thread = new Thread(worker, "BiliCacheFix-CommentAvatar");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.DiscardOldestPolicy());

    private final View original;
    private final float originalAlpha;
    private final Paint placeholder = new Paint(Paint.ANTI_ALIAS_FLAG);
    private String url = "";
    private int binding;

    ThirdPartyCommentAvatarView(View original) {
        super(original.getContext());
        this.original = original;
        originalAlpha = original.getAlpha();
        setScaleType(ScaleType.CENTER_CROP);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        setTag(ThirdPartyCommentAvatarView.class);
        boolean dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(dark ? 0xff38414a : 0xffeef0f3);
        placeholder.setColor(dark ? 0xff929ca7 : 0xff9ca6b2);
        setBackground(circle);
        setClipToOutline(true);
    }

    void bind(String face) {
        original.setAlpha(0f);
        String next = AvatarLayerPolicy.canDescribe(face) ? face : "";
        if (next.equals(url) && getDrawable() != null) return;
        url = next;
        int expected = ++binding;
        Bitmap cached = next.isEmpty() ? null : BITMAPS.get(next);
        if (cached != null) {
            setImageBitmap(cached);
            return;
        }
        setImageDrawable(null);
        if (next.isEmpty()) return;
        LOADER.execute(() -> {
            Bitmap photo;
            try {
                photo = load(next);
                if (photo == null) return;
                BITMAPS.put(next, photo);
            } catch (IOException | IllegalArgumentException failure) {
                return;
            }
            MAIN.post(() -> {
                if (binding == expected) setImageBitmap(photo);
            });
        });
    }

    void removeFrom(FrameLayout parent) {
        binding++;
        original.setAlpha(originalAlpha);
        parent.removeView(this);
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (getDrawable() != null) return;
        float width = getWidth();
        float height = getHeight();
        float center = width / 2f;
        canvas.drawCircle(center, height * 0.37f, width * 0.123f, placeholder);
        canvas.drawOval(width * 0.27f, height * 0.54f, width * 0.73f, height * 0.83f, placeholder);
    }

    private static Bitmap load(String url) throws IOException {
        HttpURLConnection request = (HttpURLConnection) new URL(url).openConnection(Proxy.NO_PROXY);
        request.setInstanceFollowRedirects(false);
        request.setConnectTimeout(3000);
        request.setReadTimeout(5000);
        try {
            if (request.getResponseCode() != HttpURLConnection.HTTP_OK) return null;
            byte[] data;
            try (InputStream input = request.getInputStream();
                 ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[4096];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (output.size() + count > MAX_BYTES) return null;
                    output.write(buffer, 0, count);
                }
                data = output.toByteArray();
            }
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, options);
            int side = Math.max(options.outWidth, options.outHeight);
            if (side <= 0 || side > 8192) return null;
            options.inJustDecodeBounds = false;
            options.inSampleSize = 1;
            while (side / options.inSampleSize > MAX_DECODE_SIDE) options.inSampleSize *= 2;
            return BitmapFactory.decodeByteArray(data, 0, data.length, options);
        } finally {
            request.disconnect();
        }
    }
}
