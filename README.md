# DownloadGuard — 拦截静默下载 LSPosed 模块

## 覆盖的下载链路（当前实际实现，直接拦截，不弹窗、不放行）
1. `DownloadManager.enqueue()` —— 系统下载；命中后返回失败值 `-1`，不创建任何下载任务
2. `WebView.setDownloadListener()` 代理 `DownloadListener.onDownloadStart()` —— 网页内下载；命中后直接取消回调，不启动系统下载
3. `FileOutputStream` 构造函数（`File, boolean`、`String`、`String, boolean` 三个重载）—— 写危险后缀路径时替换为 App cache 目录下的无害临时文件

命中规则直接取消调用或替换写入路径，下载不会完成。

当前未覆盖：`addCompletedDownload()`、OkHttp `RealCall.execute()/enqueue(Callback)`、`HttpURLConnection.getInputStream()`、`java.nio.file.Files.write()`、`RandomAccessFile`，以及 native（curl / 自写 socket）下载链路。
系统下载（DownloadManager.enqueue）命中后直接让调用返回失败值（-1），**不创建任何下载任务**，因此没有任务可暂停或取消；WebView 下载回调命中后直接取消，不再启动系统下载。
注意：`zygisk-dlguard` 分支只做 native 网络层连接拦截，拿不到 DownloadManager 任务 ID，不能执行暂停/取消任务；本能力在 master（LSPosed）分支实现。

## 安装
1. GitHub Actions 编译完成后下载 `DownloadGuard-APK`
2. 安装到模拟器，在 LSPosed 管理器里启用模块
3. 作用域勾选需要拦截的浏览器 / 应用（`xposedscope=*` 表示可选任意应用）
4. 重启

## 验证
```bash
adb logcat -s Xposed "*:E" | grep DownloadGuard
# 拦截时输出: [DownloadGuard] BLOCK <url> pkg=<包名>
```

## 编译
不本地编译。把本目录推到 GitHub 后，`.github/workflows/build.yml` 会：
1. 装 JDK 17 + Android SDK 34 + Gradle 8.7
2. `gradle assembleRelease`
3. 用 debug 密钥签名，上传 artifact `DownloadGuard-APK`

## 已知限制
- 用 native 代码（curl/自写 socket）下载且不经 Java 文件 API 的场景拦不到
- Kotlin 协程 Flow 里直接读 `InputStream` 写入内存再解密的场景，写盘时才触发第 4 层拦截
- 后缀判断基于 URL/路径/响应头；完全无特征且写内存不落盘的"下载"无法定义，也不该拦
- 不需要 Xposed Legacy 框架，需要 LSPosed（Zygisk 版）

---

## 应用内日志显示（需要配套 Magisk 模块）

拦截发生在 WebView 沙箱进程中，它无法直接写共享日志文件；普通 App 也无法读取
LSPosed 的 logcat 日志。因此应用内日志显示需要一个 root 侧的转发模块：

1. 刷入 `DownloadGuard-Logger.zip`（Magisk/KernelSU 模块），重启
2. 该模块把 logcat 里的 `[DownloadGuard]` 行导出到
   `/data/local/tmp/DownloadGuard/log.txt`
3. 打开「下载拦截器」App → 点「刷新」即可看到拦截记录

验证拦截是否生效的另一种方式（无需转发模块）：

```bash
adb logcat -d | grep DownloadGuard
# 看到 BLOCK 行说明拦截成功
```
