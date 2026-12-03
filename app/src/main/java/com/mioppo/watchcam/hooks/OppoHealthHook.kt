package com.mioppo.watchcam.hooks

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.ParcelFileDescriptor
import com.mioppo.watchcam.bridge.OppoWatchCameraSession
import com.mioppo.watchcam.proto.WatchAgentProtocol
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * Hooks OPPO Health (com.heytap.health):
 * 1. Forces DMProto$RtosCameraSupport$Builder.setSupport(1) so OPPO Watch unlocks camera preview
 *    on non-ColorOS / Xiaomi phones (bypasses ColorOS >= 16.0 & com.oplus.camera meta-data checks).
 * 2. Bypasses OAF AuthenticationManager.check() for our bridge / embedded OAF clients.
 * 3. Hooks concrete OAF BaseSocket.handleIncomingData(int, Bundle) & handleConnectionLoss(long, int)
 *    to intercept channel 104 control packets and bridge to OppoWatchCameraSession <-> Xiaomi Camera RCS.
 */
object OppoHealthHook {

    private const val TAG = "MiOppoBridge-OppoHealth"

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var activeSession: OppoWatchCameraSession? = null

    fun init(lpparam: XC_LoadPackage.LoadPackageParam) {
        XposedBridge.log("$TAG: Hooking ${lpparam.packageName} (process=${lpparam.processName})")

        hookApplicationContext(lpparam.classLoader)
        hookRtosCameraSupportUnlock(lpparam.classLoader)
        hookOafAuthenticationBypass(lpparam.classLoader)
        hookOafCameraTraffic(lpparam.classLoader)
        hookOafIndicationDiagnostics(lpparam.classLoader)
    }

    private fun hookApplicationContext(cl: ClassLoader) {
        try {
            XposedHelpers.findAndHookMethod(
                "android.app.Application",
                cl,
                "onCreate",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        appContext = param.thisObject as? Context
                    }
                }
            )
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: Application.onCreate hook failed: ${t.message}")
        }
    }

    /**
     * Unobfuscated Protobuf hook:
     * DMProto$RtosCameraSupport$Builder.setSupport(int) -> always force 1 (supported).
     * Survives R8 obfuscation across OPPO Health updates.
     */
    private fun hookRtosCameraSupportUnlock(cl: ClassLoader) {
        try {
            val builderClass = XposedHelpers.findClass(
                "com.heytap.health.protocol.dm.DMProto\$RtosCameraSupport\$Builder",
                cl
            )
            XposedHelpers.findAndHookMethod(
                builderClass,
                "setSupport",
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val orig = param.args[0] as Int
                        XposedBridge.log("$TAG: RtosCameraSupport.setSupport($orig) -> forcing 1 (CMD=172)")
                        param.args[0] = 1
                    }
                }
            )
            XposedBridge.log("$TAG: Hooked DMProto\$RtosCameraSupport\$Builder.setSupport")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: RtosCameraSupport hook failed: ${t.message}")
        }
    }

    /**
     * Allows our Xposed module / bridge to pass OAF AuthenticationManager.check().
     */
    private fun hookOafAuthenticationBypass(cl: ClassLoader) {
        try {
            val authClass = XposedHelpers.findClassIfExists(
                "com.heytap.accessory.authcode.AuthenticationManager",
                cl
            ) ?: return
            XposedBridge.hookAllMethods(
                authClass,
                "check",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        param.result = 0
                    }
                }
            )
            XposedBridge.log("$TAG: Hooked AuthenticationManager.check -> 0")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: AuthenticationManager hook failed: ${t.message}")
        }
    }

    /**
     * Hooks concrete BaseSocket.handleIncomingData(int, Bundle) & handleConnectionLoss(long, int)
     * (BaseSocket.onReceive / onServiceConnectionLost are abstract and cannot be hooked directly).
     */
    private fun hookOafCameraTraffic(cl: ClassLoader) {
        try {
            val baseSocketClass = XposedHelpers.findClassIfExists(
                "com.heytap.accessory.BaseSocket",
                cl
            ) ?: return

            XposedHelpers.findAndHookMethod(
                baseSocketClass,
                "handleIncomingData",
                Int::class.javaPrimitiveType,
                Bundle::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val chId = param.args[0] as? Int ?: return
                        if (chId != WatchAgentProtocol.CHANNEL_CONTROL) return
                        val bundle = param.args[1] as? Bundle ?: return
                        val raw = bundle.getByteArray("com.heytap.accessory.adapter.extra.READ_BYTES") ?: return
                        val length = bundle.getInt("com.heytap.accessory.adapter.extra.READ_LENGHT", raw.size)
                        val offset = bundle.getInt("com.heytap.accessory.adapter.extra.READ_OFFSET", 0)
                        if (length <= 0 || offset < 0 || offset + length > raw.size) return
                        val data = raw.copyOfRange(offset, offset + length)

                        val socketObj = param.thisObject
                        val ctx = appContext ?: return
                        val session = activeSession ?: OppoWatchCameraSession(
                            context = ctx,
                            hostClassLoader = cl,
                            sendControlBytes = { outCh, bytes ->
                                try {
                                    XposedHelpers.callMethod(socketObj, "sendUncompressed", outCh, bytes)
                                } catch (t: Throwable) {
                                    XposedBridge.log("$TAG: sendUncompressed failed: ${t.message}")
                                }
                            },
                            openOafStream = { _: ParcelFileDescriptor.AutoCloseInputStream ->
                                XposedBridge.log("$TAG: StreamTransfer pipe ready for OAF transport")
                            }
                        ).also { activeSession = it }

                        session.onWatchControlPacket(chId, data)
                    }
                }
            )

            XposedHelpers.findAndHookMethod(
                baseSocketClass,
                "handleConnectionLoss",
                Long::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        activeSession?.stop()
                        activeSession = null
                    }
                }
            )
            XposedBridge.log("$TAG: Hooked BaseSocket.handleIncomingData & handleConnectionLoss (ch=${WatchAgentProtocol.CHANNEL_CONTROL})")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: OAF BaseSocket hook failed: ${t.message}")
        }
    }

    private fun hookOafIndicationDiagnostics(cl: ClassLoader) {
        try {
            val receiverClass = XposedHelpers.findClassIfExists(
                "com.heytap.accessory.platform.ServiceConnectionIndicationReceiver",
                cl
            )
            if (receiverClass != null) {
                XposedHelpers.findAndHookMethod(
                    receiverClass,
                    "onReceive",
                    Context::class.java,
                    Intent::class.java,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val intent = param.args[1] as? Intent
                            val impl = intent?.getStringExtra("agentImplclass")
                            XposedBridge.log("$TAG: OAF ServiceConnectionIndication action=${intent?.action} impl=$impl")
                        }
                    }
                )
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: Indication diagnostic hook failed: ${t.message}")
        }
    }
}
