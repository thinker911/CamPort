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
| v0.3.3 ~ v0.3.10 | 描述符复用、FID 跳变拼帧、自动格式帧率、镜像三档与设置页留白 |
| v0.3.11 | 渲染改三缓冲，修“快速移动镜头就花”的数据竞争；镜像开关常显、自动模式置灰 |
| v0.3.12 | 批量 URB 提到 24×128KB、等时 32；诊断报告加“五、显示”段 |
| v0.3.13 | 不再抢系统 USB 授权（插线后复查）、授权只申请一次可点按重试、device_filter 补显式 VID/PID |
| v0.3.14 | 第三枚胶囊改“旋转画面”，半圆扇形四档控制条；帧率表盘校正光心 |
| v0.3.16 | 旋转重绘不再闪黑（无新帧时重画上一帧、并复用纹理）；修 YUY2 帧长度与上报尺寸不符时的数组越界崩溃 |
| v0.3.17 | 内窥镜等时 URB 32→16（修快速移动镜头卡顿卡死）；采集卡 bulk 拼帧改为固定 stride + 三连步长校验重对齐（修画面横向拉丝错位）；YUV 拆平面移出取流线程（采集卡 1080p60 少掉帧） |
| v0.3.18 | 修 0.3.17 引入的「两台设备都不出画面」：等时 URB 必须整批提交成功（不再接受只提交 1 个就开流），失败逐级降包重试并上报 errno；采集卡 payload 头长改为实测锁定（同长头 + 固定步长 3 连校验），锁不住才宽松推进并计数 |
| v0.3.19 | 采集诊断版：每秒无条件打一行采集态（isoPkts/isoKB/eofs/aligned/pending/dropPend/hdr/loose/resync/subErr），等时长时间不出帧会自动放宽 EOF 约束出画面，bulk 锁不住对齐时宽松推进 |
| v0.3.15 | 控制条改 B1：与胶囊组等宽、指针线、5° 刻度、拖动即转画面；第二枚改录像（真录像）并支持拍照落盘；帧率信息开关移入设置页；冷启动/重进自动恢复画面 |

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
