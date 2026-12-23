# CamPort

**手机直连 USB-C 摄像头 / HDMI 采集卡，全屏监看。** Android UVC viewer for USB-C cameras and HDMI capture cards.

支持常用 UVC 摄像头与采集卡，两类典型设备：

- **内窥镜**（UVC 等时传输）：默认竖屏全屏显示，适合管路内窥检查。
- **HDMI 采集卡**（如 MS2130，UVC 批量传输）：默认横屏，胶囊控件旋到右侧竖排。

> 内窥镜（等时 + YUY2）通路已接通，采集卡（批量 / MJPEG）仍在做。实测环境 Xiaomi 25113PN0EC（Android 17 / API 37）。

## 界面

- 全屏画面，底部一排四个纯描边天青胶囊：拍照 / 帧率信息 / 画质切换 / 设置，四个等权无主次。
- 左上角两行等宽小字：`30.0 FPS · 1920×1080`、`延迟 42ms · 丢帧 0`，由“帧率信息”胶囊控制显隐。
- 设置页分组卡片：只读状态（视频设备 / 格式 / 实时帧率 / 渲染耗时 / 分辨率）、画质（帧速率、格式）、开关（录像 / 镜像画面 / 时间戳水印 / 自动重连）、显示方向（自动 / 竖屏 / 横屏）。
- 空状态：居中相机图标 + “连接 USB 相机或采集卡 / 插上后自动开始预览”。

## 版本

| 版本 | 说明 |
| --- | --- |
| v0.1.0-probe | 探测版：Camera2 相机列表、USB 设备 / 接口 / 端点、权限状态 |
| v0.1.1-probe | 修复“USB 设备选择器里没有 CamPort”与插入即崩溃 |
| v0.2.0 | 界面层落地：全屏播放页、胶囊控件、设置页、设备分类与横竖屏规则、UVC 描述符诊断 |
| v0.3.0 | 等时通路打通：native usbdevfs 环形 URB、UVC probe/commit、payload 拼帧、YUY2 走 GL 上屏 |
| v0.3.1 | 修复开流失败：claim/setInterface 移到 Java 侧 force claim，native 只投 URB；批量端点接入；错误码带回 errno |
| v0.3.2 | 等时包长按 wMaxPacketSize 高带宽倍数折算（5120→3072）；URB 提交失败自动退让重试；修复 YUY2 的 UV 平面尺寸导致越界崩溃 |

## 构建

```bash
export JAVA_HOME=/path/to/jdk-17
export ANDROID_HOME=/path/to/android-sdk
gradle assembleRelease
```

签名从根目录 `keystore.properties` 读取（不入库）：

```properties
storeFile=/path/to/camport-release.jks
storePassword=******
keyAlias=camport
keyPassword=******
```

## 诊断

设置页底部“导出诊断信息”生成报告：机型与 API、Camera2 相机列表、USB 设备与接口端点、UVC 描述符（终端 / 处理单元 / 格式 / 帧尺寸 / 帧率）、上次崩溃栈。反馈问题请附这份报告。

## 说明

“支持常用 UVC 摄像头与采集卡”，不宣称支持所有设备。等时传输设备需要 native 层 usbdevfs 才能出图，批量传输设备可用 Java 层完成。
