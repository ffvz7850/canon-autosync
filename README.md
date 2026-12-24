# 佳能备份 Canon-Backup

手机直连佳能相机 Wi-Fi，通过**佳能官方 CCAPI 协议**实现拍照后秒级自动备份（JPG / RAW(CR3) / 视频）到手机相册。

## 功能特性

- **自动发现 + 自动连接**：打开 App 自动查找同一 Wi-Fi 下的佳能相机（① 上次地址直接探活 → ② 官方 UPnP/SSDP M-SEARCH → ③ 同网段 /24 并发扫描兜底），找到即自动连接，无需手动输入 IP；也支持「自动查找」按钮与多台相机点选
- **备份出错自愈**：写入相册失败自动清理 MediaStore 占位记录（不再留下 0 字节幽灵文件挡住重试）；残留临时文件 416/超长自动丢弃重下；传输中断按已落盘偏移续传；本地已有同名非空文件直接记为完成
- **事件驱动自动备份**：采用官方事件接口（`event/polling` 轮询 + `event/monitoring` 事件流），按下快门后新文件**秒级**自动下载到手机
- **全新下载机制（不留半个文件）**：每次都是「从头下到完整」的独立下载——≤12MB 的小文件整份放内存、大文件（RAW/视频）流式写应用私有临时文件（用完即删）；字节数必须等于 `Content-Length` 才写入相册；Android 10+ 写入时用 `IS_PENDING` 占位（其他 App 看不到半成品），写完才转正，失败即删除占位记录
- **相机繁忙自适应**：相机 HTTP 服务忙（502/503/504/429）时指数退避重试，自动降并发，恢复后继续
- **后台持续备份**：前台服务 + WakeLock + 悬浮窗保活，退到后台/锁屏仍继续备份
- **HTTP / HTTPS 双协议**：连接设置可选 HTTP（默认 8080）或 HTTPS（常见 443，自动信任相机自签名证书、忽略 CN 与 IP 不一致）；事件轮询/事件流/下载/缩略图/诊断全部支持 TLS
- **多格式支持**：JPG / HEIF / CR3 / CR2 / MP4 / MOV，RAW 保留原名存入「下载/CanonBackup」
- **图库浏览（三列缩略图）**：按拍摄日期分组（今天/昨天/YYYY-MM-DD），同名的 JPG 与 RAW(CR3) 合并为一张卡片，缩略图下方显示文件名，左上角小字角标 `JPG` / `RAW` / `JPG+RAW` / `视频`；顶部为紧凑纯文字布局（搜索收起为标题右侧图标；筛选「全部/照片/视频/RAW」为下划线文字页签；排序合并为一个按钮点开菜单选择 时间/名称/大小，同项再点翻转方向；操作均为纯文字链接）；时间排序按组整体升/降序（降序 今天 → 昨天 → 更早；升序 更早 → 昨天 → 今天），大小可降序/升序，待处理组（不完整/已删除/未备份）置顶。缩略图在同一任务里先取 `?kind=info` 的 `rotate` 再取相机 `?kind=thumbnail`（160×120 内嵌小图，几 KB），竖图按 `rotate` 顺时针摆正后只回调一次最终图（首屏即正向、无二次替换；rotate=0 且 JPEG 时原样缓存不转码）；相机忙自动重试，缩略图加载失败会在 0.8s/2s 自动重试最多 2 次（不再永久卡占位）；设置里可选开「高清缩略图」后台再补 `?kind=display`（短边 1080）清晰图；滚动懒加载；已备份/已选不再压暗图片（避免浅色底上发白）；卡片右上角勾选/绿勾，已删除/不完整/部分已备份有文字标识，左下角眼睛可预览 JPG
- **本地备份审查（已备份 / 已删除 / 不完整）**：连接、刷新、回到前台时一次读回 `CanonBackup` 目录全部文件核对——本地已删除的标「已删除」、大小与备份记录不符的标「不完整」（都会解除已备份并可重新勾选下载）；「已删除」不会被自动备份重新下回来；重下坏文件前自动清理坏副本，避免相册出现 `(1)` 重复
- **网络诊断**：一键检查 Wi-Fi 网段 / TCP 端口 / HTTP 接口，日志一键复制

## 技术架构

- **WebView 壳 + 原生网络桥**：UI 为 `assets/www/index.html`（H5），网络请求全部走 Java 原生层（`CameraBridge` 注入），彻底规避浏览器 CORS 限制
- **官方协议对齐**：事件端点由相机 `topurlfordev` 自报决定（不做 HTTP 探测），事件帧按官方 `OrgFormatDataSet`（binary-unit）解析，事件循环对齐官方 `EventThread`

## 官方 CCAPI 实现说明（对齐 1.4.0f Sample）

| 模块 | 官方实现 | 本项目对应 |
|---|---|---|
| 端点发现 | `/ccapi` 或 `topurlfordev` 自报 → `setAPIDataList` | `resolveApiSupport()`：先 `GET /ccapi`（AVF 机型 404 自动改 `GET /ccapi/ver100/topurlfordev`），解析支持 `/contents` 的最高版本存入 `S.apiPrefix`，并按版本自报确定事件端点/轮询参数；camUrl 不再硬编码 ver140；兼容 v100 的 `url` 字段（绝对地址转 path） |
| 事件轮询 | `EventThread` POLLING_LONG（v110+ 用 `timeout=long`；v100 用 `continue=on`） | `eventWatch()`，60s 双超时 + `Accept-Encoding:""`；503 Already started 自动发 DELETE 清理；备份/扫描进行中暂停长轮询；接受 v110+ `?timeout=long→short→immediately→无参` 降级链 |
| 事件流 | `HttpCommunication.getChunkResponse/readChunk` | `monitorWatch()`：原生 Socket（https 为 SSLSocket）+ chunked 分块 + 逐帧回调；Host 带非默认端口、`Accept-Encoding: identity`、忽略 chunk extension |
| 帧解析 | `OrgFormatDataSet`（FF00+type+size+FFFF，Big-Endian） | 1:1 移植 |
| 停止监听 | `stopThread` → DELETE event/polling 或 monitoring | `stopEvent()` |
| 列表分页 | `?kind=list&page=N` / `?kind=number` | `listDir()` 满 100 条自动分页 |
| 缩略图 | `?kind=thumbnail`（160x120）/ `?kind=display`（短边 1080）/ `?kind=info`（rotate） | `thumbGet()`：同任务取 rotate+thumbnail → 摆正后缓存只回调一次（4 线程 + keep-alive + 忙重试 1 次）；已取消「高清缩略图」后台补 display；仅 400/404/406/415（格式不支持）才用一次 display 兜底，503/超时不压大请求；磁盘缓存（thumbs3）+ 懒加载 + 失败自动重试 |

## 构建

- JDK 17 · Android SDK 34（compileSdk/targetSdk）· Gradle 8.7
- 最低支持 Android 10（minSdk 29）

```bash
gradle assembleDebug
```

## 使用方法

1. 相机开机并保持 CCAPI 界面（屏幕显示 `http://IP:8080/ccapi`）
2. 手机连相机 Wi-Fi（相机热点或同一路由器）
3. 打开 App 会自动查找相机并连接（IP 可留空）；也可点「自动查找」，或手动填入相机屏幕显示的 IP、端口与协议（默认 HTTP 8080；相机启用 HTTPS 时选 HTTPS，端口常见 443），点「连接相机」
4. 开启「拍照后自动备份」：按下快门，照片自动存入相册「CanonBackup」相簿
5. 图库里点缩略图卡片即勾选（JPG+RAW 卡片会同时选中未备份的两个文件；「照片」/「RAW」页签下只选对应格式），再点取消；点左下角眼睛图标可预览 JPG
6. 在系统相册里删除备份过的照片后回到 App（或点「刷新」），卡片会标为「已删除」；想重新备份就勾选它再点「备份选中」

## 权限说明

| 权限 | 用途 |
|---|---|
| 网络 | 直连相机 CCAPI |
| 照片/视频 | 写入系统相册 CanonBackup 相簿 |
| 所有文件访问（可选） | RAW(CR3) 防重与目录级检测，建议开启 |
| Wi-Fi 组播（CHANGE_WIFI_MULTICAST_STATE） | SSDP M-SEARCH 收发，用于自动发现相机 |
| 通知/前台服务/悬浮窗/电池白名单 | 后台持续备份保活 |

## 版本

v1.9.1（versionCode 114）

- 日志统一转义（相机错误文本/文件名/SSDP 设备名不再按 HTML 解析，防标签注入）；诊断输出改为原始文本由 log 统一转义。
- 备份去重与断点落盘：队列残留里已备份的文件不再重复下载；每完成/失败一个文件就把「未完成」增量写回 localStorage，App 被杀/任务被强制取代后不会重下已成功文件；Java 下载响应头拿到 Content-Length 后若本地已有同大小完整备份直接跳过（防相册出现「名字 (1)」副本）。
- 下载完整性：响应缺 Content-Length 时用官方 ?kind=info 的 filesize 二次校验；localFileSize 多个同名副本取最大。
- 增量核对：kind=number 遇到相机忙/断网/5xx 只跳过本轮，不再永久降级成每轮全列目录；全量扫描重建分页缓存，目录计数变化时清该目录分页缓存（≥100 条目录新增页可被发现）。
- 换卡/换相机连接后先清空上一张卡清单与视图，避免扫描失败时残留旧卡片误下载。
- 发现/事件健壮性：网段扫描结果拼 JSON 前加锁快照（防 latch 超时后并发修改）；event/polling 连接超时 60s→8s、event/monitoring Socket connect 加 8s 超时（TLS 改为带超时 Socket 上叠加）；stopEvent 只清自己的连接引用。
- 后台心跳与事件通道互斥：事件通道最近 90s 有响应时后台不再每 2s 叠加目录扫描。
- 引号转义覆盖控制字符与 U+2028/2029；异步回调 evaluateJavascript 全部兜异常。

v1.9.0（versionCode 113）

- 全量梳理（见 docs/AUDIT-v1.9.0.md）：逐项核对历史功能仍在位；修复重连时旧事件轮询未先停、备份中刷新/重连插队、换卡残留旧清单缓存、缩略图缓存文件失效不重取、备份结束对账被 scanning 挡掉、connect 可重入等 6 处逻辑冲突。
- 清理死代码：H5 删除旧同步/异步桥回退、旧详细列表视图、旧结果弹窗、未用设置/字段与 CSS（163.7KB→143.4KB）；Java 删除 H5 不再调用的旧桥方法（requestText/requestTextRange/requestTextFast/pollEvents/downloadChunk/finalizeDownload/hasLocalFile/download+downloadImpl/asyncDownload/asyncPoll/statusBarHeightPx）与死私有方法（evtLog/purgeEmptyLocal），2337→1956 行；APK 163.2KB→144.5KB。

v1.8.9（versionCode 112）

- 删除无效的「事件轮询间隔」设置项（原 `S.pollS` 只存不用）：事件同步按官方 `event/polling?timeout=long`（约 30s 长轮询）驱动，有事件立即返回、处理完立即续发下一轮，不需要客户端固定间隔。
- 「快速检测间隔」默认 2.5s→5s，并标注仅在相机不支持事件接口时兜底扫描生效（R50V 走事件长轮询，此项通常不用）。

v1.8.8（versionCode 111）

- 取消「同时备份数量 1~5」设置项：备份固定单线程串行（相机 CCAPI 单流，多开无意义），删除 `S.par`/自适应并发，保留 503 冷却重试。
- 缩略图线程池 4 → 2：相机一次只处理一个请求，2 个线程足够覆盖网络 RTT，减少并发排队造成的 503。

v1.8.7（versionCode 110）

- 下载串行确认：相机 CCAPI 是单控制端、单请求处理（官方文档：get contents 进行中其他 API 503；开发者经验 “not capable of queuing multiple concurrent requests”），多连接不会提速。默认「同时备份数量」2→1，设置项标注「相机单流，多开只会在相机端排队/503」。
- 单流吞吐优化：`doDownloadFresh` / `doGet` 完整读完后不再显式 `disconnect()`，连接归还 keep-alive 池供下一个文件复用，省掉每个文件一次 TCP/TLS 握手（相机支持持久连接时生效）。

v1.8.6（versionCode 109）

- 缩略图提速：RAW 缩略图直接复用同名 JPG（全部/照片/RAW 页签一致，无同名 JPG 才回退 RAW 自身）；`?kind=info` 取方向改为短超时（1.5s/3s）+ 不重试；缩略图请求加全局冷却（任一请求遇 429/502/503/504，所有缩略图线程统一先等 0.7s，避免 503 风暴）；只信任「图 + .rot 方向」齐全的缓存（方向未知的旧图自动重取，不再永久歪图）。
- 备份/扫描期间缩略图让路（不抢相机带宽），结束后 `retryFailedThumbs()` 立即补刷；忙时失败低频重试，普通失败最多 3 次后停止（不会被扫描反复重置）。
- 事件循环单例：`evtLoopGen` + `stopEventLoop()`，重连先停旧循环，旧循环在检查点自行退出且不再发 DELETE；`Already started` 清理带 1.2s→递增退避（上限 8s），杜绝两个长轮询互踢导致的 GET+DELETE 风暴。

v1.8.5（versionCode 108）

- 连接缓存与直连：首次连上后把 `base/apiPrefix/apiVer/evtPaths/pollQuery/cardPath/files/dirs/counts` 写入 `cam_cache_v1`；下次打开 App 有保存地址就直接连（跳过 SSDP/网段查找与 `/ccapi`+`topurlfordev` 能力识别，只发一次 `/contents` 验证），失败才回退自动查找。连接超时收紧（Java connect 5s→2.5s，探测重试只对 502/503/504）。
- 清单缓存 + 增量核对：重连同地址同卡路径时瞬时载入上次文件清单并渲染；后台 `scanLight()` 改为真增量——卡根目录列一次（1 请求）发现新目录，每个目录先发 `?kind=number` 取 contentsnumber，与缓存计数一致就完全跳过列目录，只有计数变化/首次/不支持 number 时才 `listDir` 做差异合并；仅手动「刷新」、首次连接、换卡/换目录才全量 `scan()`。
- 备份并发突破：默认并发 1→2；`runBackup` 自适应并发（当前固定 1 的失败策略改掉）——遇 503 全局冷却 900ms 并并发 −1（下限 1），连续成功 4 个且距上次降级 >15s 则并发 +1（上限为用户设置），在相机吃得住的上限附近自动探底回升；设置项提示同步。

v1.8.4（versionCode 107）

- 角标再缩小（6.5px）并去掉底色块/毛玻璃，仅小号纯文字 + 轻阴影。
- 类型页签严格分类型：「全部」保留 JPG+RAW 合并卡；切到「照片 / RAW / 视频」只取该类型文件建卡——角标只显示该类型、勾选/「全选未备份」/「备份选中」只针对该类型，不会顺带下载同名的另一种格式；切换页签自动清空已选。
- 设置区重新分组规整（连接 / 备份 / 监听 / 权限与保活）：紧凑行高与控件（开关 40×22、输入/按钮 78px、双栏端口+协议网格），整区更矮一屏展示更多；补充 `--dim` 变量。
- 「连接后自动备份未备份」默认关闭（`cam_autoall === "1"` 才开启），使用说明同步。

v1.8.3（versionCode 106）

- HTTPS 下按官方文档重梳事件轮询 / 连接路径 / 能力发现：连接时按 `/ccapi`（AVF：`topurlfordev`）自报解析实际 CCAPI 版本（不再硬编码 ver140），v100 的 `url` 列表字段兼容；polling 参数按版本选择（v110+ `timeout=long`，v100 `continue=on`），400 降级链按官方枚举；`monitorWatch` 修正 Host 端口、禁 gzip、忽略 chunk extension；503 `Already started` 时按官方发 DELETE 清理残留事件会话。
- 取消「高清缩略图」：删除设置开关、`thumbHiExec`/`submitHiThumb`/`.hi.jpg` 缓存与 `?kind=display` 后台补图；只有格式明确不支持缩略图（400/404/406/415）才用 display 兜底，相机忙（503）时不再额外压 8MB 大图请求。
- 扫描提速：去掉 listAll/listDir/refreshFileDirs/scanLight 的固定 sleep（250/80/60/40ms）；/24 发现扫描由「每台主机逐个试多个端口」改为「按端口分批扫一轮全部主机」，SSDP 等待缩短；HTTP 探测超时收紧。
- 503 治理：Java `doGet`/`fetchSmallBytes` 忙重试由 3 次降为 2 次（总尝试减半），错误文本带相机 JSON message（如 `HTTP 503 Device busy` / `Already started`）；事件长轮询在备份/扫描进行中自动暂停，启动延后 400ms 避开连接后自动备份。

## 免责声明

本项目基于佳能 CCAPI 开放接口实现，仅用于个人摄影工作流自动化。请遵守佳能 CCAPI 使用条款及当地法律法规。
