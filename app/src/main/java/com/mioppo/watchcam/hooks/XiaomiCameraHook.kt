package com.mioppo.watchcam.hooks

import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * Hooks Xiaomi Camera (com.android.camera) so OPPO Health (com.heytap.health) and our module
 * are authorized to register with com.xiaomi.camera.rcs.service.RemoteControlService
 * and request Direct Surface preview streaming (target_ability_level >= 3).
 */
object XiaomiCameraHook {

    private const val TAG = "MiOppoBridge-MiCam"
    private const val PROP_RCS_AUTH_DEFAULT = "camera.rcs.isAuthorised.default"

    fun init(lpparam: XC_LoadPackage.LoadPackageParam) {
        XposedBridge.log("$TAG: Hooking com.android.camera")

        // 1. Force system property "camera.rcs.isAuthorised.default" -> true
        //    Used directly inside RemoteControlService$a.I() (register) to bypass certificate allow-list.
        try {
            val sysProps = XposedHelpers.findClass("android.os.SystemProperties", lpparam.classLoader)
            XposedHelpers.findAndHookMethod(
                sysProps,
                "getBoolean",
                String::class.java,
                Boolean::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (PROP_RCS_AUTH_DEFAULT == param.args[0]) {
                            param.result = true
                        }
                    }
                }
            )
            XposedBridge.log("$TAG: Hooked SystemProperties.getBoolean($PROP_RCS_AUTH_DEFAULT)")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: Failed to hook SystemProperties: ${t.message}")
        }

        // 2. Also hook Xiaomi's wrapper Lac/f;->c(String, boolean) if present (MiuiCamera 6.4)
        try {
            val propWrapper = XposedHelpers.findClassIfExists("ac.f", lpparam.classLoader)
            if (propWrapper != null) {
                XposedHelpers.findAndHookMethod(
                    propWrapper,
                    "c",
                    String::class.java,
                    Boolean::class.javaPrimitiveType,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (PROP_RCS_AUTH_DEFAULT == param.args[0]) {
                                param.result = true
                            }
                        }
                    }
                )
                XposedBridge.log("$TAG: Hooked ac.f.c($PROP_RCS_AUTH_DEFAULT)")
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: ac.f hook skipped: ${t.message}")
        }

        // 3. Log RemoteControlService.onBind for diagnostics
        try {
            val rcsClass = XposedHelpers.findClass(
                "com.xiaomi.camera.rcs.service.RemoteControlService",
                lpparam.classLoader
            )
            XposedHelpers.findAndHookMethod(
                rcsClass,
                "onBind",
                android.content.Intent::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        XposedBridge.log("$TAG: RemoteControlService.onBind(${param.args[0]})")
                    }
                }
            )
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: RemoteControlService hook failed: ${t.message}")
        }
    }
}
