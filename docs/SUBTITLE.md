# 字幕扩展

IJK 和 Exo 播放器会自动在视频容器中创建字幕层，无需在应用布局中添加 `SubtitleView`。VLC 继续由其内核渲染字幕。可在播放器启动前或播放时设置：

```java
videoView.setSubtitleEnabled(true);
videoView.setSubtitleTextSize(textSizePx); // 字号，单位 px
videoView.setSubtitleOutline(6f, Color.BLACK); // 描边宽度 px，0 表示关闭
videoView.setSubtitleBackgroundColor(0x99000000); // 半透明黑色，Color.TRANSPARENT 恢复透明
videoView.setSubtitleBackgroundResource(R.drawable.subtitle_gradient); // 渐变等 Drawable 资源
videoView.setSubtitleMargins(leftPx, topPx, rightPx, bottomPx); // 单位 px
videoView.setSubtitleDelay(500);        // 外挂字幕绝对延时，毫秒
videoView.setOnSubtitleErrorListener(error -> {
    // 外挂字幕加载或解析失败，回调在主线程执行
});
videoView.setSubtitlePath(path);        // 外挂字幕；null 切回内嵌字幕
```

字幕描边默认关闭。宽度以 px 为单位，设置为 0 可关闭描边；该配置用于 IJK / Exo，不影响 VLC 内核字幕。

背景默认透明，覆盖字幕控件的整个区域。颜色和资源背景以后一次设置为准，资源设置为 0 可清除背景；配置会在播放器重建字幕层后保留。设置背景后，即使当前没有文字，控件可见时仍可能显示背景。直接使用 `SubtitleView` 时可调用继承的 `setBackgroundColor()` 或 `setBackgroundResource()`。

字号和边距接口均接收 px，调用方使用其他单位时需自行换算。默认字号按 18 sp 换算、默认底边距按 32 dp 换算，其他边距为 0；边距相对于播放器容器。`setSubtitleMargins` 同时更新全部四边。外挂字幕显示期间忽略内嵌字幕显示，原有 `TimedTextListener` 仍会收到内嵌字幕事件。字幕层与播放器容器一起切换全屏和小窗，在播放器 `release()` 时释放；字幕配置保留至下次播放。位置和字号设置目前仅作用于 IJK / Exo 的字幕层，VLC 的字幕样式仍由其内核管理。暂停时调整延时将在恢复字幕刷新后显示。视频截图是否包含字幕取决于截图实现，当前渲染层截图不合成该字幕层。

播放器模块发布前，Rio 使用 Gradle composite build 指向本地 JPlayer 源码；发布后应同步切换所有 JPlayer 依赖到包含字幕层的版本。

字幕功能位于 `top.jessi.videoplayer.extend.subtitle`。使用源码工程时，应用显式依赖 `JPlayer-extend`；发布后使用对应版本的 `JPlayer-extend` 依赖。该模块会引入 `JPlayer-java` 及字幕加载所需依赖。

在布局中使用 `top.jessi.videoplayer.extend.subtitle.widget.SubtitleView`，取得控件后配置：

```java
subtitleView.bindToMediaPlayer(player);
subtitleView.setInitialSubtitleDelay(delayMillis);
subtitleView.setSubtitleCacheDirectory(cacheDirectory); // 可选；null 表示不缓存
subtitleView.setOnSubtitleErrorListener(error -> {
    // 根据需要提示加载或解析失败；回调在主线程执行
});
subtitleView.setSubtitlePath(path);
```

`path` 为本地文件路径或 HTTP(S) 地址；远程加载需要应用具备网络权限。`setInitialSubtitleDelay` 和 `setSubtitleDelay` 设置同一个相对原始字幕时间的绝对延时，单位为毫秒；正数推迟，负数提前，0 恢复原始时间。加载前或播放中均可设置，播放中在下次字幕刷新时生效，切换字幕后继续沿用。控件从窗口移除时会释放引擎；如果单独使用引擎，应在不再使用时调用 `destroy()`。

加载器按扩展名分发 SRT、ASS/SSA、STL 和 TTML，未知扩展名会尝试解析；本地及远程文件均限制为 8 MiB，TTML 限制为 2 MiB，最多解析 20000 条字幕，并限制文本行和字幕内容长度。没有有效字幕的文件按加载失败处理。播放器层加载外挂字幕失败后恢复接收内嵌字幕事件；能否立即显示取决于播放器是否已发出当前内嵌字幕。远程字幕缓存使用来源地址生成的前缀区分同名文件，后台写入原始内容；该缓存只负责写入，不会自动替代网络请求。重叠的外挂字幕按开始时间合并显示，原有单条字幕变化回调返回当前第一条字幕，结束时间采用不包含结束点的规则。具体格式和样式的支持范围取决于现有解析器，需用实际字幕文件验证。远程加载使用系统网络接口，保留原来的请求头规则；字符集自动检测仍使用 juniversalchardet。部分解析器包含第三方版权及许可声明，源码中已保留。
