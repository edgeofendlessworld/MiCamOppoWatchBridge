package com.mioppo.watchcam

import com.mioppo.watchcam.hooks.OppoHealthHook
import com.mioppo.watchcam.hooks.XiaomiCameraHook
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.callbacks.XC_LoadPackage

class MainHook : IXposedHookLoadPackage {

    companion object {
        private const val PKG_XIAOMI_CAMERA = "com.android.camera"
        private const val PKG_OPPO_HEALTH = "com.heytap.health"
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        when (lpparam.packageName) {
            PKG_XIAOMI_CAMERA -> XiaomiCameraHook.init(lpparam)
            PKG_OPPO_HEALTH -> OppoHealthHook.init(lpparam)
        }
    }
}
