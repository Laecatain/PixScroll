# 分类逻辑备份与恢复（正式 JSON 与 Debug 原型）

正式功能面向现有 Android JSON 分类存档，入口在[视频标签实验页面](../app/src/main/java/com/example/reader/ui/classification/VideoClassificationScreen.kt)的「导出备份」「恢复备份」。实现位于 [ClassificationRepository.kt](../app/src/main/java/com/example/reader/data/classification/ClassificationRepository.kt)、[ClassificationRestore.kt](../app/src/main/java/com/example/reader/data/classification/ClassificationRestore.kt)、[ClassificationBackupFormat.kt](../app/src/main/java/com/example/reader/data/classification/ClassificationBackupFormat.kt) 和 [界面组件](../app/src/main/java/com/example/reader/ui/classification/ClassificationBackupDialogs.kt)。实验功能不依赖 SQLite；Debug 的 SQLite 原型仍只用于离线隔离演练。两者共用 v1 加密封套。正式仓库支持 v1 和 v2 内层快照，Debug SQLite 原型仅接受 v1。

## 正式功能：导出与恢复

归档包含四条分类映射及其完整媒体标识、标签、匿名人物组和纠错，不打包视频、缩略图、媒体文件、数据缓存或磁盘上的 JSON 文件本身，也不复制整个 App 私有目录。归档本身加密；恢复后的本机 JSON 存档**不加密**。标签、路径和标识仍属敏感信息，请妥善保管备份与密码。

### 升级与兼容

恢复预检会显示快照版本和可补入的手动标签数。[固定标签纠错](fixed-label-corrections-plan.md)按完整视频身份保存，排除和补标共用一行。任何一侧的内容或顺序不同均保留本机整行。在恢复流程中，只有实际恢复了补标才升级已有 v1 存档，单纯读取、取消、冲突跳过、只恢复排除或写入失败都不会升级。

**旧版无法读取 v2 存档和 v2 备份。** 预检出现升级提示时可选择「先导出当前备份」，之后须重新预检并确认。恢复旧备份不会自动降级。恢复的补标在视频匹配后可在「纠正标签」内查看、编辑和撤销本次修改。桌面报告仍为 v1。

### 导出

1. 点「导出备份」，在系统文件选择器中选择新的 `.pxbackup` 目标（建议保留自动生成的带时间戳文件名），**之后**才输入密码并再次输入确认。密码输入框使用临时页面状态和遮蔽显示，不提供显示密码，弹窗启用 `SecureOn`（禁止截屏/录制），不写入保存状态或日志；确认时生成独立 `CharArray`，正式仓库和界面在 `finally` 中清零。
2. 仓库按当前存档版本生成并严格回读逻辑快照，在应用私有缓存创建临时归档并加密；成功后在后台重新打开目标为 `rw` 文件描述符，只有同一描述符报告 `statSize == 0` 才拷贝完整密文、冲刷并 `fsync`。不通过 `w`/`wt` 打开目标，不尝试删除、重命名或截断用户文件。
3. 无法提供 `rw`、无法确定大小或大小不为 0 时失败，不写入归档。Android SAF 不能跨提供方保证独占新建、原子替换或删除授权；系统文件选择器自身的同名替换交互由系统/提供方处理，不能由本应用撤回。失败可能留下空文件或不完整密文，本应用不会尝试清理目标；请选择新文件重新导出。导出失败或取消不改变本机分类记录。临时密文在 `finally` 中删除，进程被杀或删除失败时可能残留于应用私有缓存。

### 恢复预检与确认

1. 点「恢复备份」并在系统文件选择器中选择归档，然后输入该归档的密码。恢复读取不写所选文件；校验、解密和严格解析均在后台。密码错误、格式不符、内容损坏、版本不支持、超限或短读/尾随数据均拒绝，界面只显示不含异常详情、路径和口令的通用提示。
2. 只有整个密文认证通过才解析 v1 或 v2 快照。解析成功后显示「恢复预检」：备份四张映射各自的行数（`videoCount`、`correctionCount`、`personCorrectionCount`、`decisionCount`），以及按四表行合计的「可补充」「已有且相同」「与本机不同」。预检和取消都不修改本机存档。
3. 确认后仅**补充本机缺少的行**。分类行按原 media key 判断是否缺少，其余映射按完整 `VideoIdentity`；不重新绑定视频，不按文件名推断相等性。若本机已有同一行：存储值完全一致才计入「已有且相同」；内容或身份不同计入冲突并跳过，保持本机版本，不覆盖、不自动合并。孤立纠正、显式空人物组覆盖、拒绝/改名决定及嵌套集合顺序按快照保留；已有本机行不被替换。
4. 容量异常使用现有 `ClassificationCapacityException` 提示；确认前若预览已失效、仓库不同或无新增行，`applyRestore` 返回 `false` 且不写入。通过现有同目录 `.new`、`fd.sync()` 与原子移动写入 JSON；失败保留原状态。运行中的备份操作显示没有取消按钮的进度窗口，并忽略关闭请求；界面仅在选文件、输入密码、预检阶段提供取消/关闭操作。离开页面或进程被终止仍可能取消协程。
5. 成功后界面关闭过期的导入预览、筛选、人物组纠错、待导出的指纹数据等旧状态，并提示实际补充行数。恢复会按需重新计算派生列表，但不扫描或修改媒体。

**请只从自己创建且可信的备份恢复。** 补充的纠错记录可能改变已有视频的标签显示或人物组归属；归档也不证明来源、不防旧档重放。知道密码的人可构造归档。密码不会保存，也没有找回机制；可把归档和密码视为同一份敏感数据。

## 共用 v1 加密封装

48 字节大端头：ASCII `PXCLBAK1`（8）、版本 1（4）、迭代数 600000（4）、明文长度（4）、`SecureRandom` 盐（16）和 nonce（12）。整头作为 AAD。PBKDF2WithHmacSHA256 固定 600,000 轮、256 位，盐输入为 ASCII `PixScroll/classification/backup/v1` + 单字节零 + 随机盐。AES/GCM/NoPadding，头后密文等长、末尾 16 字节认证标签。无可调算法、轮数、压缩或降级。长度与格式在派生前检查；短读、尾随、错误密码、篡改、未知版本均拒绝。认证后仍需严格校验快照版本和内容，导出时同样严格回读并有序对比；不兼容的未知字段不会因“先恢复再导出”而丢失。

每次传独立 `CharArray`，12–256 个 UTF-16 单元，不全为空白，无 NUL 或孤立代理项；不裁剪、不归一化。应使用高熵独立口令，长度检查不保证强度。调用即移交并在成功或异常时清零，同时清除 `PBEKeySpec` 及显式派生字节。无法保证 JVM、提供方内部副本、解析字符串、输入法历史或磁盘块安全擦除；Compose 密码输入仍存在内存中的不可变字符串副本，只能尽力缩短生命周期。严格快照解析会拒绝未知字段、不完整快照或无法无损回写的值，不会静默丢弃后再导出。

正式 JSON 明文限 1–33,554,432 字节（最多 32 MiB），归档总长 65–33,554,496 字节。仍受[原 v1 预算](android-classification-storage-plan.md)限制：每张映射最多 50,000 行，合计最多 500,000 个 JSON 对象，人物组每身份每类最多 64，开放候选 8、决定 128。超限直接失败，不拆包、不删纠错。全量加载、编码、回读和单包 GCM 可占用数倍堆；文件限额不是峰值内存保证，也不意味着可处理任意大候选库。

自动化兼容测试先用独立实现生成的固定 v1 归档验证正式仓库，再由正式仓库导出并交给 Debug 隔离原型验证，候选库读写用测试替身。此测试不运行 Android 页面或真实 SQLite。正式路径不接受 SQLite 文件作为备份，也不切换存储后端。

## Debug 隔离原型（不接入正式恢复）

[PrototypeBackup](../app/src/debug/java/com/example/reader/data/classification/PrototypeBackup.kt) 只用于离线、隔离演练。原型没有用户界面，不自动探测存储、不切换代次，也不改写正式 JSON。归档不打包数据库、视频、缩略图或向量。

- `PrototypeBackup().export(source, archive, password)`：`source` 为冻结、已关库、无边车的受信原型 `.candidate.db`，或只读合成 `ClassificationState`。不接收任意外部 SQLite。源库只读、定长复制，原型仅打开临时副本，校验后加载。逻辑快照不保留原库物理布局、代次、内部行号或原迁移摘要。
- `PrototypeBackup().restore(archive, target, password)`：先完整认证，再调用[严格迁移](../app/src/debug/java/com/example/reader/data/classification/PrototypeMigration.kt)。只生成全新、关闭的 `.candidate.db`；初始化后重开，核验完整性、外键、快照 SHA-256、四张映射及嵌套集合顺序。保留空覆盖、无当前分类的排除／人物覆盖／决定、拒绝及改名。恢复后的摘要对应此次解密快照，**不是**历史原档摘要。
- 参数均为同一个独占、不备份的应用私有工作目录内的规范绝对路径，归档后缀 `.pxbackup`。调用方必须提供此目录并串行冻结所有输入，禁止外部写者；纯 `File` 接口无法验证 Android 目录归属。不访问默认位置。新归档与候选均以硬链接发布，不替换已有名称；不支持硬链接则失败，不降级。返回 `Unit`，失败抛异常，不应记录异常详情、路径、口令或明文。
- 每次传独立 `CharArray`，其他长度和口令约束、清零规则同正式功能。源 SQLite 文件额外限 128 MiB（含空闲页）；归档与明文限额同上。

Debug 工作目录内按次新建私有子目录：从 SQLite 文件导出时会复制源库（明文数据库副本）并加载，v1 明文快照只在内存中编码和回读，不另写明文快照文件；恢复在内存中 `doFinal` 成功且严格解析后才写明文快照，迁移另建候选暂存。正常和异常路径由 `finally` 清理；成功目标仍是**未加密**的私有 SQLite。进程被杀、掉电或删除失败可能残留敏感临时文件；清理失败也可能在发布后报错，不能据此删除已有目标。无自动清扫、目录持久化保证或崩溃恢复协议；演练后由调用方核查并清理自己独占的目录。

[PrototypeBackupTest](../app/src/testDebug/java/com/example/reader/data/classification/PrototypeBackupTest.kt) 与[正式兼容性测试](../app/src/testDebug/java/com/example/reader/data/classification/BackupCompatibilityTest.kt) 使用合成数据、JVM JCA、真实 v1 读写和临时文件。Debug 原型测试替换候选加载、初始化与重开，不执行 Android SQLite。自动化覆盖随机性、错误口令与清零、篡改、截断、容量、经认证的扩展、错误顺序、同名保护、清理，以及正式 JSON 与加密归档的兼容。PBKDF2WithHmacSHA256 依赖 API 26+，每次加解密各执行一次高成本派生；Android 提供者兼容性、ContentResolver/SAF 行为、最低版本文件系统、性能、空间和真机恢复仍需另验。JVM 不模拟真实 DocumentsProvider 的 `rw`、`statSize`、同步、截断或失败清理语义。
