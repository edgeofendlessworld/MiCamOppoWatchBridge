package com.mioppo.watchcam

import com.mioppo.watchcam.hooks.OppoHealthHook
import com.mioppo.watchcam.hooks.XiaomiCameraHook
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.io.File

class MainHook : XposedModule() {

    companion object {
        private const val TAG = "MiOppoBridge"
        private const val PKG_XIAOMI_CAMERA = "com.android.camera"
        private const val PKG_OPPO_HEALTH = "com.heytap.health"
    }

    @Volatile
    private var currentProcessName: String = "unknown"

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        super.onModuleLoaded(param)
        BridgeLog.module = this
        currentProcessName = param.processName
        BridgeLog.d(TAG, "Module loaded (API 102) in process=$currentProcessName")
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        super.onPackageReady(param)
        BridgeLog.module = this
        val appInfo = param.applicationInfo
        val apkPath = appInfo.sourceDir
        val cacheDir = appInfo.dataDir?.let { File(it, "cache") }
        when (param.packageName) {
            PKG_XIAOMI_CAMERA -> XiaomiCameraHook.init(this, param.classLoader, currentProcessName)
            PKG_OPPO_HEALTH -> OppoHealthHook.init(this, param.classLoader, currentProcessName, apkPath, cacheDir)
        }
    }
}
