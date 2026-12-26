# 哔哩哔哩车机版

给 **2021 款北京现代 ix35 原厂车机**（航盛 HSAE 定制，Android 4.4 / API 19，32 位 `armeabi`，10.4 英寸竖屏）做的哔哩哔哩音频播放器。

扫码登录自己的 B 站账号，把**收藏夹当音乐播放器**用：多 P 视频自动拆成多首，后台续播，播过的歌本地缓存。

> 现成安装包：[`docs/哔哩哔哩车机版.apk`](docs/哔哩哔哩车机版.apk)
> SHA256 `B6F142DCDD90A2BBF9E8ED787700B0D847D91ABEC94CFD759D596A104B283B95`

姊妹项目：[网易云音乐车机版](https://github.com/yuexinli0906-blip/ncm-car-headunit) · [网易云歌单 → B站收藏夹转换工具](https://github.com/yuexinli0906-blip/ncm2bili)

---

## 功能

| 功能 | 说明 |
|---|---|
| 登录 | 扫码登录（手机 B 站 App 扫码），Cookie 只存车机本地 |
| 收藏夹 | 列出你创建的所有收藏夹，胶囊切换，滑到底自动加载下一页 |
| 分 P | 多 P 视频自动拆成多首，分 P 名跟在标题后面 |
| 音质 | 192K / 132K / 64K 三档，播放失败自动降档 |
| 后台播放 | 播放逻辑在 Service 里常驻，切到导航 / 桌面不中断 |
| 缓存 | 播过的歌留在本地，二次播放秒开；超过 200 MB 自动清最旧的 |
| 车机适配 | 申请航盛音源焦点，否则第三方 APP 播放正常但无声 |

### 为什么不是直接装 BBPlayer

[BBPlayer](https://github.com/bbplayer-app/BBPlayer) 装不上这台车机，所以这个 APP 是重新写的原生版本：

| | BBPlayer 要求 | 这台车机 |
|---|---|---|
| 系统 | Android 5.0+ | Android 4.4 |
| 技术栈 | React Native + Expo | 只能原生 Java |
| 播放引擎 | Media3 / ExoPlayer | 只能原生 MediaPlayer |
| 架构 | arm64-v8a 为主 | 32 位 armeabi |
| 设计规范 | Material Design 3 | 不支持 |

界面沿用网易云车机版那套已验证的框架：尺寸按**物理毫米**换算（不依赖车机上报的 dpi，原厂固件常把 `densityDpi` 固定报成 160，用 dp 会导致字极小），最小触控目标 14 mm。

---

## 目录结构

```
bb-car-headunit/
├── app/                          Android 工程（纯代码构建，无 Gradle）
│   ├── AndroidManifest.xml
│   ├── build.sh                  一键构建 + 平台签名
│   ├── res/                      图标与字符串
│   └── src/com/hangsheng/bilimusic/
│       ├── MainActivity.java     界面：登录、收藏夹、列表、播放卡片
│       ├── MusicService.java     播放服务：队列、缓存、音源焦点、重试降档
│       ├── BiliApi.java          登录、账号、收藏夹、分P、音频流
│       ├── BiliHttp.java         HTTP、Cookie、TLS 1.2、下载
│       ├── BiliWbi.java          WBI 签名（playurl 接口必需）
│       ├── M4sToAac.java         fMP4 → ADTS AAC 转换（核心）
│       ├── QrEncoder.java        纯 Java 二维码生成
│       ├── HsaeSource.java       航盛音源焦点桥接（裸 Binder 事务）
│       ├── Icons.java            统一图标集
│       ├── IconButton.java       图标按钮（图标居中、热区放大）
│       ├── RoundedImageView.java 圆角封面
│       ├── CoverLoader.java      封面异步加载 + 内存缓存
│       └── Track.java            曲目模型
├── tools/
│   ├── apk-resign.py             纯 Python 标准库的 APK 签名 / 验签 / 重签名
│   └── apk-inspect.py            APK 签名者与 ABI 检查
├── keys/                         Freescale 平台证书与私钥（见下方说明）
├── docs/
│   ├── 使用说明.md               面向使用者的完整说明
│   └── 哔哩哔哩车机版.apk        成品安装包
└── README.md
```

---

## 构建

需要 JDK 17、Android build-tools（含 `aapt` / `zipalign` / `lib/dx.jar`）、Android 6.0 的 `android.jar`、Python 3。

```bash
cd app
JDK_HOME=/path/to/jdk17 \
BUILD_TOOLS=$ANDROID_SDK/build-tools/25.0.3 \
ANDROID_JAR=$ANDROID_SDK/platforms/android-23/android.jar \
PYTHON=python3 \
bash build.sh
```

产物：`app/build/哔哩哔哩车机版.apk`，脚本会自动做签名校验。

用本仓库默认路径（`../firmware-analysis/dl/` 下的工具链）时直接 `bash build.sh` 即可。该脚本已实测可复现出与 `docs/` 里**字节完全一致**的 APK（SHA256 相同）。

### 为什么不用 Gradle

车机是 Android 4.4、32 位 `armeabi`，现代 AGP 已经不支持这么低的 API。构建链固定为 `javac -source 1.7` → `dx` → `aapt` → `zipalign` → 平台签名，一共六步。

---

## 安装

用 ES 文件管理器从 U 盘点 APK 安装。升级安装直接覆盖，登录状态保留。

---

## 关于 `keys/` 里的平台私钥

车机只认 Freescale 平台证书签名的 APK：

```
SHA1 = 3E0CAF3D799FBAEC566FACBE1A67FB250BDEFD93
```

`keys/platform-key.pk8` 与 `keys/platform-cert.pem` 取自**公开的 Freescale BSP 源码**（`device/fsl/` 下的 `platform.pk8` / `platform.x509.pem`），不是从车机里提取的，也没有破解任何加密。多个公开 BSP 仓库里的这份密钥字节完全一致。

**这意味着任何人都能用它签出可装进这类车机的 APK。** 仓库设为公开即等于公开这把平台密钥，请自行判断是否合适；需要收紧时把仓库改为私有，或从仓库移除 `keys/` 并在 `build.sh` 里指向你本地的密钥路径。

---

## 已知限制

1. **未在实车验证** —— 电脑这边只做了静态校验和协议校验。以下需要装上后确认：扫码登录能否走通、收藏夹读取、实车能否出声、转换后的 AAC 能否正常解码。若出声或按键有问题，连车机 ADB 后取日志：`adb logcat -s BiliMusicSvc BiliMusicCar`
2. **第一首会慢几秒** —— B 站音频是 DASH 的 fMP4 分段格式，Android 4.4 的 MediaPlayer 播不了，所以每首歌要「下载 → 转成 ADTS AAC → 播放」。转换本身约 30 毫秒，耗时主要在下载；播过的歌有缓存，之后秒开。
3. **只做了播放，没有歌词** —— B 站视频没有歌词接口。
4. **竖屏布局未经实车确认** —— 界面按 10.4 英寸竖屏单栏设计，但不写死分辨率，运行时读取真实宽高。若字号整体偏大或偏小，改 `MainActivity.java` 顶部的 `SCREEN_INCH`；清单里没有锁屏幕方向，跟随系统。
5. **必须联网** —— 车机连手机热点。

---

## 关于 B 站接口的风险

B 站第三方 API 的权威文档仓库（SocialSisterYi/bilibili-API-collect）**已在 2026 年 1 月因律师函关停**，理由是「系统性收集整理非公开 API 并向公众传播」。

本项目属于个人自用，不提供、不托管任何音视频内容，所有内容均来自 Bilibili，版权归原作者所有。如果你要把它分享出去或用于公开传播，风险请自行评估。

---

## 免责声明

本项目是第三方客户端，与哔哩哔哩没有任何关联。仅用于个人学习与自用，不绕过任何付费限制。使用者需自行承担使用风险，并遵守相关服务条款。
