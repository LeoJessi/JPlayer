# 字幕扩展

字幕功能位于 `top.jessi.videoplayer.extend.subtitle`。使用源码工程时，应用显式依赖 `JPlayer-extend`；发布后使用对应版本的 `JPlayer-extend` 依赖。该模块会引入 `JPlayer-java` 及字幕加载所需依赖。

在布局中使用 `top.jessi.videoplayer.extend.subtitle.widget.SubtitleView`，取得控件后配置：

```java
subtitleView.bindToMediaPlayer(player);
subtitleView.setInitialSubtitleDelay(delayMillis);
subtitleView.setSubtitleCacheDirectory(cacheDirectory); // 可选；null 表示不缓存
subtitleView.setSubtitlePath(path);
```

`path` 为本地文件路径或 HTTP(S) 地址；远程加载需要应用具备网络权限。初始延时以毫秒为单位，在字幕加载完成时应用。已有的 `setSubtitleDelay` 对当前字幕执行增量调整。控件从窗口移除时会释放引擎；如果单独使用引擎，应在不再使用时调用 `destroy()`。

加载器按扩展名分发 SRT、ASS、STL 和 TTML，未知扩展名会尝试解析；具体格式和样式的支持范围取决于现有解析器，需用实际字幕文件验证。远程加载使用系统网络接口，保留原来的请求头规则；字符集自动检测仍使用 juniversalchardet。部分解析器包含第三方版权及许可声明，源码中已保留。
