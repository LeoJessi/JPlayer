# MP4 播放兼容问题说明

## 问题现象

部分视频链接可以访问，但使用 ExoPlayer 播放时失败；同一视频使用系统播放器或 VLC 可以播放。在故障设备上分别使用原始链接和本地缓存代理链接，ExoPlayer 均出现播放失败。

日志显示，故障设备使用 Android 10（API 29）和 Media3 1.11.2。播放器上报 `Source error`，底层异常为：

```text
androidx.media3.common.ParserException: childAtomSize must be positive
```

首次日志中的异常出现在 `BoxParser.parseVideoSampleEntry`；修复视频轨道后，后续日志显示音频轨道的 `parseAudioSampleEntry` 也遇到相同异常。其他设备是否出现问题，仍取决于它们使用的播放器、解析器版本和实际接收到的媒体数据，不能仅凭故障日志归因于手机型号。

## 问题原因

MP4 使用 box（也称 atom）描述媒体轨道。对原始视频样本的字节检查发现，视频轨道和音频轨道的样本描述中都存在以下结构：

```text
已识别的子 box → 连续零填充 → 末尾的 btrt box
```

所检查的样本包含 72 字节零填充，后面紧接一个大小为 20 字节的 `btrt` box。Media3 1.11.2 解析到零填充时，将其开头读取为下一个子 box 的大小；由于读取结果为 0，触发校验并停止解析。

错误发生在容器解析阶段，尚不能通过切换 FFmpeg 音视频解码器解决。系统播放器和 VLC 能播放，说明它们可以处理该样本，但并不代表所有非标准 MP4 都能被兼容。

## 解决方式

`JPlayer-exo/src/main/java/top/jessi/videoplayer/exo/compat/mp4/` 中的代码基于 `androidx.media3:media3-extractor:1.11.2` 的 MP4 解析源码，按 Apache License 2.0 保留原有许可声明，并迁移到 `top.jessi.videoplayer.exo.compat.mp4` 包，避免与官方类重名。

在兼容版 `BoxParser` 中，仅当遇到子 box 大小为 0，且同时满足以下条件时，跳过零填充并继续解析 `btrt`：

1. 样本描述的起点、大小和待处理位置均在有效数据边界内。
2. 待跳过区域至少包含 4 字节，且全部为零。
3. 样本描述的末尾恰好存在一个长度为 20 字节、类型为 `btrt` 的完整 box。

该规则用于视频轨道解析、音频轨道解析，以及音视频样本描述中对加密元数据的预扫描。其他不满足条件的数据仍按原有校验处理，不会无条件忽略解析错误。字幕轨道保留 Media3 原有的独立解析逻辑。

## 修改位置

- `BoxParser.java`：新增 `findBtrtAfterZeroPadding`，并在视频、音频及加密元数据预扫描入口复用该边界检查。
- `ExoMediaSourceHelper.java`：渐进式播放沿用 Media3 的默认解析器列表，将其中普通 MP4 和分片 MP4 解析器替换为兼容版；创建时匹配 Media3 1.11.2 的相关默认参数。
- `consumer-proguard-rules.pro`：将本模块的强制保留范围收窄至 `top.jessi.videoplayer.exo` 根包，使内部兼容解析器不再被该规则整体强制保留。接入应用或其他依赖的规则仍可能要求保留这些类；例如项目示例 App 的 `app/proguard-rules.pro` 包含 `-keep class top.jessi.videoplayer.** { *; }`。实际包体变化需以接入应用的 Release 构建结果为准。
- `Track.java`、`TrackFragment.java`：复制源码时移除不影响运行逻辑的 Error Prone 返回值注解，并使用项目已有的 AndroidX `@Nullable` 替代 Checker Framework 注解，避免缺失编译期注解依赖。
- `JPlayer-exo/src/main/java/top/jessi/videoplayer/exo/compat/mp4/` 中的其他 Java 文件：为兼容版 MP4 解析器所复制的 Media3 1.11.2 配套源码。

## 适用范围与限制

- 渐进式播放的普通 MP4 和分片 MP4 会使用兼容解析器；具体是否触发兼容逻辑取决于样本描述是否符合上述条件。
- HLS 和 DASH 仍使用 Media3 自身的分片解析路径，不使用本补丁。
- AVI、MKV 等其他容器仍使用 Media3 原有解析器；文件内的音视频及字幕编码是否可播放，还取决于解析器、解码器和设备支持情况。
- 本补丁针对已确认的零填充结构，不能保证兼容所有异常封装或所有字幕格式。

## 验证与后续维护

用户已反馈，修复音视频轨道后的原问题视频在其设备上看起来可以正常播放。之后又扩展了渐进式分片 MP4 的接入并调整混淆规则，这些后续修改尚未由本次代码工作进行编译、单元测试或真机验证。

提交或发布前，请自行编译、部署并验证原问题视频、普通 MP4、渐进式分片 MP4、字幕、多音轨和拖动进度，并检查开启混淆后的 Release 包。HLS、DASH 和其他容器应根据实际使用场景分别回归。

兼容源码与 `JPlayer-exo/build.gradle` 中的 Media3 版本保持一致；接入应用最终解析出的 Media3 版本也应一致。升级 Media3 时，应以目标版本的上游源码重新合并兼容逻辑、核对默认解析器参数，并重新验证上述场景。
