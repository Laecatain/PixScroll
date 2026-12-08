# ISSUE-002: ThumbnailManager 的 L1 内存缓存会把调用方手里的 Bitmap recycle 掉

## 状态

Open — 已修复竞态，仍需 instrumentation/真机验证 Bitmap native 生命周期。

## 1. 现象/隐患

`ThumbnailManager` 的 L1 是 `LruCache<String, Bitmap>`，淘汰回调里会 `oldValue.recycle()`
（`ThumbnailManager.kt` 的 `entryRemoved`）。同时 `getBitmap()` 的 L1 命中路径是：

```kotlin
memoryCache.get(key)?.let { return it }   // 直接把缓存里的实例交出去
```

于是调用方拿到的 Bitmap 可能被缓存**在后台悄悄回收**，再使用就抛
`Can't call ... on a recycled bitmap`（崩溃）。

## 2. 为什么现在不修

- `getBitmap()` **没有任何调用方**（全仓只有定义与 KDoc；UI 实际走 `getThumbFile` + Coil / `generateThumbnail`）；
- `exists()` 同样没有调用方；
- 修它需要改整张缓存的内存契约（`entryRemoved` 不再 recycle、改 L21/L59 的 KDoc、`clearCache`/`trimMemory` 语义变化、补 L1/L2 命中测试），
  为一个死方法做这些不划算。

## 3. 顺带记下的两个次要问题

`getBitmap()` 的 L2 分支里：

```kotlin
val cached = bitmap.copy(Bitmap.Config.RGB_565, false)
if (cached != null) memoryCache.put(key, cached)
bitmap.recycle()
return cached?.copy(Bitmap.Config.RGB_565, false)   // 第二次拷贝多余
```

1. 多余的第二次拷贝（`cached` 已是 RGB_565 副本），每张多约 0.1–0.2 MB 峰值内存；
2. 若第一次 `copy` 失败返回 null，原图已被 recycle，函数返回 null —— 旧实现此时返回的是可用原图。

## 4. 将来真要用 L1 读取时，二选一

| 方案 | 做法 | 代价 |
|------|------|------|
| A. 交副本 | 保留 `entryRemoved` 的 recycle；L1/L2 都返回 `copy(...)` | 每次命中多一次拷贝，安全 |
| B. 交实例 | 删除 `entryRemoved` 的 recycle（交给 GC）；KDoc 标注"返回的 Bitmap 由缓存持有，禁止 mutate/recycle" | 零拷贝，但契约更严，需要调用方自律 |

先有调用方和频率数据，再拍板；不要在没有调用方的情况下提前选边。

## 5. 相关位置

- `app/src/main/java/com/example/reader/util/ThumbnailManager.kt`：`getBitmap()`、`exists()`、`entryRemoved`
- `docs/adr/ADR-002-video-thumbnail-decode.md`（抽帧引擎，不涉及 L1 契约）
- `docs/adr/ADR-005-video-thumbnail-warmup-and-folder-cover.md`（只约定 L2 key）
