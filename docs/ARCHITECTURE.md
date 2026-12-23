# 龙猫翻译 · 架构说明

## 组件关系

```
MainActivity（首页：模型包导入 / 模式与参数 / 启动）
   │  CaptureConsentActivity（透明 Activity：申请 MediaProjection 授权）
   │  Intent(ACTION_START, resultCode, resultData)
   ▼
FloatingService（前台服务，foregroundServiceType=mediaProjection）
   ├─ ScreenCapturer        VirtualDisplay + ImageReader 持续镜像；旋转时复用 VD（先换 Surface 再 resize）
   ├─ OverlayController     悬浮球 / 原位译文层 TranslationOverlayView / 悬浮卡片 FloatingCardView
   │                        / 长按菜单 FloatingMenuView / 区域选择 RegionPickerOverlay / 自绘轻提示 showHint
   │                        原位层：TYPE_APPLICATION_OVERLAY + FLAG_NOT_TOUCHABLE + alpha=0.8（触摸穿透、无需无障碍）；
   │                        TranslationOverlayView 以干净帧做逐像素亮度预补偿，成屏颜色仍为目标不透明色
   ├─ 手动：onBallTap → triggerTranslation(auto=false)
   ├─ 自动：autoLoop（有帧 120ms / 静止退避 260ms 轮询 ImageReader；探针亮度对比 + 动态锚点 + 停稳判定；暂停态球体显示琥珀色暂停标）
   ├─ 流水线/自动循环/预热门运行在独立后台线程池（3 线程，THREAD_PRIORITY_BACKGROUND）
   ├─ VoxEngine：worker 空闲 2.5 分钟自动回收（30 秒扫描，in-flight 保护）；≤8GB 内存单 worker
   └─ runPipeline（bgDispatcher）
        1. markOverlaysHidden + hideForCapture → grabCleanFrame（按帧时间戳挑隐藏后新帧，缓存兜底）
        2. OcrEngine.init（懒加载）→ ScreenPipeline.recognize
             ScreenPipeline：ROI 裁剪 → RGB → libppocr_jni
               ├─ 游戏：按像素预算缩放（快速 1.05M / 均衡 2.4M / 精细 3.5M 像素；避免细长手机屏被长边限制过度缩小）→ 文本清洗（去行首尾装饰符与零宽字符）→ 行过滤（conf≥0.52、源字符占比 <40% 判噪、中日韩短句保留、仅常见 HUD 缩写剔除、单字形/URL 残片/顶部约 4.5% 状态栏噪声剔除）→ 注音过滤 → 低置信度横排行裁剪放大重识别（行高约 40px，最多 8 行且额外耗时 ≤650ms，仅候选明显更优时替换）→ 断列合并
               │        → 竖排为主页面（≥4 个竖排行且占比 ≥50%）自动转原生分块 + 整页补漏 OCR（避免缩小后漏小字）
               │        → 竖排文字列按列距/重叠/对齐合并为块（右→左排序）；横排文字按评分合并段落（水平重叠 ≥30%、字高比 ≤1.65、行距在阈值内；得分 = 重叠度×1.5 + 对齐×1.0 + 字高相似×0.6 - 行距惩罚 + 未结句 +0.45 + 段落众数行距加分）
               └─ 漫画：不缩小（≤800 放大 1.5×；裁剪宽度 ≤1440 的窄屏/手机在分块 OCR 前把每块 1.5× 放大；整页补漏 OCR 在窄屏用原生分辨率、≤3.8M 像素，其余 2.6M 像素）→ 分块 OCR（1280×1150，约 25% 重叠，起点均匀分布；3200×2000 约 6 块）
                        → 分块重复框合并（文本更长者胜出 + 外接框并集）
                        → 分块结果先去重合并；再用整页缩放（最长边 1920）OCR 选择性补漏：
                          只添加与现有行重叠 <35% 的未覆盖行；或同位置用含汉字的读法替换纯假名误读（如「承知！！」替代「しょうち」），
                          避免重复框并集撑大注音框；同时缓存给横向长行回并使用
                        → 横向长行回并：同一视觉行且横向重叠的碎片簇，用整页缩放 OCR 的完整行替换（无则裁剪并集框单行重识别 / 取最佳片段）
                        → 高窄列旋转 90° 重识别（conf<0.92 或重复噪声）；异常宽纯假名竖列（宽度 > 中位列宽 1.5×）额外按原方向裁左侧主文字列重识别，优先含汉字候选
                        → 注音过滤（紧邻含汉字基字框且高度 <0.62×；被剔除的注音框保留用于扩展覆盖范围）
                        → 断列合并（中心对齐 + 宽度相近 + 垂直间隙 ≤0.4×列高）
                        → 行过滤（同游戏）+ 去重（同一位置子串行保留更长/更高置信度，折叠大小写与日文小假名）
                        → 几何分组（不再使用气泡轮廓检测）：竖排与横排分开；竖排列按间距/垂直重叠/边缘对齐合并成竖排块（右→左）；
                          贴在某竖排块顶部且与列框重叠的短横排行并入该块；其余横排按评分合并成段；
                          注音框按邻近关系并入对应文字块的外接框（卡片一并遮住注音）
                        → 阅读顺序（行内右→左，行间上→下）
        3. 若 源语言 == 目标语言（映射为 Vox 代码后相等）→ 跳过翻译与覆盖，清空旧译文并重置基线
        4. VoxEngine.translateText（worker 池，源→目标语言对缓存，片段级 256 条 LRU 译文缓存，键含缓存代际；
           模型文件指纹 路径|大小|修改时间 变化时清空缓存并递增代际；长文按句末标点优先切 ≤120 字，避开引号/括号内部，小数/缩写不拆开，退化时按逗号/空白再退化；
           服务启动时 OCR init 后按上次检测到的源语言预热对应 worker）
        5. 译文质量校验（TranslationValidator：空/回声/错语言/退化重复拒绝，跳过无效单元不覆盖原文）
        6. 翻译前门控（自动模式）：无文字帧记忆（16×16 稀疏帧指纹相同则跳过 OCR）→ 打字机门控（未结句时挂起清空译文，
           300ms 后强制重读；句末标点/连续两次文本一致/等待 2 秒放行）→ 交付层去重（帧指纹+配置+译文单元签名相同复用旧译文）
        7. 原位覆盖前置：为全部待译单元生成骨架占位块（Pending）→ TranslationRenderer.prepare（OverlayLayout 几何避让 + 自适应配色/气泡重建/深墨回退 + 横排/竖排 + 亮度预补偿；TranslationOverlayView 仅显示位图并按 520ms 交替骨架亮/暗位图）
           → OverlayController.showInPlacePrepared / showCard（渐进渲染节流：首/尾单元必渲染，中间每 ~140ms 一次；每次构建 [Translated/Pending/null] 列表，按 panelKey 复用已渲染 Panel）
```

## 自动模式无闪烁变化检测

1. 原位译文层的底板在自动模式下用 `PorterDuff.CLEAR` 打稀疏 1px 透明针孔（起始间距 16px，自适应稀疏，最多 1200 个），
   卡片模式在整个卡片背景打针孔。由于悬浮窗不是 `FLAG_SECURE`，MediaProjection 镜像里孔位处就是
   下方真实应用像素；稀疏 1px 孔避免在底板上露出原文虚线残影。
2. `ProbePlanner.build` 生成探针集合：ROI 均匀网格（约 1.8 万点，跳过译文覆盖矩形）+ 针孔点（追加在尾部）。
3. 自动循环有帧时每 120ms、连续 3 次无新帧后退避到 260ms 取最新 `Image`，直接读 RGBA 缓冲采样探针亮度（不转 Bitmap）；息屏（ACTION_SCREEN_OFF）自动暂停、亮屏恢复。
   - 帧间比较：与上一帧相比变化探针 ≥ max(10, 0.3%) 记录变化；**针孔点单独用低阈值**（≥ max(3, 3%)）判定，
     即使译文面板盖住对话框/台词区域，也能感知面板下方页面切换（网格点跳过译文覆盖区，单靠网格可能漏检）。
   - 动态锚点累积：慢速滚动/渐变每帧差异小时，与独立锚点帧比较并累计；一旦判定变化就把锚点刷新到当前帧，
     避免静态新画面永远被当成“仍在变化”而无法停稳。锚点不是 OCR 基线（基线只在触发翻译/确立基线时更新）。
   - 停稳（默认 550ms，可被持续 4.5s 的动画兜底）后与「基线」比较：网格差异 ≥ max(8, 0.35%) 或针孔差异 ≥ max(3, 2.5%) 才触发翻译。
4. 触发时保存当前探针采样值（`autoTriggerVals`）。翻译完成后先隐藏译文抓干净帧做 OCR；
   - 若 OCR 文本与上次一致且已有译文 → 直接恢复旧译文，不重复翻译；
   - 否则重新翻译并渲染；随后用**触发时**的采样值作为新基线（慢 OCR 完成期间画面若已切走，不会被误当已处理），
     待译文面板几何变化重建探针后，再以当前画面重新确立基线。
5. 任何几何变化（译文块/卡片位置、ROI、屏幕旋转、菜单切换）都会使探针 key 变化 → 重建探针、清除动态锚点，
   并按 `pendingBaseline` 决定是「以当前画面为基线」还是「从头触发一次」。
6. 其余自动模式门控：
   - **无文字帧记忆**：整帧 OCR 为空时记录 16×16 稀疏帧指纹，同帧再次触发时跳过 OCR（省去重复识别）；
   - **打字机门控**：未结句文本先挂起（清空旧译文），300ms 后强制重读不依赖探针变化；与上次 OCR 文本一致、
     命中句末标点（。！？.!?…‥♪，忽略尾随引号括号）或等待 ≥2 秒即放行，避免翻译半截台词；
   - **交付层去重**：模式/显示/字号/最小字号/帧指纹/语言对/译文单元签名一致的渲染签名不重复渲染，直接恢复现有译文。

## 自家悬浮窗的排除

- 不使用 `FLAG_SECURE`（HyperOS/MIUI 等会拒绝整屏录制）。
- 抓干净帧前把悬浮球与译文/卡片设为 `View.INVISIBLE`，记下 `System.nanoTime()`；
  `grabCleanFrame` 等 90ms 后优先取 `Image.timestamp >= 隐藏时刻` 的新帧；
  旧帧仅作兜底且不写入干净帧缓存；没有新帧（如 Android 14 单应用录制且画面静止）时使用上一张干净帧副本。
- 不透明与触摸穿透（无需无障碍）：原位层窗口使用 `FLAG_NOT_TOUCHABLE` + `alpha=0.8`。
  Android 12+ 只拦截遮挡不透明度 >0.8 的穿透窗口，因此 0.8 可天然穿透；Android 16 也只对 >0.8 做 clamp。
  为消除 0.8 透明带来的原文残影，`TranslationOverlayView` 把每个译文块先按目标色渲染成位图，
  再按干净帧 F 做 `输出 = (目标色 - 0.2F) / 0.8` 的逐像素预补偿（目标色通道限制在 [51,204] 可精确反解），
  成屏 `0.8×输出 + 0.2×实时画面` 在静态画面下等于目标色；背景变化后自动模式停稳会重新贴合。

## 设置项（SharedPreferences `longmao_prefs`）

| 键 | 说明 | 默认 |
|---|---|---|
| work_mode | game / manga | game |
| display_style | overlay（原位覆盖）/ card（悬浮卡片） | overlay |
| trigger_mode | manual / auto | manual |
| source_lang | auto 或语言代码 | auto |
| target_lang | 语言代码 | zh-CN |
| ocr_quality | fast(1280, 1.05M px) / balanced(1920, 2.4M px) / sharp(2304, 3.5M px) | balanced |
| font_size | auto/small(11)/medium(13)/large(16) | auto |
| min_text_sp | 原位译文最小字号（6–16，首页可选 8/10/12/14） | 8 |
| show_original | 显示原文 | false |
| auto_settle_ms | 自动模式停稳时长 | 550 |
| region_* | 归一化识别区域 | 全屏 |
| ball_x/ball_y、card_x/card_y | 悬浮球 / 卡片位置 | 自动 |

## 模型包导入取消

`ModelPackImporter.import(context, uri, cancelFlag, onProgress)`：在读取首页清单后、每 1 MB 拷贝块、提交重命名前检查 `AtomicBoolean cancelFlag`，触发时抛 `ImportCancelledException` 并删除所有 `.packpart` 临时文件（已存在的旧模型不受影响）；MainActivity 在导入中把按钮切为「取消导入」，取消后静默回到正常状态并提示。

## 译文显示（自适应贴合 + 气泡重建 + 深墨回退）

参考 PlayTranslate 的展现思路重写（仅复刻思路，不拷贝其 GPLv3 代码）。纯逻辑抽到可 JVM 单测的 `ColorAdapt` / `OverlayLayout` / `OverlayText`，位图与文本排版在 `TranslationRenderer`：

- **几何**：`OverlayLayout.resolve` 以阅读顺序为每块求可放置区域（Slot）：只能向空白扩展，水平方向避让同一竖向带的其他原文块与已放置面板，竖直方向避让同一水平带的障碍；已放置块先占住自己的整条可放置区间，后续块不会与其重叠（即使前一块译文多行变高）。对齐由 `inferAlign` 按原文多行左/中/右分布推断，竖排/单行居中。
- **自适应配色**：`ColorAdapt.palette` 把原文外圈采样底色映射到安全色域 [51,204]（亮底浅板深字 / 暗底深板浅字，选更接近原亮度的极性），保证文字对比度 ≥ 4.5 并生成 1px 对比描边；同时从原文行框采样最偏离底色的墨色像素（`sampleInk`），由 `inkTextOr` 保留原有色相并继续满足对比度 ≥ 4.5，采样不足则回退中性深/浅字；背景采样亮度标准差 > 32 或无帧时回退深墨卡片 `#333848/#C4C8CC`。
- **漫画气泡**：以气泡主色（`sampleBubbleTheme`）做色键：只保留通过笔画邻域/中心播种的**连通域**且接近主色的纸面像素（避免气泡外同色页面被涂进面板），toneMap 进安全色；OCR 行框内高对比笔画膨胀一圈后，用周围纸面像素做邻域扩散填补（保留渐变/色调，最多 16 轮，扩散不到再回退主色）；其余（描边/尾巴/插画）保持透明透出原画；文字排在 `computeBubbleSafeArea` 最大内接矩形内。
- **排版**：游戏与其他情况横排——字号上限先被 `OverlayText.unbreakableRuns`（BreakIterator）的最长不可断串宽度约束，再在 [minTextSp, 24sp] 二分并尝试 0.8/0.65 倍减少行数；多行时 `OverlayText.wrapBalanced` 按禁则（行首禁标点/小假名、行尾禁开括号）粘合 token 后二分最小行宽做均衡折行，避免末行孤字；文字启用次像素渲染、禁用连字符断词；漫画竖排来源 + CJK 译文（≥40% 字母为 CJK）竖排堆叠，复用 `MangaTextLayout`（禁则簇、旋转串、均衡分列、0.25sp 二分）。`showOriginal` 时横排卡片顶部显示一行截断原文。
- **过程反馈**：流水线在翻译前先为全部单元渲染骨架占位（同底色 + 3 条骨架条，竖排来源画竖条），译文逐块返回后按 `RenderItem.Translated` 原位替换；校验跳过/失败的单元置 null 移除占位；`TranslationOverlayView` 用两张同底色位图（骨架条暗态由 `buildAltBitmap` 生成）交替做明暗呼吸，不透明底不露原文。异常中断时 `OverlayController.hasSkeletonPanels` 检测残留占位并直接清层。
- **预补偿**：所有绘制色（底/字/描边/边框）均在 [51,204]，按干净帧 F 做 `输出 = (目标色 - 0.2F) / 0.8`；抗锯齿外缘（alpha<128）保持透明形成圆角，内缘按面板底色预混为不透明后补偿。
- **复用**：`panelKey` 由类型/模式/显示配置/最小字号/帧对象身份/文本/几何/槽位哈希得到，同一帧流水线内占位→译文只重绘变化块。

## 稳定性与资源管理

- 前台服务沿用 `foregroundServiceType=mediaProjection`，通知栏 3 个动作：翻译一次/暂停自动、切换原位/卡片、停止；通知文案统一为“触发方式 · 模式 · 显示方式（· 预热中…）”。
- `onTrimMemory(≥RUNNING_LOW)` 在后台线程执行：释放 `ScreenCapturer` 干净帧缓存（约 25 MB）并回收空闲 Vox 翻译 worker。
- VoxEngine：stdout 由独立读取线程写入阻塞队列，单行翻译带响应超时（首次含模型加载 90s、后续 30s）；超时/进程退出会销毁并重建 worker；非「too long」错误自动重试一次；worker 空闲 2.5 分钟回收。
- 抓帧后通过面板底色采样点检测帧中是否仍含自家译文（隐藏尚未合成），若是则重试抓干净帧，必要时回退最近干净帧缓存，避免把译文当原文识别。
- 流水线、自动循环、渲染准备均捕获异常与 `OutOfMemoryError` 并降级提示/释放缓存，不让自动循环或服务静默退出。
- 首页「运行环境与加速」弹窗展示检测到的核心数/大核数/翻译线程、OCR 线程、内存档位与后端策略。
- 首页「运行保障」卡片实时检查：悬浮窗权限（`Settings.canDrawOverlays`）、通知权限（API 33+ `POST_NOTIFICATIONS`）、电池策略（`PowerManager.isIgnoringBatteryOptimizations` / `ActivityManager.isBackgroundRestricted` / `isPowerSaveMode`），提供一键跳转：
  - 电池：`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`（失败回退 `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS` / 应用详情），应用详情内引导 OEM 自启动/后台运行；
  - 通知：请求权限或打开 `ACTION_APP_NOTIFICATION_SETTINGS`；悬浮窗：`ACTION_MANAGE_OVERLAY_PERMISSION`。
  - 开始悬浮翻译前若电池策略受限且用户未选过「直接开始」（`power_guide_ack`），弹窗引导设为无限制；恢复无限制后自动重置该标记；顶部主卡片副标题也会提示受限状态。

## 诊断与异常退出检测

- `AppLog.installCrashHandler`：未捕获异常额外写入 `files/crash_last.txt`（含时间戳、线程名、异常类型/消息与完整堆栈）并追加到 `app.log`。
- `FloatingService` 启动时写 `files/run.marker`，正常 `onDestroy` 删除；进程被强杀/回收时残留。
- `MainActivity.onResume` 调用 `checkAbnormalTermination()`：
  - 存在 `crash_last.txt` → 弹窗展示异常摘要，可一键导出诊断；清除标记；
  - 服务未运行但存在 `run.marker` → 提示「上次悬浮翻译未正常结束（进程可能被系统清理）」，引导查看电池策略并清除标记。
- 首页设置卡片「诊断与日志」行：`Diagnostics.exportReport()` 生成 `Android/data/com.longmaotrans.app/files/diagnostics/longmao-diagnostics-<时间>.txt`，
  内容含版本、设备/SoC/屏幕、CPU 核心/大核/频率/翻译线程、内存与 JVM 堆、服务与标记状态、当前设置、模型就绪状态与路径、最近异常、`app.log` 最近 200 行与 `voxnexus.log` 最近 60 行；弹窗支持一键复制全部诊断内容到剪贴板（不含截图；日志可能含少量识别/翻译文本片段）。
- 首页「运行环境与加速」弹窗也同步展示 CPU/线程/内存档位与后端策略。
