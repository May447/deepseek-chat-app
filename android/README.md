# Android 打包

> 本目录是 [deepseek-ai/chat-demo](https://github.com/deepseek-ai/chat-demo) fork 的扩展部分，上游代码为 MIT 协议。

把 chat-demo 的静态产物装进一个 Android WebView 外壳，生成可以直接安装的 APK。

- 预构建产物：`apk/chat-demo-<version>.apk`（同目录附 `.sha256`）
- 构建入口：`android/build-apk.ps1`
- 不依赖 Gradle / Android Studio，只用 SDK 的 `aapt2`、`d8`、`zipalign`、`apksigner`

## 构建

依赖：

- JDK 17
- Android SDK：`platforms;android-35`、`build-tools;35.0.0`

在仓库根目录执行：

```powershell
pnpm install
pnpm build            # 生成 dist/
pwsh -File android/build-apk.ps1 -SdkRoot <SDK 根目录> -JdkHome <JDK 根目录>
```

`-SdkRoot` / `-JdkHome` 不传时读 `ANDROID_HOME` / `JAVA_HOME`，`java` 在 PATH 里也能被推断。

首次构建会在 `android/release.keystore` 生成签名密钥（`keytool`，RSA 2048，有效期 10000 天）。**这个文件不要提交**，`.gitignore` 已排除。换机器或者密钥丢了就没法覆盖安装，只能先卸载再装。

`build-apk.ps1` 刻意写成纯 ASCII：Windows PowerShell 5.1 会把无 BOM 的 UTF-8 中文脚本按 ANSI 解析，字符串会当场裂开。中文说明都放在这份 README 里。

## 外壳做了什么

| 问题 | 处理 |
| --- | --- |
| 站点加载 | `dist/` 复制进 APK 的 `assets/www/`，`AssetServer` 在 127.0.0.1 随机端口上提供 HTTP 服务，WebView 加载 `http://127.0.0.1:<port>/index.html` |
| 为什么不用 `file://` | `file://` 是不透明源：IndexedDB 直接不可用，`getUserMedia`、localStorage 也会受限。`127.0.0.1` 属于可信来源，语音、存储、安全上下文全部正常 |
| 外部链接 | `http` / `https` / `mailto` / `tel` / `sms` 交给系统应用；`window.open` 弹窗同样转外部浏览器 |
| 语音输入 | `WebChromeClient.onPermissionRequest` 只放行音频采集，运行时申请 `RECORD_AUDIO` |
| 附件上传 | `onShowFileChooser` 走系统文件选择器，支持多选，`accept` 透传 |
| 历史导出 | 页面用 blob + `a[download]` 触发下载，WebView 不会交给系统下载器；注入脚本把 blob 转 base64 交给原生桥，写入系统「下载」目录（API 29+ 走 MediaStore，API 26–28 直写并申请存储权限） |
| 状态栏配色 | 注入脚本每秒轮询 `meta[name="theme-color"]`（页面切主题时会同步更新），经桥回传后设置状态栏/导航栏底色，按亮度切换图标明暗 |
| 返回键 | WebView 能后退就后退，否则退出 |

`android/tools/PackApk.java` 自己组装 APK：把 `aapt2 link` 的资源、`d8` 的 `classes.dex`、`assets/www` 写进同一个 zip。原因是 `aapt2 -A` 在 Windows 上会把 assets 条目写成反斜杠路径，而 Android 的 AssetManager 只认正斜杠，装上去会白屏。

## 目录

```text
android/
  app/
    AndroidManifest.xml            清单、权限、Activity 配置
    res/                           各密度图标 + 应用名
    src/io/github/may447/chatdemo/
      MainActivity.java             Activity、WebView、权限、下载桥、状态栏
      AssetServer.java              127.0.0.1 静态资源服务
  tools/PackApk.java              组装 APK
  build-apk.ps1                   构建入口
  build/                          中间产物（已忽略）
  release.keystore                签名密钥（已忽略，绝不入库）
```

## 版本与参数

- 包名 `io.github.may447.chatdemo`，应用名「DeepSeek 聊天 Demo」
- `compileSdk 35`、`targetSdk 34`、`minSdk 26`
- targetSdk 停在 34 是为了避开 Android 15 对 edge-to-edge 的强制要求，让内容不会被状态栏压住
- 只签 v2 + v3；minSdk 26 不需要 v1

## 验收方式

```powershell
# 签名
apksigner verify -v apk/chat-demo-0.1.4.apk
# 4 字节对齐
zipalign -c -v 4 apk/chat-demo-0.1.4.apk
```

APK 里应该能看到 `assets/www/index.html`、`classes.dex`、`resources.arsc`（STORED），并且所有条目都没有反斜杠。

## 已知限制

- 真机已验证：安装启动、附件上传、状态栏配色跟随主题、固定端口后重启数据保留（realme RMX6699 / Android 16 / WebView 153）
- **大历史导出会卡死**：导出 ZIP 在页面内组装成一个完整 Blob。实测库里有 349 个会话、231 个附件原件、合计 284 MB 时，WebView 渲染进程内存耗尽，点击后页面直接冻结（连分段 Toast 都弹不出来，证明冻在打包阶段，与原生保存链路无关）。桌面浏览器能扛，手机 WebView 扛不住。
- 麦克风、语音输入、blob 导出落盘还没逐项验证（部分已测）
- 键盘顶起依赖 `adjustResize` 的默认行为，个别 OEM ROM 可能表现不同
- 页面本身需要系统 WebView 达到 chrome 105 以上的能力（`rspack` 的 target 如此设定），老设备需要先升级 WebView

## 待办（下次接着做）

1. 大历史导出改为流式：
   - `src/services/chat/history/zipWriter.ts`：`Zip` 回调里分块（建议 256 KB）交给页面内的原生 sink，而不是 `chunks.push(new Blob([chunk]))`
   - 注入脚本：定义 `window.__chatDemoArchiveSink`，把 chunk 转 base64 调 `AndroidApp.archiveChunk(...)`，结束后置 `window.__chatDemoArchiveDone`，让 blob 下载钩子跳过 POST
   - 原生：`DownloadStore` 增加 `beginArchive / appendChunk / endArchive`，边收边写 MediaStore，memory 峰值只到单块
   - 验收：同一个 284 MB 库导出成功、页面不冻、文件出现在「下载」目录
2. 页内 `zipWriter` 改动会让本仓库与上游产生差异，要在 README 顶部注明来源与改动范围。

