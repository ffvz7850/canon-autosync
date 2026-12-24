# v1.9.1 全量漏洞/隐患复查与修复（versionCode 114）

复核范围：`MainActivity.java`（2018 行）、`index.html`（约 2650 行）、`BackupService.java`、`AndroidManifest.xml`。
在 v1.9.0 基础上发现并修复以下问题（均带根因与修法）。

## 1. 安全 / 注入

| 问题 | 根因 | 修复 |
|---|---|---|
| 日志 HTML 注入（局域网 XSS） | `log()` 直接把 `msg` 拼接进 `innerHTML`；`msg` 来自相机错误 JSON `message`、文件名、**SSDP 设备描述的 friendlyName/modelName**（同局域网任意设备可伪造应答）。恶意字符串可在 WebView 内执行脚本，而页面挂有 `CameraBridge`。 | `log()` 统一 `esc()` 后写入，并把 `\n` 转 `<br>`；两处诊断日志改为传原始文本。 |
| 回调脚本被文件名/错误文本截断 | `quote()` 只转义 `\ " \n \r`，未转义 `\t`、其他控制字符、U+2028/2029。相机返回的 JSON `message` 或文件名带这些字符时，`JSON.parse` 失败（报「响应解析失败」）或 JS 字符串字面量异常。 | `quote()` 改为逐字符遍历，转义 `\\ \" \n \r \t \b \f`，其余 `<0x20`、U+2028/2029 输出 `\uXXXX`。 |

## 2. 数据完整性 / 重复文件

| 问题 | 根因 | 修复 |
|---|---|---|
| App 被杀后重启会把已成功文件再下一遍，相册出现 `名字 (1)` 副本 | `runBackup` 只在开始时把**全部**文件写进 `cam_queue`，结束时才更新；进程被杀/任务被强制取代时队列残留包含已成功文件；重启「自动继续」会全部重下。 | 新增 `persistPending()`：每处理完一个文件就把 `dlItems` 中未完成项写回 `cam_queue`；最终清空逻辑统一走它。构建任务列表时也过滤已备份文件；worker 处理前再次检查 `S.backed`。 |
| 强制重启旧任务与新任务并发下同一文件 → 重复下载 | 旧 `nativeDownload` 改不了/停不掉，可能已把文件写进相册但 JS 没标 backed；新任务再次下载时 MediaStore 自动生成 `(1)`。 | Java `doDownloadFresh` 读到响应头后：若 `localFileSize(filename) == Content-Length/expectSize`，直接返回 `skipped`；`localFileSize` 改为多副本取最大（原来命中第一个 >0 就返回，可能拿到半截副本）；响应头有大小也传入未读流前先判断。 |
| `S.remoteSizes` 从未赋值（死配置），大小二次校验失效 | `expectSize` 恒为 0 → Java 顶部 skip 判断、H5 `saved.bytes !== expectSize` 全部是死分支；响应缺 Content-Length 时只校验 `got>0`。 | H5 移除死引用；Java 在 `total<=0 && expectSize<=0` 时用官方 `?kind=info` 的 `filesize` 兜底校验（`fetchInfoSize`），不符整份丢弃。 |

## 3. 扫描 / 缓存

| 问题 | 根因 | 修复 |
|---|---|---|
| 一次断网就把增量核对永久降级为每轮全列目录 | `scanLight` 捕获 `kind=number` 错误后非 busy 一律 `S.noNum = true`，`noNum` 只在手动全量扫描/重载缓存时复位。 | 仅 busy / 断网 / 5xx → `continue` 本轮跳过；只有 4xx（确定性不支持）才置 `noNum`。 |
| ≥100 条的目录新增文件可能漏检 | `listDir` 的 `__pageCache` 缓存了 pagenumber 且从不清；目录计数变化重新列目录时仍用旧页数。 | 全量扫描清空 `__pageCache`；`scanLight` 在列变化目录前 `delete __pageCache[durl]`。 |
| 换卡/换相机且全量扫描失败时残留上一张卡文件 | `connect()` 只在 `sameCard` 时应用缓存，但失败路径从未清 `S.files/S._viewTiles/tileCache`；界面空白但 `S.files` 仍是旧卡文件，`全选未备份/备份` 会拿旧路径去下载（404）。 | `!sameCard` 时立即清空文件清单、目录/计数缓存、选中、卡片/缩略图缓存并断开观察器。 |

## 4. 并发 / 连接健壮性（Java）

| 问题 | 根因 | 修复 |
|---|---|---|
| 发现结果拼 JSON 时可能 `ConcurrentModificationException` | `scanSubnet` 的 48 线程在 `latch.await(8s)` 超时后可能仍在跑；`doDiscover` 直接遍历 `found.values()`（LinkedHashMap）且无锁。异常被外层捕获成 `ok:false`，表现为「查找失败/无结果」。 | 拼 JSON 前 `synchronized (found)` 取 `new ArrayList<>(found.values())` 快照。 |
| 相机断电后事件流重连可能卡 1~2 分钟 | `monitorWatch` 用 `new Socket(host,port)` 无连接超时；`eventWatch` 连接超时 60s。 | 两者连接超时统一 8s（读超时仍 60s 官方值）；TLS 改为「带超时普通 Socket + `SSLSocketFactory.createSocket(raw,host,port,true)`」。 |
| 旧事件线程收尾把新会话的 `evtConn/evtSocket` 清空 | 共享字段无条件 `= null`。 | 仅当引用仍指向自己时才清空。 |
| Activity 销毁后异步回调 `evaluateJavascript` 可能抛异常 | `asyncGet` 的 `runOnUiThread` 未包 try。 | 包装并判空 `webView`。 |

## 5. 后台省电 / 不抢单流相机

- `__bgTick` 原来在后台每 2s 无条件 `scanLight()`，即使事件长轮询正在工作；单流相机上额外请求会引发 503/拖慢轮询。
  现在：记录 `S._evtAt`（poll/monitor 每次收到响应/帧时刷新），事件模式且 90s 内有响应时后台心跳直接跳过；事件失联 90s 才恢复兜底扫描。
- `timerS` 解析加 1~60 夹取，防 localStorage 异常值导致 `sleep(负数)` 空转。
- `render()` 清理 `tileCache` 时顺手 `thumbObs.unobserve(el)`，避免被移除卡片仍被观察器持有。

## 验证

- `h5_test.js` **156/156 通过**（新增第 20 组 18 项：日志转义实测、队列残留去重、失败队列只留未完成、kind=number 断网不降级、换卡清旧清单、后台心跳与事件通道互斥、Java/H5 关键点静态核对）。
- `DiscoverSmoke.java` **18/18 通过**；gradle 构建成功；APK 内 HTML 与源码字节一致。
- APK：`canon-backup-1.9.1.apk`（147,430 字节，md5 `d542c1760def917d7bbf68ba21254b63`），HTML md5 `1af23a8a88e95876e5c995bf202bebe8`。

## 未改 / 已知限制

- CCAPI 单流：强制「重新拉起」时旧下载无法从 H5 取消，靠 Java 本地同大小跳过兜住重复；仍建议少用强制重启。
- 「停止」只阻止后续文件，当前正在下载的文件会下完并保存（不丢、不损坏）。
- 相册同名文件跨存储卡可能复用旧记录（名称相同即视作同一文件），属于既有设计。
