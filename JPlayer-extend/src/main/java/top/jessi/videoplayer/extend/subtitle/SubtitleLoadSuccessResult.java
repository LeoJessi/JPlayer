package top.jessi.videoplayer.extend.subtitle;

import top.jessi.videoplayer.extend.subtitle.model.TimedTextObject;

public class SubtitleLoadSuccessResult {
    public String fileName;
    public String content;
    public byte[] bytes;
    public TimedTextObject timedTextObject;
    public String subtitlePath;
    SubtitleIndex index;
}
