# PixScroll 视频分类实验

这是一个不修改 Android 主流程的桌面端规则分类原型。它读取 PixScroll 风格的视频清单，按文件名、路径、尺寸和大小生成可解释的多维标签 JSON。

## 输入

支持 JSON 数组，或包含 `videos` 数组的对象。每条记录可包含：

- `mediaKey` / `uri`
- `name`
- `path` 或 `folderPath`
- `size`
- `dateModified`
- `width` / `height`

## 运行

```powershell
python -B tools/classify_video_manifest.py tools/sample_video_manifest.json classification-local.json
python -B tools/preview_video_classification_import.py tools/sample_video_manifest.json classification-local.json
python -B -m tools.test_classify_video_manifest
python -B -m tools.test_preview_video_classification_import
```

输出包含 `schemaVersion`、`classifierVersion` 和 `results`。每个标签带有 `id`、维度、置信度、来源和命中证据，便于后续导入手机和替换为桌面模型结果。

输出文件必须是新文件，工具不会覆盖已有清单或报告。单个 JSON 文件限 32 MiB，视频或结果数组不超过 5 万条，解析时最多接受 50 万个 JSON 对象；较大的库请分批运行。预检仅校验匹配，不校验标签语义。当前原型只做规则分类，不读取视频、不依赖模型。`confidence` 是启发式规则分数，不是实测准确率；内容形态未命中或同时命中多项时标为 `REVIEW`。

## 导入预检（只读，尚未接入 Android）

使用最新清单和桌面结果做匹配预检。`path`（或 PixScroll 的 `folderPath`）须为以 `/` 开头的 Android 完整文件路径，末段须与 `name` 完全一致，不接受目录、点路径段或互相矛盾的路径字段。`size` 是字节数，`dateModified` 两边使用同一时间口径和单位；匹配需要两者均为正整数。`mediaKey` 和 `uri` 是同一标识的别名，若同时提供须一致。唯一媒体键命中后仍校验路径、大小和时间；媒体键未命中时，仅接受三项同时匹配且候选唯一的结果。不会仅凭文件名匹配。报告会区分未找到、歧义、记录过期或无法验证，以及多条结果指向同一媒体。重命名或移动不尝试自动恢复；相同路径、大小、时间的文件替换也无法可靠识别。本地预检通过不代表已经写入手机。

清单和结果可能含私人文件名及路径；用真实清单时把输出放在仓库外，不要提交或共享。
