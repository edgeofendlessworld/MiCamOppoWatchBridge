# MiCam OPPO Watch Bridge (Xposed / LSPosed 模块)

将 **小米相机（`com.android.camera`）** 的实时预览通道桥接到 **OPPO 手表拍照助手（`app:camera.helper.provider:2.0`）** 的 Xposed 模块。

## 架构原理

```text
小米相机 (com.android.camera)
  ├─ Hook: SystemProperties / ac.f 放行 camera.rcs.isAuthorised.default
  └─ RemoteControlService (com.xiaomi.camera.REMOTE_CONTROL_SERVICE_BIND)
       └─ target_ability_level = 3 (Direct Surface 模式)
            │  codec_surface (零拷贝跨进程 BufferQueue)
            ▼
WatchH264Encoder (MediaCodec video/avc)
  └─ 输出 Annex-B H.264 + OPPO 帧头 ([0x00, 0x03, zoom(4B), ptsUs(8B), len(4B), nal...])
            │  ParcelFileDescriptor Pipe → OAF StreamTransfer (chunk=32768)
            ▼
OPPO 健康 (com.heytap.health)
  ├─ Hook: DMProto$RtosCameraSupport$Builder.setSupport(1) 强制解锁 RTOS 预览能力 (CMD=172)
  ├─ Hook: AuthenticationManager.check() 放行 OAF 鉴权
  └─ OAF Channel 104 (WatchAgentProto 控制信令) & StreamTransfer (H.264 预览流)
            │
            ▼
       OPPO 手表拍照助手
```

## 使用方式

1. 推送代码到 GitHub，在 **Actions → Build Xposed Module APK** 中下载编译产物 APK。
2. 安装 APK 并在 **LSPosed** 中启用模块，作用域勾选：
   - **相机** (`com.android.camera`)
   - **OPPO 健康** (`com.heytap.health`)
3. 重启「相机」与「OPPO 健康」后重新连接 OPPO 手表。
