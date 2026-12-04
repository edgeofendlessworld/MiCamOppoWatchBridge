# MiCam OPPO Watch Bridge (LSPosed / libxposed API 102 模块)

将 **小米相机（`com.android.camera`）** 的实时预览、拍照、倒计时与录像控制桥接到 **OPPO 手表相机助手（`com.heytap.wearable.cameraassistant`）** 的 Xposed 模块。

> 已在 **Redmi / 小米手机（Android 16）+ 小米相机 + 欢太健康 + OPPO Watch X2** 实机验证通过。

## 功能特性

- **零手表端改造**：自动伪装 OAF 握手 `EndpointInfoParams`（`vendorId=OPPO`、`productId=PKB110`）与 CapEx `appName=com.oplus.camera`，重启欢太健康后自动解锁手表 `camera_assistant_ability = 1`，无需手表端 ADB。
- **实时预览**：通过小米相机 RCS `target_ability_level = 3`（Direct Surface）零拷贝渲染至硬件 H.264 编码器，经 OAF `StreamTransfer` 实时推流到手表。
- **远程拍照与倒计时**：支持手表端 `关闭 (0s)` / `3s` / `10s` 倒计时拍照，使用 `KEYCODE_CAMERA` 触发快门，不受手机音量键快门设置干扰。
- **拍照 / 录像模式同步与远程录屏**：手机切换拍照/录像模式时自动同步手表按钮样式；支持手表端开始/停止录像，并每秒同步录像计时器。
- **后台防崩溃 & 自动省电**：内置有界丢帧队列与管道卡死看门狗，防止手表退后台导致手机相机卡死；手表断开预览或退出时自动关闭手机端相机页面。
- **DexKit 动态适配更新**：使用 `org.luckypray:dexkit` 结合本地磁盘缓存动态定位欢太健康混淆类，并对小米相机 `RemoteControlService` 采用结构反射，减少后续 App 更新导致的失效风险。

### 已知限制（取决于手表端相机助手版本）

- **对焦**：OPPO 手表相机助手未提供点按对焦 UI 及协议指令，手机端保持自动对焦。
- **变焦（`WatchZoom`）**：OPPO Watch X2 当前内置的相机助手（`app:camera.helper.provider:1.0` 协议）**本身未实现表冠变焦及 `cmd=23` 指令**，仅支持连接预览、切换模式、拍照/倒计时、录像起停与断开流；模块侧已预留 `cmd=23`（`WatchZoom`）与 `zoomIn` / `zoomOut` 对接，供支持 v2.0 协议的手表使用。

## 架构原理

```text
小米相机 (com.android.camera)
  ├─ Hook: SystemProperties.getBoolean 放行 camera.rcs.isAuthorised.default
  ├─ Hook: RemoteControlService.onBind 动态结构反射注入欢太健康签名白名单
  ├─ Hook: Activity.onResume 注册 ACTION_CLOSE_CAMERA 广播以在断开时关闭相机
  └─ RemoteControlService (com.xiaomi.camera.REMOTE_CONTROL_SERVICE_BIND)
       └─ target_ability_level = 3 (Direct Surface 模式)
            │  codec_surface (零拷贝跨进程 BufferQueue)
            ▼
WatchH264Encoder (MediaCodec video/avc + 有界丢帧队列 + 卡死看门狗)
  └─ 输出 Annex-B H.264 + OPPO 帧头 ([0x00, 0x03, ...])
            │  ParcelFileDescriptor Pipe → OAF StreamTransfer (chunk=32768)
            ▼
欢太健康 (com.heytap.health)
  ├─ DexKit + 磁盘缓存：动态解析 OAF 混淆类（EndpointInfoParams / SDP / CapEx）
  ├─ Hook: DMProto$RtosCameraSupport$Builder.setSupport(1) 解锁 RTOS 预览 (CMD=172)
  ├─ Hook: AuthenticationManager.check() 放行 OAF 鉴权
  ├─ Hook: EndpointInfoParams & CapEx 伪装 OPPO 设备与 com.oplus.camera 服务名
  ├─ Hook: FrameworkService 动态注册 app:camera.helper.provider:1.0
  └─ Hook: BaseSocket 拦截 Channel 104 控制信令并桥接至小米相机 RCS
            │
            ▼
       OPPO 手表相机助手
```

## 安装与使用

1. 在 GitHub 仓库的 **Actions → Build Xposed Module APK** 下载最新编译产物 APK（或本地执行 `./gradlew assembleRelease`）。
2. 安装 APK 并在 **LSPosed**（需支持 libxposed API 102）中启用模块，作用域勾选：
   - **相机**（`com.android.camera`）
   - **欢太健康 / OPPO 健康**（`com.heytap.health`）
3. 强行停止并重新打开「相机」与「欢太健康」，等待手表重新连接。
4. 在手表端打开「相机助手」即可预览、拍照、设置倒计时或控制录像。
