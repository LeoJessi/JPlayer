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

package top.jessi.videoplayer.extend.subtitle;

import androidx.annotation.Nullable;

import top.jessi.videoplayer.extend.subtitle.model.Subtitle;

import java.util.List;

/**
 * @author AveryZhong.
 */

public class SubtitleFinder {
    private SubtitleFinder() {
        throw new AssertionError("No instance for you");
    }

    @Nullable
    public static Subtitle find(long position, List<Subtitle> subtitles) {
        List<Subtitle> active = findAll(position, subtitles);
        return active.isEmpty() ? null : active.get(0);
    }

    /** The input is ordered by actual start time; intervals may overlap. */
    public static List<Subtitle> findAll(long position, List<Subtitle> subtitles) {
        List<Subtitle> active = new java.util.ArrayList<>();
        if (subtitles == null) return active;
        for (Subtitle subtitle : subtitles) {
            if (subtitle.start.mseconds > position) break;
            if (position < subtitle.end.mseconds) active.add(subtitle);
        }
        return active;
    }

}
