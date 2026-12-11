# 手表速记

国行 Xiaomi Watch 5 上的个人语音收件箱。开应用后点一次开始录音，停止后持久保存，再由手表独立联网，把转写和来源标签同步到得到大脑。

| 内容 | 入口 |
| --- | --- |
| 产品与技术设计 | [完整方案](DESIGN.md) |
| 界面交互原型 | [在浏览器打开 prototype.html](design/prototype.html)，可直接切换六个界面并模拟网络 |
| 当前版本 | v0.2.4，包名 `cn.sonic.watchnote`，面向国行 Xiaomi Watch 5 |
| Windows 配置工具 | [configure.cmd](desktop/configure.cmd) |
| 手表 APK | [watchnote-0.2.4.apk](dist/watchnote-0.2.4.apk) |
| APK 构建入口 | [watch-app/build.ps1](watch-app/build.ps1) |
| 当前业务范围 | 一次性 API 配对、录音打点和原音回听、持久转写队列、得到文字笔记同步 |

## 配置凭据

1. 安装 APK。手表已授权调试时，在本机确认设备并运行 `adb -s <序列号> install -r dist/watchnote-0.2.4.apk`。同签名覆盖安装会保留配置。电脑的 `PATH` 需能找到 Android Platform Tools 的 `adb` 和带 Tk 的 Python 3.10 或更新版本。
2. 首次使用在项目目录安装 `python -m pip install -r desktop/requirements.txt`，然后双击 `desktop/configure.cmd`。选择目标设备，只填写本次要配置或更新的服务。
3. 得到字段为 Client ID 和 API Key。讯飞填写同一应用的 App ID、API Key 和 API Secret。使用「录音文件转写标准版」时，API Secret 一栏填写该服务的 `secretKey`。点「开始配对」，比对电脑和手表上的配对码，再在表上点「确认」。也可从手表「设置 → 网页配置中心」配置相同字段。
4. 两端都按服务显示结果。得到从手表使用只读列表接口验证，失败时原配置保留。讯飞先作为待验证配置保存，第一次成功取得转写正文后，表上显示「已验证」。更新凭据期间保留已有验证过的配置。

配置工具只在配对期间通过 ADB 建立本机回环连接。手表固定校验本次 TLS 证书指纹，配对码正确且用户确认后才接收凭据。手表通过 Android Keystore 和应用私有文件保存配置。其他应用访问配对 Activity 需要系统级 `android.permission.DUMP`，常规入口只显示状态。

## 使用

打开手表应用，点「录音」。录制中可以「打点」，停止后原音保存到 `Download/getnote/`。在「最近记录」查看进度、全文和可跳播的打点。两项配置完成后，手表可独立发送音频给讯飞，取得完整转写后在得到创建文字笔记并加上 `手表记录` 标签。设置里可以开启「仅 Wi-Fi 同步」。

队列保存讯飞订单号、转写和得到笔记 ID。收到得到笔记 ID 后才标为「已同步」。若提交结果不确定，详情提供「核对得到笔记」，以记录编号查找已创建的笔记。讯飞没有返回订单号时，详情说明重复提交可能消耗额度。已同步记录可单独清理本地原音。

讯飞大模型明确返回 `000002` 时，v0.2.4 尝试同一配置的标准版入口。已接受的订单继续用对应版本查询。如果标准版返回 `26625` 或 `26633`，需要给同一讯飞应用补充标准版转写时长，再从最近记录重试。`26607` 表示当前转写语种未授权或已过期。参见 [讯飞标准版 API](https://www.xfyun.cn/doc/asr/ifasr_new/API.html) 和 [讯飞大模型 API](https://www.xfyun.cn/doc/spark/asr_llm/Ifasr_llm.html)。

## 构建和验收

设置 `ANDROID_HOME` 后运行 `pwsh -File watch-app/build.ps1`。也可用 `-AndroidJar`、`-BuildTools` 和 `-Jdk` 指向分开存放的 SDK 和 JDK。首次构建生成项目私有开发签名，后续复用同一签名以覆盖安装。

- 2026-12-11 使用 JDK 17、Android 35 SDK 工具构建，APK v3 签名和对齐检查通过。APK 使用 Java 实现，包内无 ABI 专属库。
- 本机用虚构凭据联测 Python 配置端与 APK 共用的 Java 传输代码。已验证匹配配对码、拒绝错误证书和令牌、完成回执、取消、超时和保存阶段断开时的提示。也验证了 Windows 窗口输入校验和模拟 ADB 的指定设备、端口映射清理。
- 2026-12-11 在国行 Xiaomi Watch 5 M2505W1（Android API 34、480×480、320 dpi）通过无线 ADB 安装 v0.1.0，并用测试凭据在真机核对配对码、取消不保存、确认后的保存回执、结束后移除端口映射，以及强制停止应用后重新读取配置。一次无线 ADB 短暂断开，重新连接并发起配对后通过。测试配置已清理，APK 保留。参见[取消与连接中断记录](../../download/logs/20261211-111554-watchnote-config-device.json)、[保存与读回记录](../../download/logs/20261211-111810-watchnote-config-device.json)和[读回截图](../../download/test/20261211-111810-watchnote-saved-after-restart.png)。
- 2026-12-11 在同一型号实测 v0.2.0 的录音、打点、进入 Doze 后恢复原录音、停止保存、打点回听及应用重启后读取记录。59.33 秒样本写入 `Download/getnote/`，复核为 16 kHz 单声道 16-bit PCM WAV。无账号的测试记录进入「待配置」。测试原音及队列已清理，v0.2.0 APK 保留。见[录音验收记录](../../download/logs/20261211-113744-watchnote-recording-device.json)和[保存状态截图](../../download/test/20261211-113744-watchnote-saved.png)。
- 本机模拟服务通过 WAV 文件直传、讯飞签名与订单轮询、分段转写拼接、得到笔记载荷、长 ID 原样保存、写入结果核对等检查。实际讯飞转写、得到写入、手表更换网络后的自动续传待用真实账号做端到端验收。
- 2026-12-11 真机 v0.2.2 的失败记录返回 `000002`。使用本地配置直接查询两个讯飞入口并做错误签名对照，确认大模型拒绝这份 API Key，标准版接受签名。向标准版发送 1 秒生成音时返回 `26625`，未返回订单号。v0.2.4 已在同一台手表覆盖安装并确认原音仍在。模拟测试通过标准版签名、同接口订单续查、配额错误提示和结果不明时阻止自动改投。恢复额度后的真实转写和得到入库待验证。

正式原音默认保留在 `Download/getnote/`，由用户手动清理。测试截图和诊断日志按工作区规则归档。

界面由 Antigravity 中的 Gemini 4 Neon（High）生成。交付前针对 240 dp 圆屏、窄屏预览、离线恢复、打点跳转和同步待确认做了本地校正。浏览器使用模拟数据验证交互，设备与云端服务验收留在开发阶段。
