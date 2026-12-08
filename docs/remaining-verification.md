# 未提交改动的验证计划

本文记录 verify-thumbnail-video 分支改动的验证边界，不把静态审查或构建通过误写成真机行为通过。

## ThumbnailManager.kt

### 值得补充的验证

| 项目 | 收益 | 当前可执行性 | 结论 |
|---|---|---|---|
| L1 命中/淘汰后的 Bitmap 生命周期 | 可发现返回对象被 `LruCache.entryRemoved()` recycle 后仍被调用的风险 | 当前分支已移除 `entryRemoved()` 的主动 recycle，避免 get→copy 与淘汰回调竞态；仍需真实 Bitmap/native 内存验证回收成本 | 已修复竞态，安排 instrumentation/真机测试 |
| L2 解码后 copy、写入 L1、返回值 | 可验证 `copy()` 失败和 recycle 时序 | 需要真实 BitmapFactory/Bitmap，现有测试没有可替代的 fake | 暂不新增伪单测 |
| 缓存命中与策略 key 隔离 | 可验证不同封面策略不会复用错误帧 | `cacheKey` 为私有实现，直接暴露测试 API 会扩大无关改动；可通过现有 API 做设备测试 | 暂不改生产代码，后续用真实缓存文件测试 |

建议 instrumentation 场景：生成 L2 JPEG → 首次读取 → L1 命中 → 强制 LRU 淘汰 → 再次读取；同时观察 `isRecycled`、黑图、崩溃和 native 内存。

## VideoPlayerFactory.kt

### 已能验证的部分

- Media3 1.3.1 的 `DefaultExtractorsFactory`、TS flags、`DefaultMediaSourceFactory` API 已通过当前 `assembleDebug` 编译。
- 相关 `@OptIn(UnstableApi::class)` 已存在。

### 仍不能由 JVM 或构建证明的部分

- MP4/MKV/TS/WebM 多格式实际播放；
- 高分辨率视频解码、seek、音画同步；
- 不同硬件解码器和厂商设备行为；
- `FLAG_ALLOW_NON_IDR_KEYFRAMES` 是否改善目标文件且不影响普通视频。

这些验证必须使用包含真实媒体样本的 Android 设备矩阵；当前环境不具备可重复的设备播放验证，因此不新增只断言“对象能创建”的低价值单测。

## QA evidence

`qa-evidence/` 是人工采样证据，不等同于自动化测试。保留正式截图、UI tree、logcat 和性能文件；已删除 `temp*` 临时文件，并用目录 README 说明证据边界。

## 结论

本轮只补充验证说明，不伪造无法执行的 Bitmap/native 或真机播放结论，也不修改已提交的 `c5c3f0c`。
