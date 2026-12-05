Interlude Music 定制版 — 源码包说明
=====================================

本压缩包为「精简源码包」，用于通过 20MB 以下附件的软件传输。

【包含】
- 全部 Kotlin / Java 源码（app、innertube 等模块）
- 全部资源文件（res/、assets/，含必要的 JS、字体、图片）
- Gradle 构建配置、AndroidManifest、签名相关配置
- HANDOFF.md（完整的开发交接汇总，接手必读）
- 测试代码

【不包含】（与编译无关，仅为文档/发布素材）
- assets/screenshots/（README 用的 GIF/JPEG 截图，单个 now-playing.gif 就 11.68 MB）
- fastlane/（应用商店发布素材）
- build/、.gradle/、.kotlin/（构建产物，可重新生成）
- local.properties（本机 SDK 路径，接手方需自行配置）
- *.apk、*.zip

【接手步骤】
1. 解压到本地目录
2. 先读 HANDOFF.md（功能清单、构建命令、覆盖安装契约、已知遗留问题）
3. 配置 local.properties 的 sdk.dir（本机为 D:\Android\Sdk）
4. 构建：
   $env:JAVA_HOME="D:\dev\jdk21"; $env:ANDROID_HOME="D:\Android\Sdk"
   .\gradlew.bat :app:assembleFossDebug --console=plain --no-daemon

【重要】
- 版本号 1.5.3 (versionCode 17)、applicationId com.interlude.music.debug、
  签名 SHA-256 79fd4d10... —— 三者都不能改，否则用户覆盖安装会丢登录/数据。
- debug 变体刻意开启 R8 优化，关闭会导致动画卡顿。
