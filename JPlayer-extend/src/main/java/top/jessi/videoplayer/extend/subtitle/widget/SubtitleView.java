/*
 *                       Copyright (C) of Avery
 *
 *                              _ooOoo_
 *                             o8888888o
 *                             88" . "88
 *                             (| -_- |)
 *                             O\  =  /O
 *                          ____/`- -'\____
 *                        .'  \\|     |//  `.
 *                       /  \\|||  :  |||//  \
 *                      /  _||||| -:- |||||-  \
 *                      |   | \\\  -  /// |   |
 *                      | \_|  ''\- -/''  |   |
 *                      \  .-\__  `-`  ___/-. /
 *                    ___`. .' /- -.- -\  `. . __
 *                 ."" '<  `.___\_<|>_/___.'  >'"".
 *                | | :  `- \`.;`\ _ /`;.`/ - ` : | |
 *                \  \ `-.   \_ __\ /__ _/   .-` /  /
 *           ======`-.____`-.___\_____/___.-`____.-'======
 *                              `=- -='
 *           ^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^^
 *              Buddha bless, there will never be bug!!!
 */

package top.jessi.videoplayer.extend.subtitle.widget;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.text.Html;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.AttributeSet;
import android.util.Log;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.Nullable;

import top.jessi.videoplayer.extend.subtitle.DefaultSubtitleEngine;
import top.jessi.videoplayer.extend.subtitle.SubtitleEngine;
import top.jessi.videoplayer.extend.subtitle.model.Subtitle;

import java.util.List;
import java.io.File;

import top.jessi.videoplayer.player.AbstractPlayer;

/**
 * @author AveryZhong.
 */

@SuppressLint("AppCompatCustomView")
public class SubtitleView extends TextView
        implements SubtitleEngine, SubtitleEngine.OnSubtitleChangeListener,
        SubtitleEngine.OnSubtitlePreparedListener {

    private static final String EMPTY_TEXT = "";

    private DefaultSubtitleEngine mSubtitleEngine;
    private boolean mDestroyOnDetach = true;
    private OnSubtitlePreparedListener externalPreparedListener;
    private OnSubtitleChangeListener externalChangeListener;

    /** 播放器容器切换全屏时会临时脱离窗口，可由容器负责释放。 */
    public void setDestroyOnDetach(boolean destroyOnDetach) {
        mDestroyOnDetach = destroyOnDetach;
    }

    public boolean isInternal = false;

    public boolean hasInternal = false;

    private TextView backGroundText = null;//用于描边的TextView
    private float outlineWidthPx;
    private int outlineColor = Color.BLACK;

    /** 设置文字描边，宽度单位为 px；宽度为 0 时关闭描边。 */
    public void setSubtitleOutline(float widthPx, int color) {
        if (Float.isNaN(widthPx) || Float.isInfinite(widthPx) || widthPx < 0) {
            throw new IllegalArgumentException("Subtitle outline width must be finite and non-negative");
        }
        outlineWidthPx = widthPx;
        outlineColor = color;
        requestLayout();
        invalidate();
    }

    public SubtitleView(final Context context) {
        super(context);
        backGroundText = new TextView(context);
        init();
    }

    public SubtitleView(final Context context, final AttributeSet attrs) {
        super(context, attrs);
        backGroundText = new TextView(context, attrs);
        init();
    }

    public SubtitleView(final Context context, final AttributeSet attrs, final int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        backGroundText = new TextView(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        // 描边文字只绘制轮廓，字幕区域背景由本控件负责绘制。
        backGroundText.setBackgroundColor(Color.TRANSPARENT);
        mSubtitleEngine = new DefaultSubtitleEngine();
        mSubtitleEngine.setOnSubtitlePreparedListener(this);
        mSubtitleEngine.setOnActiveSubtitlesListener(this::renderActiveSubtitles);
    }

    @Override
    public void onSubtitlePrepared(@Nullable final List<Subtitle> subtitles) {
        start();
        if (externalPreparedListener != null) externalPreparedListener.onSubtitlePrepared(subtitles);
    }

    @Override
    public void onSubtitleChanged(@Nullable final Subtitle subtitle) {
        renderSubtitle(subtitle);
        if (externalChangeListener != null) externalChangeListener.onSubtitleChanged(subtitle);
    }

    private void renderActiveSubtitles(List<Subtitle> active) {
        if (active.size() <= 1) {
            onSubtitleChanged(active.isEmpty() ? null : active.get(0));
            return;
        }
        android.text.SpannableStringBuilder combined = new android.text.SpannableStringBuilder();
        for (Subtitle item : active) {
            if (combined.length() > 0) combined.append('\n');
            combined.append(formatSubtitle(item));
        }
        setText(combined);
        if (externalChangeListener != null) externalChangeListener.onSubtitleChanged(active.get(0));
    }

    private void renderSubtitle(@Nullable Subtitle subtitle) {
        if (subtitle == null) {
            setText(EMPTY_TEXT);
        } else {
            setText(formatSubtitle(subtitle));
        }
    }

    private CharSequence formatSubtitle(Subtitle subtitle) {
        String text = subtitle.content == null ? "" : subtitle.content;
        if (subtitle.plainText) return text;
        return Html.fromHtml(text.replace("\r\n", "<br />").replace("\r", "<br />").replace("\n", "<br />"));
    }

    @Override
    public void setSubtitlePath(final String path) {
        isInternal = false;
        setText(EMPTY_TEXT);
        mSubtitleEngine.setSubtitlePath(path);
    }

    @Override
    public void setSubtitleDelay(Integer mseconds) {
        mSubtitleEngine.setSubtitleDelay(mseconds);
    }

    public void setInitialSubtitleDelay(int milliseconds) {
        mSubtitleEngine.setInitialSubtitleDelay(milliseconds);
    }

    public void setSubtitleCacheDirectory(@Nullable File directory) {
        mSubtitleEngine.setSubtitleCacheDirectory(directory);
    }

    public void setPlaySubtitleCacheKey(String cacheKey) {
        mSubtitleEngine.setPlaySubtitleCacheKey(cacheKey);
    }

    public String getPlaySubtitleCacheKey() {
        return mSubtitleEngine.getPlaySubtitleCacheKey();
    }

    @Override
    public void reset() {
        mSubtitleEngine.reset();
        setText(EMPTY_TEXT);
    }

    public void invalidateRenderedSubtitle() {
        mSubtitleEngine.invalidateRenderedSubtitle();
    }

    @Override
    public void start() {
        mSubtitleEngine.start();
    }

    @Override
    public void pause() {
        mSubtitleEngine.pause();
    }

    @Override
    public void resume() {
        mSubtitleEngine.resume();
    }

    @Override
    public void stop() {
        mSubtitleEngine.stop();
    }

    @Override
    public void destroy() {
        mSubtitleEngine.destroy();
    }

    @Override
    public void bindToMediaPlayer(AbstractPlayer mediaPlayer) {
        mSubtitleEngine.bindToMediaPlayer(mediaPlayer);
    }

    @Override
    public void setOnSubtitlePreparedListener(final OnSubtitlePreparedListener listener) {
        externalPreparedListener = listener;
    }

    @Override
    public void setOnSubtitleChangeListener(final OnSubtitleChangeListener listener) {
        externalChangeListener = listener;
    }

    public void setOnSubtitleErrorListener(@Nullable OnSubtitleErrorListener listener) {
        mSubtitleEngine.setOnSubtitleErrorListener(listener);
    }

    @Override
    protected void onDetachedFromWindow() {
        if (mDestroyOnDetach) destroy();
        super.onDetachedFromWindow();
    }

    @Override
    public void setLayoutParams(ViewGroup.LayoutParams params) {
        //同步布局参数
        if (backGroundText != null) backGroundText.setLayoutParams(params);
        super.setLayoutParams(params);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        if (outlineWidthPx > 0) {
            CharSequence tt = backGroundText.getText();
            if (!TextUtils.equals(tt, this.getText())) {
                backGroundText.setText(getText());
            }
            backGroundText.measure(widthMeasureSpec, heightMeasureSpec);
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
    }

    @Override
    public void setTextSize(int unit, float size) {
        super.setTextSize(unit, size);
        if (backGroundText != null) backGroundText.setTextSize(unit, size);
    }

    @Override
    protected void onTextChanged(CharSequence text, int start, int lengthBefore, int lengthAfter) {
        if (backGroundText != null) {
            backGroundText.setText(text);
        }
        super.onTextChanged(text, start, lengthBefore, lengthAfter);
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        if (outlineWidthPx > 0) backGroundText.layout(0, 0, right - left, bottom - top);
        super.onLayout(changed, left, top, right, bottom);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        //其他地方，backGroundText和super的先后顺序影响不会很大，但是此处必须要先绘制backGroundText，
        if (outlineWidthPx > 0) {
            drawBackGroundText();
            backGroundText.draw(canvas);
        }
        super.onDraw(canvas);
    }

    private void drawBackGroundText() {
        TextPaint tp = backGroundText.getPaint();
        //设置描边宽度
        tp.setStrokeWidth(outlineWidthPx);
        //背景描边并填充全部
        tp.setStyle(Paint.Style.STROKE);
        //设置描边颜色
        if (backGroundText.getCurrentTextColor() != outlineColor) backGroundText.setTextColor(outlineColor);
        //将背景的文字对齐方式做同步
        backGroundText.setGravity(getGravity());
    }
}
