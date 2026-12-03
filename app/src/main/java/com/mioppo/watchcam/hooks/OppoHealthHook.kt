package com.mioppo.watchcam.hooks

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.ParcelFileDescriptor
import com.mioppo.watchcam.BridgeLog
import com.mioppo.watchcam.bridge.OppoWatchCameraSession
import com.mioppo.watchcam.proto.WatchAgentProtocol
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Modifier

/**
 * Hooks OPPO Health (com.heytap.health) using libxposed API 102:
 * 1. Forces DMProto$RtosCameraSupport$Builder.setSupport(1) (CMD=172) to unlock OPPO Watch camera preview.
 * 2. Bypasses OAF AuthenticationManager.check() -> 0.
 * 3. Hooks concrete OAF BaseSocket.handleIncomingData / handleConnectionLoss (channel 104).
 * 4. Hooks OAF FrameworkService, SdkWrapper, and sdp.service.b to monitor/intercept
 *    app:camera.helper.provider:2.0 discovery & connection requests in :transport / main processes.
 */
object OppoHealthHook {

    private const val TAG = "MiOppoBridge-OppoHealth"

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var activeSession: OppoWatchCameraSession? = null

    fun init(module: XposedModule, cl: ClassLoader, processName: String) {
        BridgeLog.i(TAG, "Hooking com.heytap.health (process=$processName)")

        hookApplicationContext(module, cl)
        hookRtosCameraSupportUnlock(module, cl)
        hookOafAuthenticationBypass(module, cl)
        hookOafBaseSocket(module, cl)
        hookOafFrameworkAndSdp(module, cl)
    }

    private fun loadClassOrNull(cl: ClassLoader, name: String): Class<*>? {
        return try {
            cl.loadClass(name)
        } catch (_: Throwable) {
            null
        }
    }

    private fun hookApplicationContext(module: XposedModule, cl: ClassLoader) {
        try {
            val onCreate = Application::class.java.getDeclaredMethod("onCreate")
            module.hook(onCreate).intercept { chain ->
                val res = chain.proceed()
                appContext = chain.thisObject as? Context
                res
            }
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "Application.onCreate hook failed: ${t.message}")
        }
    }

    private fun hookRtosCameraSupportUnlock(module: XposedModule, cl: ClassLoader) {
        try {
            val builderClass = loadClassOrNull(
                cl,
                "com.heytap.health.protocol.dm.DMProto\$RtosCameraSupport\$Builder"
            ) ?: return
            val setSupport = builderClass.getDeclaredMethod("setSupport", Int::class.javaPrimitiveType)
            module.hook(setSupport).intercept { chain ->
                val orig = chain.args[0] as? Int ?: 0
                BridgeLog.i(TAG, "RtosCameraSupport.setSupport($orig) -> forcing 1 (CMD=172)")
                chain.proceed(arrayOf<Any?>(1))
            }
            BridgeLog.i(TAG, "Hooked DMProto\$RtosCameraSupport\$Builder.setSupport")
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "RtosCameraSupport hook failed: ${t.message}")
        }
    }

    private fun hookOafAuthenticationBypass(module: XposedModule, cl: ClassLoader) {
        try {
            val authClass = loadClassOrNull(
                cl,
                "com.heytap.accessory.authcode.AuthenticationManager"
            ) ?: return
            var count = 0
            for (m in authClass.declaredMethods) {
                if (m.name == "check" && !Modifier.isAbstract(m.modifiers)) {
                    module.hook(m).intercept { 0 }
                    count++
                }
            }
            BridgeLog.i(TAG, "Hooked AuthenticationManager.check ($count methods) -> 0")
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "AuthenticationManager hook failed: ${t.message}")
        }
    }

    private fun hookOafBaseSocket(module: XposedModule, cl: ClassLoader) {
        try {
            val baseSocketClass = loadClassOrNull(cl, "com.heytap.accessory.BaseSocket") ?: return

            val handleIncoming = baseSocketClass.getDeclaredMethod(
                "handleIncomingData",
                Int::class.javaPrimitiveType,
                Bundle::class.java
            )
            module.hook(handleIncoming).intercept { chain ->
                val chId = chain.args[0] as? Int ?: -1
                if (chId == WatchAgentProtocol.CHANNEL_CONTROL) {
                    val bundle = chain.args[1] as? Bundle
                    val raw = bundle?.getByteArray("com.heytap.accessory.adapter.extra.READ_BYTES")
                    if (bundle != null && raw != null) {
                        val length = bundle.getInt("com.heytap.accessory.adapter.extra.READ_LENGHT", raw.size)
                        val offset = bundle.getInt("com.heytap.accessory.adapter.extra.READ_OFFSET", 0)
                        if (length > 0 && offset >= 0 && offset + length <= raw.size) {
                            val data = raw.copyOfRange(offset, offset + length)
                            val socketObj = chain.thisObject
                            val ctx = appContext
                            if (socketObj != null && ctx != null) {
                                val sendMethod = baseSocketClass.getMethod(
                                    "sendUncompressed",
                                    Int::class.javaPrimitiveType,
                                    ByteArray::class.java
                                )
                                val session = activeSession ?: OppoWatchCameraSession(
                                    context = ctx,
                                    hostClassLoader = cl,
                                    sendControlBytes = { outCh, bytes ->
                                        try {
                                            sendMethod.invoke(socketObj, outCh, bytes)
                                        } catch (t: Throwable) {
                                            BridgeLog.e(TAG, "sendUncompressed failed: ${t.message}")
                                        }
                                    },
                                    openOafStream = { _: ParcelFileDescriptor.AutoCloseInputStream ->
                                        BridgeLog.i(TAG, "StreamTransfer pipe ready for OAF transport")
                                    }
                                ).also { activeSession = it }
                                session.onWatchControlPacket(chId, data)
                            }
                        }
                    }
                }
                chain.proceed()
            }

            val handleLoss = baseSocketClass.getDeclaredMethod(
                "handleConnectionLoss",
                Long::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            )
            module.hook(handleLoss).intercept { chain ->
                val res = chain.proceed()
                activeSession?.stop()
                activeSession = null
                res
            }
            BridgeLog.i(TAG, "Hooked BaseSocket.handleIncomingData & handleConnectionLoss (ch=${WatchAgentProtocol.CHANNEL_CONTROL})")
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "OAF BaseSocket hook failed: ${t.message}", t)
        }
    }

    /**
     * Hooks OAF server-side FrameworkService, SdkWrapper, and SDP registry (sdp.service.b)
     * so we can trace and intercept incoming watch requests for app:camera.helper.provider:2.0
     * even when com.oplus.camera is not installed on the phone.
     */
    private fun hookOafFrameworkAndSdp(module: XposedModule, cl: ClassLoader) {
        // 1. FrameworkService.addLocalServiceRecord
        try {
            val fwkClass = loadClassOrNull(cl, "com.heytap.accessory.platform.services.FrameworkService")
            if (fwkClass != null) {
                for (m in fwkClass.declaredMethods) {
                    if (m.name == "addLocalServiceRecord" && !Modifier.isAbstract(m.modifiers)) {
                        module.hook(m).intercept { chain ->
                            val desc = chain.args.firstOrNull()
                            BridgeLog.i(TAG, "FrameworkService.addLocalServiceRecord($desc)")
                            chain.proceed()
                        }
                    }
                }
                BridgeLog.i(TAG, "Hooked FrameworkService.addLocalServiceRecord")
            }
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "FrameworkService hook failed: ${t.message}")
        }

        // 2. SdkWrapper (dispatches SERVICE_CONNECTION_REQUESTED)
        try {
            val sdkWrapper = loadClassOrNull(cl, "com.heytap.accessory.sdk.SdkWrapper")
            if (sdkWrapper != null) {
                for (m in sdkWrapper.declaredMethods) {
                    if (m.name == "a" && !Modifier.isAbstract(m.modifiers) &&
                        m.parameterTypes.any { it == String::class.java }
                    ) {
                        module.hook(m).intercept { chain ->
                            val strArgs = chain.args.filterIsInstance<String>()
                            if (strArgs.any { it.contains("camera", ignoreCase = true) || it.contains("WatchAgent", ignoreCase = true) }) {
                                BridgeLog.i(TAG, "SdkWrapper.a(${chain.args.joinToString()})")
                            }
                            chain.proceed()
                        }
                    }
                }
                BridgeLog.i(TAG, "Hooked SdkWrapper camera connection trace")
            }
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "SdkWrapper hook failed: ${t.message}")
        }

        // 3. ServiceConnectionIndicationReceiver.onReceive
        try {
            val receiverClass = loadClassOrNull(
                cl,
                "com.heytap.accessory.platform.ServiceConnectionIndicationReceiver"
            )
            if (receiverClass != null) {
                val onReceive = receiverClass.getDeclaredMethod("onReceive", Context::class.java, Intent::class.java)
                module.hook(onReceive).intercept { chain ->
                    val intent = chain.args[1] as? Intent
                    val impl = intent?.getStringExtra("agentImplclass")
                    BridgeLog.i(TAG, "OAF ServiceConnectionIndication action=${intent?.action} impl=$impl")
                    chain.proceed()
                }
                BridgeLog.i(TAG, "Hooked ServiceConnectionIndicationReceiver.onReceive")
            }
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "ServiceConnectionIndicationReceiver hook failed: ${t.message}")
        }
    }
}
