# verify-thumbnail-video 分支说明

本分支用于隔离验证主支 `c5c3f0c fix: improve search navigation and media refresh` 之后尚未接入主流程的缩略图/视频播放器改动。

## 本分支范围

- `ThumbnailManager.kt`：修正 L1/L2 读取时的 Bitmap 所有权边界，返回调用方独立副本；仅在副本创建成功后 recycle 原始磁盘解码 Bitmap。
- `VideoPlayerFactory.kt`：保留 TS extractor 配置，验证 Media3 1.3.1 编译兼容性。
- 文档和 QA 证据：作为验证记录，不改变主支业务流程。

## 不在本分支范围

- 不修改搜索、权限、Reader 导航等已在主支提交的功能；
- 不把一次性脚本或导出的 Media3 源码重新放回仓库；
- 不声称真机多格式播放或 native Bitmap 生命周期已经通过。

## 验收要求

1. `testDebugUnitTest` 相关测试通过；
2. `assembleDebug` 通过；
3. Android instrumentation/真机验证 L1/L2 缓存、LRU 淘汰、Bitmap recycle；
4. 真机验证 MP4/MKV/TS/WebM、高分辨率、seek 和音画同步；
5. 通过后再考虑合并回主支。
