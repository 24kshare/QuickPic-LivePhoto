# 快图·Live（QuickPic Gallery Mod II + 动态照片支持）

基于 QuickPic Gallery Mod II 的 Android 图片浏览器增强版，增加 **Live Photo / Motion Photo（动态照片）** 识别、网格角标、播放与详情展示。

- 网格中动态照片显示 `LIVE` 角标；看图页工具栏出现「动态照片」按钮，点击后进入独立播放页，不影响原生左右滑动。
- 看图页「详情」对动态照片额外显示：**协议**、**时长**、**视频大小**、**封面时间点**；普通图片不显示这些条目。
- 时长直接解析内嵌视频的 `moov/mvhd`，不切文件、不转码、不依赖系统解码器。
- 保留上游 QuickPic Gallery Mod II 的阅读器、电子墨水屏、屏保、投影片、点击翻页、内部缓存目录等全部功能。

## 引用的原项目

| 项目 | 用途 |
| --- | --- |
| [jason840709/QuickPic-Gallery-Mod-2](https://github.com/jason840709/QuickPic-Gallery-Mod-2) | 本仓库的 Java 兼容层、Python 补丁脚本、构建脚本与文档的直接上游；历史 App 程序与资源由构建时提供的 11.0.0 基底 APK 载入 |
| [WSTxda/QP-Gallery-Releases](https://github.com/WSTxda/QP-Gallery-Releases) | 上述项目采用的 QuickPic Gallery Mod 上游来源 |
| QuickPic（历史原版） | App 名称与历史二进制基底的来源，不随本仓库分发 APK |

上游 README 与贡献者说明见 [docs/upstream/README.md](docs/upstream/README.md)、[NOTICE.md](NOTICE.md)、[CONTRIBUTORS.md](CONTRIBUTORS.md)。

## 动态照片协议引用项目

动态照片识别规则参考了 [LengxiQwQ/live-photo-box](https://github.com/LengxiQwQ/live-photo-box)（**GPL-3.0**）的 Native 探测层所整理的协议事实，**未复制其任何代码**：

- Google Motion Photo V2：`Camera:MotionPhoto=1` + `Container:Directory[Item:Semantic=MotionPhoto]`
- Google MicroVideo V1：`GCamera:MicroVideo=1` + `GCamera:MicroVideoOffset`
- OPPO / 一加 / realme：`OpCamera:OLivePhotoVersion` + `OpCamera:VideoLength`
- MPF（三星等）：JPEG APP2 `MPF\0` 索引中的第二幅“图”（实为 MP4）
- 双文件（vivo 旧方案）：同名 `.jpg` + `.mp4`
- 华为 Moving Photo：HEIF 容器，仅识别，暂不拆解

探测实现位于 [src/io/quickpic/livephoto/LivePhotoDetector.java](src/io/quickpic/livephoto/LivePhotoDetector.java)。

## 开源协议

本仓库新增源码（`src/`、`scripts/`、`tests/`）及文档采用 **[MIT License](LICENSE)**，与上游新增内容的授权一致。MIT 仅覆盖本仓库新增文件，**不重新授权**基底 APK 中的历史 QuickPic 程序、第三方代码与资源；这些内容的授权范围见 [LICENSING.md](LICENSING.md)。

协议事实参考项目 [live-photo-box](https://github.com/LengxiQwQ/live-photo-box) 为 GPL-3.0，本仓库只参考协议规范、不含其代码。

## 构建（GitHub Actions）

工作流 [.github/workflows/build.yml](.github/workflows/build.yml) 只支持手动触发（`workflow_dispatch`），不会在 push 时自动构建。Actions 使用 Node 24 运行时的 `actions/checkout@v5`、`actions/setup-java@v5` 与 `actions/upload-artifact@v6`。

构建前请在仓库 **Settings → Secrets and variables → Actions** 中创建以下 4 个 Repository secrets：

| Secret | 说明 |
| --- | --- |
| `KEY_STORE` | 签名 keystore 文件的 **Base64** 编码（如 `base64 -w0 signing.p12`） |
| `KEY_STORE_PASSWORD` | keystore 密码 |
| `ALIAS` | 密钥别名 |
| `KEY_PASSWORD` | 密钥密码 |

构建脚本通过以下方式引用签名：

- `KEY_STORE: secrets.KEY_STORE` → 解码为临时 keystore 文件
- `KEY_STORE_PASSWORD: secrets.KEY_STORE_PASSWORD` → `--key-store-password`
- `ALIAS: secrets.ALIAS` → `--key-alias`
- `KEY_PASSWORD: secrets.KEY_PASSWORD` → `--key-password`

在 Actions 页面点击 **Run workflow** 后，产物 APK 会作为 Artifact 提供下载。密码与密钥只通过环境变量传入，不会写入日志。

## 本地构建

需要 JDK 17+、Android SDK Platform 36、Build Tools 34.0.0 与 36.0.0、Apktool 2.11.1，以及 11.0.0 基底 APK（SHA-256 `1eb348eab476fda8f4be42b64c438767d60a65daa61aebc9b6c818c0bdf10405`）。

```sh
python3 scripts/build.py \
  --base-apk /path/to/QuickPic-Gallery-Mod-2-11.0.0.apk \
  --android-jar "$ANDROID_HOME/platforms/android-36/android.jar" \
  --d8-jar "$ANDROID_HOME/build-tools/36.0.0/lib/d8.jar" \
  --apksigner-jar "$ANDROID_HOME/build-tools/34.0.0/lib/apksigner.jar" \
  --zipalign "$ANDROID_HOME/build-tools/34.0.0/zipalign" \
  --apktool /path/to/apktool.jar \
  --keystore /path/to/signing.p12 \
  --password-file /path/to/password.txt \
  --out /path/to/QuickPic-Live.apk
```

本地也可改用环境变量：`KEY_STORE_PASSWORD`、`ALIAS`、`KEY_PASSWORD`，并把 `--password-file` 换成 `--key-store-password "$KEY_STORE_PASSWORD" --key-alias "$ALIAS" --key-password "$KEY_PASSWORD"`。完整步骤见 [BUILDING.md](BUILDING.md)。
