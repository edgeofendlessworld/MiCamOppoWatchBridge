package com.mioppo.watchcam.hooks

import android.app.Activity
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import com.mioppo.watchcam.BridgeLog
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hooks Xiaomi Camera (com.android.camera) using libxposed API 102 so OPPO Health (com.heytap.health)
 * and our module are authorized to register with RemoteControlService and use Direct Surface streaming.
 */
object XiaomiCameraHook {

    private const val TAG = "MiOppoBridge-MiCam"
    private const val PROP_RCS_AUTH_DEFAULT = "camera.rcs.isAuthorised.default"
    const val ACTION_CLOSE_CAMERA = "com.mioppo.watchcam.ACTION_CLOSE_CAMERA"
    private val ALLOWED_PACKAGES = listOf("com.heytap.health", "com.mioppo.watchcam")

    @Volatile
    private var currentCameraActivity: WeakReference<Activity>? = null
    private val closeReceiverRegistered = AtomicBoolean(false)

    fun init(module: XposedModule, cl: ClassLoader, processName: String) {
        BridgeLog.i(TAG, "Hooking com.android.camera (process=$processName)")

        // 1. Force SystemProperties.getBoolean("camera.rcs.isAuthorised.default", ...) -> true
        try {
            val sysProps = cl.loadClass("android.os.SystemProperties")
            val getBool = sysProps.getDeclaredMethod("getBoolean", String::class.java, Boolean::class.javaPrimitiveType)
            module.hook(getBool).intercept { chain ->
                if (PROP_RCS_AUTH_DEFAULT == chain.args[0]) {
                    true
                } else {
                    chain.proceed()
                }
            }
            BridgeLog.i(TAG, "Hooked SystemProperties.getBoolean($PROP_RCS_AUTH_DEFAULT)")
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "Failed to hook SystemProperties: ${t.message}", t)
        }

        // 2. Also hook Xiaomi's wrapper ac.f.c(String, boolean) & enable xb.b.a if present (MiuiCamera 6.4)
        try {
            val debugCls = cl.loadClass("xb.b")
            val fieldA = debugCls.getDeclaredField("a").apply { isAccessible = true }
            fieldA.setBoolean(null, true)
            BridgeLog.i(TAG, "Set xb.b.a = true")
        } catch (_: Throwable) {
        }

        try {
            val propWrapper = cl.loadClass("ac.f")
            val methodC = propWrapper.getDeclaredMethod("c", String::class.java, Boolean::class.javaPrimitiveType)
            module.hook(methodC).intercept { chain ->
                if (PROP_RCS_AUTH_DEFAULT == chain.args[0]) {
                    true
                } else {
                    chain.proceed()
                }
            }
            BridgeLog.i(TAG, "Hooked ac.f.c($PROP_RCS_AUTH_DEFAULT)")
        } catch (_: ClassNotFoundException) {
            // Different MiuiCamera version
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "ac.f hook skipped: ${t.message}")
        }

        // 3. Inject com.heytap.health signing certs directly into RemoteControlService.f whitelist
        //    so RemoteControlService$a.I() authorizes it even on release builds where xb.b.a is false.
        try {
            val rcsClass = cl.loadClass("com.xiaomi.camera.rcs.service.RemoteControlService")
            val onBind = rcsClass.getDeclaredMethod("onBind", Intent::class.java)
            module.hook(onBind).intercept { chain ->
                BridgeLog.i(TAG, "RemoteControlService.onBind(${chain.args[0]})")
                injectAllowedCerts(rcsClass, chain.thisObject)
                chain.proceed()
            }
            BridgeLog.i(TAG, "Hooked RemoteControlService.onBind for cert whitelist injection")
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "RemoteControlService hook failed: ${t.message}")
        }

        // 4. Track main Camera Activity & close it on ACTION_CLOSE_CAMERA when watch disconnects/backgrounds
        if (processName == "com.android.camera") {
            hookCameraActivityClose(module)
        }
    }

    private fun hookCameraActivityClose(module: XposedModule) {
        try {
            val onResume = Activity::class.java.getDeclaredMethod("onResume")
            module.hook(onResume).intercept { chain ->
                val res = chain.proceed()
                val act = chain.thisObject as? Activity
                if (act != null) {
                    currentCameraActivity = WeakReference(act)
                    if (closeReceiverRegistered.compareAndSet(false, true)) {
                        try {
                            val appCtx = act.applicationContext
                            val receiver = object : BroadcastReceiver() {
                                override fun onReceive(context: Context?, intent: Intent?) {
                                    val target = currentCameraActivity?.get()
                                    if (target != null && !target.isFinishing && !target.isDestroyed) {
                                        BridgeLog.i(TAG, "Received ACTION_CLOSE_CAMERA -> finishing ${target.javaClass.simpleName}")
                                        target.runOnUiThread {
                                            try {
                                                target.finishAndRemoveTask()
                                            } catch (_: Throwable) {
                                                target.finish()
                                            }
                                        }
                                    }
                                }
                            }
                            val filter = IntentFilter(ACTION_CLOSE_CAMERA)
                            if (Build.VERSION.SDK_INT >= 33) {
                                appCtx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
                            } else {
                                @Suppress("DEPRECATION")
                                appCtx.registerReceiver(receiver, filter)
                            }
                            BridgeLog.i(TAG, "Registered ACTION_CLOSE_CAMERA receiver in com.android.camera")
                        } catch (t: Throwable) {
                            closeReceiverRegistered.set(false)
                            BridgeLog.e(TAG, "Failed to register close receiver: ${t.message}")
                        }
                    }
                }
                res
            }
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "hookCameraActivityClose failed: ${t.message}")
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun injectAllowedCerts(rcsClass: Class<*>, serviceObj: Any?) {
        val service = serviceObj as? Service ?: return
        try {
            val certMethod = rcsClass.getDeclaredMethod("e", Context::class.java, String::class.java)
                .apply { isAccessible = true }
            val whitelistField = rcsClass.getDeclaredField("f").apply { isAccessible = true }
            val whitelist = whitelistField.get(service) as? MutableSet<String> ?: return
            var added = 0
            for (pkg in ALLOWED_PACKAGES) {
                val certs = certMethod.invoke(null, service.baseContext, pkg) as? Set<String>
                if (!certs.isNullOrEmpty()) {
                    whitelist.addAll(certs)
                    added += certs.size
                }
            }
            BridgeLog.i(TAG, "Injected $added signing certs into RemoteControlService.f (total=${whitelist.size})")
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "injectAllowedCerts failed: ${t.message}", t)
        }
    }
}
