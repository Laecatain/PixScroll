# 分类逻辑备份与恢复（仅 Debug）

[PrototypeBackup](../app/src/debug/java/com/example/reader/data/classification/PrototypeBackup.kt) 只用于离线、隔离演练。没有正式 UI、自动探测、导出分享、代次切换、覆盖恢复或媒体访问。归档只含 v1 分类逻辑数据（含敏感的媒体标识、路径、标签、组和纠错），不打包数据库、视频、缩略图或向量。知道密码即可读取和重新生成归档；不防旧档重放，不证明来源。

## 调用合同

- `PrototypeBackup().export(source, archive, password)`：`source` 为冻结、已关库、无边车的受信原型 `.candidate.db`，或只读合成 `ClassificationState`。不接收任意外部 SQLite。源库只读、定长复制，原型仅打开临时副本，校验后加载。逻辑快照不保留原库物理布局、代次、内部行号或原迁移摘要。
- `PrototypeBackup().restore(archive, target, password)`：先完整认证，再调用[严格迁移](../app/src/debug/java/com/example/reader/data/classification/PrototypeMigration.kt)。只生成全新、关闭的 `.candidate.db`；初始化后重开，核验完整性、外键、快照 SHA-256、四张映射及嵌套集合顺序。保留空覆盖、无当前分类的排除／人物覆盖／决定、拒绝及改名。恢复后的摘要对应此次解密快照，**不是**历史原档摘要。
- 参数均为同一个独占、不备份的应用私有工作目录内的规范绝对路径，归档后缀 `.pxbackup`。调用方必须提供此目录并串行冻结所有输入，禁止外部写者；纯 `File` 接口无法验证 Android 目录归属。不访问默认位置。新归档与候选均以硬链接发布，不替换已有名称；不支持硬链接则失败，不降级。返回 `Unit`，失败抛异常，不应记录异常详情、路径、口令或明文。
- 每次传独立 `CharArray`，12–256 个 UTF-16 单元，不全为空白，无 NUL 或孤立代理项；不裁剪、不归一化。应使用高熵独立口令，长度检查不保证强度。调用即移交，成功或异常都清零；同时清除 `PBEKeySpec` 及显式派生字节。无法保证 JVM、提供者内部副本、解析字符串或磁盘块安全擦除。不要用真实口令常量，不做口令恢复。

## v1 封装及预算

48 字节大端头：ASCII `PXCLBAK1`（8）、版本 1（4）、迭代数 600000（4）、明文长度（4）、`SecureRandom` 盐（16）和 nonce（12）。整头作为 AAD。PBKDF2WithHmacSHA256 固定 600,000 轮、256 位，盐输入为 ASCII `PixScroll/classification/backup/v1` + 单字节零 + 随机盐。AES/GCM/NoPadding，头后密文等长、末尾 16 字节认证标签。无可调算法、轮数、压缩或降级。长度与格式在派生前检查；短读、尾随、错误密码、篡改、未知版本均拒绝。认证通过也要过严格 v1，导出时同样严格回读并有序对比。

源 SQLite 文件额外限 128 MiB（含空闲页）；v1 UTF-8 明文限 1–33,554,432 字节（最多 32 MiB）；归档总长 65–33,554,496 字节。仍受[原 v1 预算](android-classification-storage-plan.md)限制：每张映射最多 50,000 行，合计最多 500,000 个 JSON 对象，人物组每身份每类最多 64，开放候选 8、决定 128。超限直接失败，不拆包、不删纠错。全量加载、编码、回读和单包 GCM 可占用数倍堆；文件限额不是峰值内存保证，也不意味着可处理任意大候选库。

## 明文与失败边界

工作目录内按次新建私有子目录：导出时可能有明文候选副本及 v1 快照，恢复在内存中 `doFinal` 成功后才写明文快照，迁移另建候选暂存。正常和异常路径由 `finally` 清理；成功目标仍是**未加密**的私有 SQLite。进程被杀、掉电或删除失败可能残留敏感临时文件；清理失败也可能在发布后报错，不能据此删除已有目标。无自动清扫、目录持久化保证或崩溃恢复协议；演练后由调用方核查并清理自己独占的目录。

[PrototypeBackupTest](../app/src/testDebug/java/com/example/reader/data/classification/PrototypeBackupTest.kt) 使用合成数据、JVM JCA、真实 v1 读写和临时文件，替换候选加载、初始化与重开，不执行 Android SQLite。涵盖随机性、错误口令与清零、篡改、截断、容量、经认证的未知扩展、错误顺序、同名保护及清理。PBKDF2WithHmacSHA256 依赖 API 26+，每次加解密各执行一次高成本派生，限后台线程；Android 提供者兼容性、最低版本文件系统、性能、空间和真机恢复均需另验。
