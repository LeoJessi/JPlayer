package top.jessi.videoplayer.extend.subtitle;

import android.content.Context;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;

import java.io.File;
import java.util.concurrent.atomic.AtomicInteger;

import top.jessi.videoplayer.extend.subtitle.model.Subtitle;
import top.jessi.videoplayer.extend.subtitle.widget.SubtitleView;
import top.jessi.videoplayer.player.AbstractPlayer;
import top.jessi.videoplayer.player.SubtitleLayer;
import top.jessi.videoplayer.player.TimedText;

/** IJK 和 Exo 使用的字幕显示层。 */
public final class PlayerSubtitleLayer implements SubtitleLayer {
    private final SubtitleView view;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private boolean external;
    private boolean released;
    private OnErrorListener errorListener;
    private String latestInternalText = "";
    private final AtomicInteger generation = new AtomicInteger();

    public PlayerSubtitleLayer(Context context) {
        view = new SubtitleView(context);
        view.setDestroyOnDetach(false);
        view.setGravity(Gravity.CENTER);
        view.setTextColor(Color.WHITE);
        view.setTextSize(18);
        view.setOnSubtitleErrorListener(error -> {
            if (released) return;
            external = false;
            showInternalText(latestInternalText);
            if (errorListener != null) errorListener.onSubtitleError(error);
        });
    }

    @Override public View getView() { return view; }
    @Override public void setPlayer(AbstractPlayer player) { view.bindToMediaPlayer(player); }
    @Override public void setEnabled(boolean value) {
        view.setVisibility(value ? View.VISIBLE : View.GONE);
    }
    @Override public void setSubtitlePath(String path) {
        generation.incrementAndGet();
        external = !TextUtils.isEmpty(path);
        view.reset();
        if (external) view.setSubtitlePath(path);
        else showInternalText(latestInternalText);
    }
    @Override public void setSubtitleDelay(int milliseconds) { view.setSubtitleDelay(milliseconds); }
    @Override public void setTextSize(float px) { view.setTextSize(TypedValue.COMPLEX_UNIT_PX, px); }
    @Override public void setOutline(float widthPx, int color) { view.setSubtitleOutline(widthPx, color); }
    @Override public void setBackgroundColor(int color) { view.setBackgroundColor(color); }
    @Override public void setBackgroundResource(int resourceId) { view.setBackgroundResource(resourceId); }
    @Override public void setCacheDirectory(File directory) { view.setSubtitleCacheDirectory(directory); }
    @Override public void setOnErrorListener(OnErrorListener listener) { errorListener = listener; }
    @Override public void onTimedText(TimedText text) {
        final String value = text == null ? "" : text.getText();
        final int currentGeneration = generation.get();
        mainHandler.post(() -> {
            if (released || currentGeneration != generation.get()) return;
            latestInternalText = value;
            if (!external) showInternalText(value);
        });
    }
    private void showInternalText(String value) {
        Subtitle subtitle = new Subtitle();
        subtitle.content = value;
        subtitle.plainText = true;
        view.onSubtitleChanged(subtitle);
    }
    @Override public void clear() {
        generation.incrementAndGet();
        latestInternalText = "";
        view.invalidateRenderedSubtitle();
        view.setText("");
    }
    @Override public void release() {
        released = true;
        errorListener = null;
        mainHandler.removeCallbacksAndMessages(null);
        view.destroy();
        view.setText("");
    }
}
