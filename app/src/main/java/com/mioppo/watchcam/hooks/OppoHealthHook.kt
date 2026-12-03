package com.mioppo.watchcam.hooks

import android.content.Context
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
 * 3. Intercepts OAF camera provider traffic (app:camera.helper.provider:2.0, ch 104 & StreamTransfer)
 *    and routes it to OppoWatchCameraSession <-> Xiaomi Camera RCS.
 */
object OppoHealthHook {

    private const val TAG = "MiOppoBridge-OppoHealth"

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var activeSession: OppoWatchCameraSession? = null

    fun init(lpparam: XC_LoadPackage.LoadPackageParam) {
        XposedBridge.log("$TAG: Hooking com.heytap.health")

        hookApplicationContext(lpparam.classLoader)
        hookRtosCameraSupportUnlock(lpparam.classLoader)
        hookOafAuthenticationBypass(lpparam.classLoader)
        hookOafCameraTraffic(lpparam.classLoader)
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
     * This survives R8 obfuscation across OPPO Health updates.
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
                        if (orig != 1) {
                            XposedBridge.log("$TAG: Overriding RtosCameraSupport $orig -> 1 (CMD=172)")
                            param.args[0] = 1
                        }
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
     * Hooks OAF BaseSocket.onReceive / onServiceConnectionLost so if a Watch Camera socket
     * (channel 104) is established on OAF, control packets are bridged to OppoWatchCameraSession.
     */
    private fun hookOafCameraTraffic(cl: ClassLoader) {
        try {
            val baseSocketClass = XposedHelpers.findClassIfExists(
                "com.heytap.accessory.BaseSocket",
                cl
            ) ?: return

            XposedBridge.hookAllMethods(
                baseSocketClass,
                "onReceive",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (param.args.size < 2) return
                        val chId = param.args[0] as? Int ?: return
                        val data = param.args[1] as? ByteArray ?: return
                        if (chId != WatchAgentProtocol.CHANNEL_CONTROL) return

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

            XposedBridge.hookAllMethods(
                baseSocketClass,
                "onServiceConnectionLost",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        activeSession?.stop()
                        activeSession = null
                    }
                }
            )
            XposedBridge.log("$TAG: Hooked OAF BaseSocket control channel (${WatchAgentProtocol.CHANNEL_CONTROL})")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: OAF BaseSocket hook failed: ${t.message}")
        }
    }
}
