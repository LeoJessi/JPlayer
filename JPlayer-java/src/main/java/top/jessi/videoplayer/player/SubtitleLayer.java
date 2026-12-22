package top.jessi.videoplayer.player;

import android.view.View;
import java.io.File;

/** 播放器容器使用的字幕层；所有方法应在主线程调用。 */
public interface SubtitleLayer {
    View getView();
    void setPlayer(AbstractPlayer player);
    void setEnabled(boolean enabled);
    void setSubtitlePath(String path);
    void setSubtitleDelay(int milliseconds);
    void setTextSize(float px);
    void setOutline(float widthPx, int color);
    void setBackgroundColor(int color);
    void setBackgroundResource(int resourceId);
    void setCacheDirectory(File directory);
    interface OnErrorListener { void onSubtitleError(Exception exception); }
    default void setOnErrorListener(OnErrorListener listener) { }
    void onTimedText(TimedText text);
    void clear();
    void release();
}
