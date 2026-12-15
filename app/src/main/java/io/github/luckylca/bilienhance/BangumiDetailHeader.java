package io.github.luckylca.bilienhance;

import android.content.Context;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;

/** OGV actions with local library membership; no third-party Bilibili account writes. */
final class BangumiDetailHeader extends LinearLayout {
    static final String TITLE = "bcf-detail-title", META = "bcf-detail-meta", SCORE = "bcf-detail-score";
    static final String PROFILE = "bcf-detail-profile", SOURCE_ACTION = "bcf-source-action";
    static final int SOURCE_LABEL = 0x7bcf0e03;
    private final LinearLayout sourceAction;
    private final TextView details;

    BangumiDetailHeader(Context context, Object coverTag) {
        super(context);
        setOrientation(VERTICAL);
        setBackgroundColor(Color.WHITE);
        FrameLayout banner = new FrameLayout(context);
        ImageView artwork = new ImageView(context);
        artwork.setTag(coverTag);
        artwork.setScaleType(ImageView.ScaleType.CENTER_CROP);
        artwork.setAlpha(.12f);
        banner.addView(artwork, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout information = new LinearLayout(context);
        information.setOrientation(VERTICAL);
        information.setPadding(dp(20), dp(14), dp(20), dp(10));
        LinearLayout top = new LinearLayout(context);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = label("", 20, 0xff18191c);
        title.setTag(TITLE);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        top.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        TextView follow = label("＋ 追番", 14, Color.WHITE);
        follow.setTag("bcf-action-follow");
        follow.setGravity(Gravity.CENTER);
        follow.setPadding(dp(14), dp(6), dp(14), dp(6));
        GradientDrawable pink = new GradientDrawable();
        pink.setColor(0xfffb7299); pink.setCornerRadius(dp(20)); follow.setBackground(pink);
        LinearLayout.LayoutParams followSize = new LinearLayout.LayoutParams(-2, dp(34));
        followSize.setMargins(dp(16), 0, 0, 0); top.addView(follow, followSize);
        information.addView(top, new LinearLayout.LayoutParams(-1, dp(48)));

        LinearLayout metadata = new LinearLayout(context);
        metadata.setGravity(Gravity.CENTER_VERTICAL);
        TextView meta = label("", 12, 0xff9499a0);
        meta.setTag(META); meta.setMaxLines(2); meta.setEllipsize(TextUtils.TruncateAt.END);
        metadata.addView(meta, new LinearLayout.LayoutParams(0, -2, 1));
        TextView score = label("", 13, 0xffff7b38);
        score.setTag(SCORE); score.setPadding(dp(10), 0, dp(16), 0); score.setVisibility(GONE);
        metadata.addView(score);
        details = label("详情  ›", 13, 0xff9499a0);
        details.setTag(PROFILE); details.setGravity(Gravity.CENTER);
        details.setMinHeight(dp(40)); details.setPadding(dp(12), 0, 0, 0);
        metadata.addView(details);
        information.addView(metadata, new LinearLayout.LayoutParams(-1, dp(44)));
        banner.addView(information, new FrameLayout.LayoutParams(-1, -2));
        addView(banner, new LinearLayout.LayoutParams(-1, dp(116)));

        LinearLayout actions = new LinearLayout(context);
        actions.setGravity(Gravity.CENTER);
        actions.setPadding(dp(14), dp(8), dp(14), dp(10));
        String[] names = {"点赞", "投币", "收藏", "缓存", "数据源", "分享"};
        LinearLayout picker = null;
        for (int index = 0; index < names.length; index++) {
            LinearLayout action = new LinearLayout(context);
            action.setOrientation(VERTICAL); action.setGravity(Gravity.CENTER);
            action.setTag(index == 4 ? SOURCE_ACTION : "bcf-action-" + index);
            action.setContentDescription(names[index]);
            action.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
            Icon icon = new Icon(context, index);
            icon.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            action.addView(icon, new LinearLayout.LayoutParams(dp(27), dp(27)));
            TextView text = label(names[index], 12, 0xff9499a0);
            text.setGravity(Gravity.CENTER); text.setPadding(0, dp(5), 0, 0);
            if (index == 4) { text.setTag(SOURCE_LABEL); picker = action; }
            action.addView(text);
            actions.addView(action, new LinearLayout.LayoutParams(0, dp(60), 1));
        }
        sourceAction = picker;
        addView(actions, new LinearLayout.LayoutParams(-1, -2));
        View divider = new View(context); divider.setBackgroundColor(0xfff6f7f8);
        addView(divider, new LinearLayout.LayoutParams(-1, dp(8)));
    }

    void setSourceAction(Runnable open) { sourceAction.setOnClickListener(v -> open.run()); }
    void setDetailsAction(Runnable open) { details.setOnClickListener(v -> open.run()); }
    void setCacheAction(Runnable open) {
        View cache = findViewWithTag("bcf-action-3");
        cache.setOnClickListener(v -> open.run());
    }
    void setLibraryActions(Runnable favorite, Runnable follow) {
        findViewWithTag("bcf-action-2").setOnClickListener(v -> favorite.run());
        findViewWithTag("bcf-action-follow").setOnClickListener(v -> follow.run());
    }
    void setLibraryState(boolean favorite, boolean following, boolean ready) {
        LinearLayout action = findViewWithTag("bcf-action-2");
        action.setEnabled(ready); action.setSelected(favorite); action.setAlpha(ready ? 1f : .5f);
        action.setContentDescription(favorite ? "已收藏，点击取消收藏" : "收藏");
        TextView label = (TextView) action.getChildAt(1);
        label.setText(favorite ? "已收藏" : "收藏"); label.setTextColor(favorite ? 0xfffb7299 : 0xff9499a0);
        action.getChildAt(0).setSelected(favorite); action.getChildAt(0).invalidate();
        TextView follow = findViewWithTag("bcf-action-follow");
        follow.setEnabled(ready); follow.setSelected(following); follow.setAlpha(ready ? 1f : .5f);
        follow.setText(following ? "✓ 已追番" : "＋ 追番");
        follow.setContentDescription(following ? "已追番，点击取消追番" : "追番");
    }
    int sheetTopOnScreen() {
        int[] location = new int[2]; getLocationOnScreen(location);
        int headerTop = location[1];
        int tabsId = getResources().getIdentifier("tabs", "id", getContext().getPackageName());
        View tabs = tabsId == 0 ? null : getRootView().findViewById(tabsId);
        if (tabs != null && tabs.isShown()) {
            tabs.getLocationOnScreen(location);
            if (location[1] > 0 && location[1] <= headerTop) return location[1];
        }
        location[1] = headerTop;
        // Fallback when the client has renamed its intro/comment tab strip.
        return Math.max(dp(100), location[1] - dp(48));
    }
    private TextView label(String value, int size, int color) {
        TextView text = new TextView(getContext()); text.setText(value); text.setTextSize(size); text.setTextColor(color); return text;
    }
    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    /** Local vector silhouettes avoid copying client assets or wiring native write actions. */
    private static final class Icon extends View {
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        final int kind;
        Icon(Context context, int kind) { super(context); this.kind = kind; }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas); canvas.save(); canvas.scale(getWidth() / 28f, getHeight() / 28f);
            paint.setColor(isSelected() ? 0xfffb7299 : 0xff61666d); paint.setStyle(Paint.Style.FILL); paint.setStrokeWidth(2);
            Path path = new Path();
            switch (kind) {
                case 0:
                    canvas.drawRoundRect(2, 12, 7, 25, 1, 1, paint);
                    path.moveTo(9, 12); path.lineTo(13, 7); path.lineTo(15, 2); path.cubicTo(20, 1, 20, 7, 18, 11);
                    path.lineTo(24, 11); path.cubicTo(28, 11, 26, 18, 25, 22); path.quadTo(24, 25, 21, 25);
                    path.lineTo(9, 25); path.close(); canvas.drawPath(path, paint); break;
                case 1:
                    canvas.drawCircle(14, 14, 12, paint); paint.setColor(Color.WHITE); paint.setTypeface(Typeface.DEFAULT_BOLD);
                    paint.setTextSize(17); paint.setTextAlign(Paint.Align.CENTER); canvas.drawText("币", 14, 20, paint); break;
                case 2:
                    for (int i = 0; i < 10; i++) {
                        double angle = -Math.PI / 2 + i * Math.PI / 5; float radius = i % 2 == 0 ? 13 : 6;
                        float x = 14 + (float) Math.cos(angle) * radius, y = 14 + (float) Math.sin(angle) * radius;
                        if (i == 0) path.moveTo(x, y); else path.lineTo(x, y);
                    }
                    path.close(); canvas.drawPath(path, paint); break;
                case 3:
                    canvas.drawRoundRect(2, 9, 26, 26, 4, 4, paint); paint.setColor(Color.WHITE); paint.setStyle(Paint.Style.STROKE);
                    canvas.drawLine(14, 11, 14, 21, paint); canvas.drawLine(9, 16, 14, 21, paint); canvas.drawLine(14, 21, 19, 16, paint);
                    paint.setColor(0xff61666d); canvas.drawLine(14, 1, 14, 8, paint); break;
                case 4:
                    paint.setStyle(Paint.Style.STROKE); paint.setStrokeJoin(Paint.Join.ROUND);
                    path.moveTo(2, 8); path.lineTo(14, 2); path.lineTo(26, 8); path.lineTo(14, 14); path.close();
                    canvas.drawPath(path, paint); path.reset(); path.moveTo(2, 14); path.lineTo(14, 20); path.lineTo(26, 14);
                    canvas.drawPath(path, paint); path.reset(); path.moveTo(2, 20); path.lineTo(14, 26); path.lineTo(26, 20);
                    canvas.drawPath(path, paint); break;
                default:
                    path.moveTo(3, 25); path.cubicTo(3, 13, 10, 9, 17, 9); path.lineTo(17, 2); path.lineTo(28, 13);
                    path.lineTo(17, 23); path.lineTo(17, 16); path.cubicTo(10, 16, 6, 19, 3, 25); path.close(); canvas.drawPath(path, paint);
            }
            canvas.restore();
        }
    }
}
