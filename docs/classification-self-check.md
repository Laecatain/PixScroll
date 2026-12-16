# Android 分类存储手动自检（仅 Debug）

这是对[存储设计](android-classification-storage-plan.md)中候选库的合成冒烟检查，不是迁移入口。**尚未在 Android 上实测**。以下是后续获准后的操作，不需要真实手机、媒体、报告、存档或用户密码。

## 在 Android Studio 显式打开

1. 只用专用、空白、离线的模拟器和匹配源码的 `debug` 包（建议分别验证 API 26 和 34）。不要使用日常设备或覆盖已有应用；Debug 与正式版包名相同。保持媒体权限未授予，禁止恢复已有数据。宿主 [ReaderApp](../app/src/main/java/com/example/reader/ReaderApp.kt#L35-L53) 冷启动本来就会读主题偏好；自检不会请求权限、访问媒体、打开正式分类仓库或枚举旧目录。
2. 在 [MainActivity.onCreate](../app/src/main/java/com/example/reader/MainActivity.kt#L26-L30) 的 `enableEdgeToEdge()` 行设置断点，Debug 启动，选中 `MainActivity.onCreate` 栈帧。在 **Evaluate Expression** 以 Kotlin 执行一次：

   ```kotlin
   this.startActivity(android.content.Intent().setClassName(this, "com.example.reader.data.classification.ClassificationSelfCheckActivity"))
   ```

   Resume 后才会显示独立页面。若断点未命中或求值失败，检查变体、栈帧和模拟器调试状态，不要改导出策略。[Debug 清单](../app/src/debug/AndroidManifest.xml) 未导出该组件，也没有 intent-filter；普通 `adb shell am start` 不能作为可靠入口，`run-as` 调 `am` 也可能受系统限制。无需传入任何参数。
3. 确认页面停在“未运行”，再点**开始分类自检（仅合成数据）**。不点击不会执行；重复启动、旋转重建不会自动重跑。全部步骤（含清理）均通过才算完成。只记录系统 API 级别、步骤名和通过/失败，不复制数据库、异常、日志或截图中的其他信息。
4. 另起一轮点“取消”，或切到后台触发 `onStop`。线程在步骤间检查取消，不强行中断同步 SQLite 或密钥派生；若最后一步已开始，它可能正常完成。等清理后再试。退出或重建可能看不到旧结果；其他实例在上一轮结束前不能并行运行，也不会排队。

## 实际断言和失败定位

- [后台检查](../app/src/debug/java/com/example/reader/data/classification/ClassificationSelfCheck.kt) 在 `noBackupFilesDir` 下原子新建本轮专属随机子目录。用 v1 写入器生成两个合成身份、失联纠错、空人物覆盖和开放标签决定。默认 `PrototypeMigration` 走真实 `PrototypeStore.create/initialize`、关库重开校验及硬链接发布；检查 v1 字节未变，再打开候选执行 `verify` 并核对四张映射及顺序。
- 每页一个身份，核对续页及结束；成功 patch 后复核排除筛选和旧令牌失效。第二笔 patch 先删除导入行，再用非法空排除集合触发事务内参数校验失败；核对完整内容回滚、原续页仍可用。关库重开后必须保留已提交结果并拒绝前一实例的令牌。这不是断电或磁盘满测试。
- “生成并核对 v1 回滚副本”从关闭的候选库读取最新已提交的纠错，生成独立的 `synthetic.rollback.json`。用正式读取器核对后再迁移到另一新库，重开验证内容及顺序，并检查最初的 JSON 和源候选库字节均未改变。回滚副本只留在本轮清理范围内。
- 最后单独检查加密备份：用 `SecureRandom` 生成一次性口令，副本交给导出、还原操作并由其清零，原数组在 `finally` 清零。只还原到另一个新候选。重读两库验证逻辑内容，并比对备份前后关闭状态的源主库字节。**字节不变比逻辑一致更严格**，驱动仅改写文件头也可能触发失败；不能仅凭该步骤判断数据丢失。
- [页面](../app/src/debug/java/com/example/reader/data/classification/ClassificationSelfCheckActivity.kt) 仅显示固定状态和步骤，不打印异常。失败停止后续业务步骤；清理在后台 `finally` 中进行，只处理本轮目录、不跟随符号链接。清理失败、强杀进程或崩溃可能留下合成临时文件，不跨轮搜删；可丢弃专用模拟器。不能保证底层平台自身不输出诊断日志。

## Android 待验证风险

以下均为静态检查提示，并非已确认故障。若失败，在隔离模拟器上用断点定位，不要放松校验、复制正式库或切换存储。

- 确认 APK 类加载器能读取三份 SQL 资源（建表、分页和顺序校验）。[连接与校验](../app/src/debug/java/com/example/reader/data/classification/PrototypeStore.kt) 在读写打开后才禁用 WAL；平台兼容 WAL、日志模式或残留边车可能影响单文件要求。`sqlite_master` 的 SQL 集合必须精确匹配，平台额外元表或 SQL 表示差异也需排查。
- 迁移、回滚副本和备份发布依赖私有文件系统支持硬链接；不可用时应报错，不做覆盖式降级。密钥派生与 GCM 依赖平台提供者，耗时未测。
- 未验证模拟器调试器启动、系统 SQLite、取消时序、异常恢复、备份性能或大规模负载。此检查不证明生产可用，不会发布活动指针或改变正式读写路径。
