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
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hooks OPPO Health (com.heytap.health) using libxposed API 102:
 * 1. Forces DMProto$RtosCameraSupport$Builder.setSupport(1) (CMD=172) to unlock RTOS watch preview.
 * 2. Dynamically registers app:camera.helper.provider:2.0 (channels 104 & 110) into OAF's local SDP DB
 *    via FrameworkService.registerServiceProfileDynamic("com.heytap.health", xmlBytes) because on
 *    non-OPPO phones OAF runs in AAR mode ("use aar mode, just need register itself") and com.oplus.camera
 *    is absent.
 * 3. Captures (BaseJobAgent, PeerAgent) when the watch connects, and bridges channel 104 control packets
 *    + OAF StreamTransfer H.264 video stream directly to Xiaomi Camera RCS Direct Surface.
 */
object OppoHealthHook {

    private const val TAG = "MiOppoBridge-OppoHealth"

    // Reuse an existing BaseJobAgent class inside com.heytap.health so OAF's Class.forName &
    // BaseJobAgent.requestAgent succeed natively without needing com.oplus.camera installed.
    private const val HOST_AGENT_IMPL = "com.heytap.health.watch.oaf.ScreenShotAgent"

    private const val CAMERA_PROVIDER_XML = """<?xml version="1.0" encoding="utf-8"?>
<resources>
    <provider connectionType="BT|BLE|WIFI" impl="$HOST_AGENT_IMPL" limit="ANY" name="com.oplus.camera" timeout="10" urn="app:camera.helper.provider:1.0">
        <channel id="104" priority="low" reliability="disable" />
        <channel id="110" priority="low" reliability="disable" />
    </provider>
</resources>"""

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var activeSession: OppoWatchCameraSession? = null

    @Volatile
    private var activeCameraSocket: Any? = null

    @Volatile
    private var lastCameraAgent: Any? = null

    @Volatile
    private var lastCameraPeer: Any? = null

    // Maps URN ("app:camera.helper.provider:1.0" / "2.0") -> OAF SDP numeric agentId string
    private val cameraAgentIds = ConcurrentHashMap<String, String>()

    // Cached FrameworkServiceDescription for app:camera.helper.provider so SDP.a(pkg, ScreenShotAgent)
    // returns the camera agentId (instead of wear:systemui.screenshot) during active camera sessions
    @Volatile
    private var cameraServiceDesc: Any? = null

    @Volatile
    private var cameraSessionActive: Boolean = false

    // Active camera agentId used by StreamTransfer when invoked on our borrowed ScreenShotAgent
    private val activeStreamAgentId = ThreadLocal<String?>()

    private val profileRegistered = AtomicBoolean(false)

    fun init(module: XposedModule, cl: ClassLoader, processName: String) {
        BridgeLog.i(TAG, "Hooking com.heytap.health (process=$processName)")

        hookApplicationContext(module, cl)
        hookRtosCameraSupportUnlock(module, cl)
        hookOafAuthenticationBypass(module, cl)
        hookOafEndpointVendorId(module, cl)
        hookOafCapexCameraAppName(module, cl)
        hookOafDynamicCameraProfileRegistration(module, cl)
        hookOafSdpDiagnostics(module, cl)
        hookOafBaseJobAgentAndSocket(module, cl)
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

    /**
     * Spoofs OAF handshake EndpointInfoParams.mVendorId ("Xiaomi" -> "OPPO") and
     * mProductId (e.g. "23113RKC6C" -> "PKB110") so OPPO Watch X2's DeviceManager
     * AbilityManager.queryAbilityFromInternet(productId) succeeds and automatically sets
     * Settings.Global.camera_assistant_ability = 1 on every connect/restart.
     */
    private fun hookOafEndpointVendorId(module: XposedModule, cl: ClassLoader) {
        try {
            val endpointCls = loadClassOrNull(cl, "com.heytap.accessory.sdp.endpoint.d")
            if (endpointCls != null) {
                val setVendorId = endpointCls.getDeclaredMethod("e", String::class.java)
                module.hook(setVendorId).intercept { chain ->
                    val orig = chain.args[0] as? String
                    if (orig != null && !orig.equals("OPPO", ignoreCase = true) && !orig.equals("OPLUS", ignoreCase = true)) {
                        BridgeLog.i(TAG, "EndpointInfoParams.setVendorId($orig -> OPPO)")
                        return@intercept chain.proceed(arrayOf<Any?>("OPPO"))
                    }
                    chain.proceed()
                }
                val setProductId = endpointCls.getDeclaredMethod("d", String::class.java)
                module.hook(setProductId).intercept { chain ->
                    val orig = chain.args[0] as? String
                    if (!orig.isNullOrEmpty() && !orig.equals("PKB110", ignoreCase = true)) {
                        BridgeLog.i(TAG, "EndpointInfoParams.setProductId($orig -> PKB110)")
                        return@intercept chain.proceed(arrayOf<Any?>("PKB110"))
                    }
                    chain.proceed()
                }
                BridgeLog.i(TAG, "Hooked sdp.endpoint.d vendorId->OPPO & productId->PKB110")
            }
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "EndpointInfoParams hook failed: ${t.message}")
        }
    }

    /**
     * Watch DeviceManager's AbilityManager.findSupport() checks:
     *   sp.getId().equals("app:camera.helper.provider") &&
     *   (sp.getName().equals("com.oppo.camera") || sp.getName().equals("com.oplus.camera"))
     * In OAF CapEx, sp.getName() comes from the outgoing ALE record's appName field.
     * Split app:camera.helper.provider into its own ALE record with appName="com.oplus.camera"
     * right before CapEx response / incremental update serialization.
     */
    @Suppress("UNCHECKED_CAST")
    private fun hookOafCapexCameraAppName(module: XposedModule, cl: ClassLoader) {
        try {
            val protoD = loadClassOrNull(cl, "com.heytap.accessory.sdp.service.protocol.d") ?: return
            val protoB = loadClassOrNull(cl, "com.heytap.accessory.sdp.service.protocol.b")
            val protoC = loadClassOrNull(cl, "com.heytap.accessory.sdp.service.protocol.c")
            val bAppCls = loadClassOrNull(cl, "com.heytap.accessory.sdp.service.protocol.b\$a")
            val cAppCls = loadClassOrNull(cl, "com.heytap.accessory.sdp.service.protocol.c\$a")

            for (m in protoD.declaredMethods) {
                if (Modifier.isAbstract(m.modifiers)) continue
                val pts = m.parameterTypes
                if (m.name == "b" && pts.size == 3 && protoB != null && bAppCls != null && pts[2] == protoB) {
                    module.hook(m).intercept { chain ->
                        splitCameraRecordForCapex(chain.args[2], protoB, bAppCls, isIncremental = false)
                        chain.proceed()
                    }
                    BridgeLog.i(TAG, "Hooked sdp.service.protocol.d.b(long,long,b) for CapEx appName=com.oplus.camera")
                } else if (m.name == "a" && pts.size == 3 && protoC != null && cAppCls != null && pts[2] == protoC) {
                    module.hook(m).intercept { chain ->
                        splitCameraRecordForCapex(chain.args[2], protoC, cAppCls, isIncremental = true)
                        chain.proceed()
                    }
                    BridgeLog.i(TAG, "Hooked sdp.service.protocol.d.a(long,long,c) for CapEx incr appName=com.oplus.camera")
                }
            }
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "CapEx appName hook failed: ${t.message}", t)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun splitCameraRecordForCapex(
        paramsObj: Any?,
        paramsCls: Class<*>,
        appRecordCls: Class<*>,
        isIncremental: Boolean
    ) {
        if (paramsObj == null) return
        try {
            val listField = paramsCls.getDeclaredField("a").apply { isAccessible = true }
            val countField = paramsCls.getDeclaredField(if (isIncremental) "d" else "e").apply { isAccessible = true }
            val records = listField.get(paramsObj) as? MutableList<Any> ?: return

            val appNameField = appRecordCls.getDeclaredField("a").apply { isAccessible = true }
            val appHashField = appRecordCls.getDeclaredField("b").apply { isAccessible = true }
            val agentsField = appRecordCls.getDeclaredField("c").apply { isAccessible = true }
            val updateTypeField = if (isIncremental) {
                appRecordCls.getDeclaredField("d").apply { isAccessible = true }
            } else null

            val toAdd = ArrayList<Any>()
            for (rec in records) {
                val appName = appNameField.get(rec) as? String ?: continue
                if (appName == "com.oplus.camera" || appName == "com.oppo.camera") continue
                val agents = agentsField.get(rec) as? MutableList<Any> ?: continue
                val camAgents = ArrayList<Any>()
                val iter = agents.iterator()
                while (iter.hasNext()) {
                    val ag = iter.next()
                    val profileId = runCatching {
                        ag.javaClass.getDeclaredField("d").apply { isAccessible = true }.get(ag) as? String
                    }.getOrNull()
                    if (profileId == "app:camera.helper.provider") {
                        camAgents.add(ag)
                        iter.remove()
                    }
                }
                if (camAgents.isNotEmpty()) {
                    val ctor = appRecordCls.getDeclaredConstructor().apply { isAccessible = true }
                    val newRec = ctor.newInstance()
                    appNameField.set(newRec, "com.oplus.camera")
                    appHashField.set(newRec, appHashField.get(rec))
                    agentsField.set(newRec, camAgents)
                    if (updateTypeField != null) {
                        updateTypeField.set(newRec, updateTypeField.get(rec))
                    }
                    toAdd.add(newRec)
                }
            }
            if (toAdd.isNotEmpty()) {
                records.addAll(toAdd)
                countField.setInt(paramsObj, records.size)
                BridgeLog.i(TAG, "CapEx(incr=$isIncremental): exposed app:camera.helper.provider under appName=com.oplus.camera (records=${records.size})")
            }
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "splitCameraRecordForCapex failed: ${t.message}", t)
        }
    }

    /**
     * Dynamically injects app:camera.helper.provider:2.0 into OPPO Health's embedded OAF SDP DB
     * right after FrameworkService.startRegisteredApps(Context) runs.
     */
    private fun hookOafDynamicCameraProfileRegistration(module: XposedModule, cl: ClassLoader) {
        try {
            val fwkClass = loadClassOrNull(cl, "com.heytap.accessory.platform.services.FrameworkService") ?: return
            val startApps = fwkClass.getDeclaredMethod("startRegisteredApps", Context::class.java)
            val registerDynamic = fwkClass.getDeclaredMethod(
                "registerServiceProfileDynamic",
                String::class.java,
                ByteArray::class.java
            ).apply { isAccessible = true }

            module.hook(startApps).intercept { chain ->
                val res = chain.proceed()
                if (profileRegistered.compareAndSet(false, true)) {
                    try {
                        val xmlBytes = CAMERA_PROVIDER_XML.toByteArray(StandardCharsets.UTF_8)
                        val ok = registerDynamic.invoke(null, "com.heytap.health", xmlBytes)
                        refreshCameraAgentIds(cl)
                        BridgeLog.i(TAG, "Registered camera provider profiles -> ok=$ok, cameraAgentIds=$cameraAgentIds")
                    } catch (t: Throwable) {
                        profileRegistered.set(false)
                        BridgeLog.e(TAG, "registerServiceProfileDynamic failed: ${t.message}", t)
                    }
                }
                res
            }
            BridgeLog.i(TAG, "Hooked FrameworkService.startRegisteredApps for dynamic camera profile injection")

            // Also capture agentId directly whenever FrameworkService.addLocalServiceRecord saves a camera profile
            for (m in fwkClass.declaredMethods) {
                if (m.name == "addLocalServiceRecord" && !Modifier.isAbstract(m.modifiers)) {
                    module.hook(m).intercept { chain ->
                        val ret = chain.proceed()
                        extractCameraAgentIdFromDesc(ret)
                        ret
                    }
                }
            }
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "FrameworkService dynamic registration hook failed: ${t.message}", t)
        }
    }

    private fun extractCameraAgentIdFromDesc(desc: Any?) {
        if (desc == null) return
        val str = desc.toString()
        if (!str.contains("camera.helper", ignoreCase = true)) return
        try {
            // FrameworkServiceDescription fields: b = agentId (String), n = profileId (String)
            val cls = desc.javaClass
            val agentId = runCatching {
                cls.getDeclaredField("b").apply { isAccessible = true }.get(desc) as? String
            }.getOrNull()
            val profileId = runCatching {
                cls.getDeclaredField("n").apply { isAccessible = true }.get(desc) as? String
            }.getOrNull()
            if (!agentId.isNullOrEmpty() && !profileId.isNullOrEmpty()) {
                cameraAgentIds[profileId] = agentId
                cameraServiceDesc = desc
                BridgeLog.i(TAG, "Captured camera SDP desc: $profileId -> agentId=$agentId ($str)")
                return
            }
        } catch (_: Throwable) {
        }
        val regex = Regex("""agentId=([^,}]+).*profileId=([^,}]+)""")
        val match = regex.find(str)
        if (match != null) {
            val agentId = match.groupValues[1].trim()
            val profileId = match.groupValues[2].trim()
            if (agentId.isNotEmpty() && profileId.isNotEmpty()) {
                cameraAgentIds[profileId] = agentId
                cameraServiceDesc = desc
                BridgeLog.i(TAG, "Captured camera SDP desc (regex): $profileId -> agentId=$agentId")
            }
        }
    }

    private fun refreshCameraAgentIds(cl: ClassLoader) {
        try {
            val sdpClass = loadClassOrNull(cl, "com.heytap.accessory.sdp.service.b") ?: return
            val sdpInstance = sdpClass.getDeclaredMethod("g").apply { isAccessible = true }.invoke(null) ?: return
            val allDescs = runCatching {
                sdpClass.getDeclaredMethod("j").apply { isAccessible = true }.invoke(sdpInstance) as? List<*>
            }.getOrNull() ?: runCatching {
                sdpClass.getDeclaredMethod("a", String::class.java).apply { isAccessible = true }
                    .invoke(sdpInstance, "com.heytap.health") as? List<*>
            }.getOrNull() ?: return
            for (desc in allDescs) {
                extractCameraAgentIdFromDesc(desc)
            }
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "refreshCameraAgentIds failed: ${t.message}")
        }
    }

    private fun resolveCameraAgentId(cl: ClassLoader, peer: Any?): String? {
        if (cameraAgentIds.isEmpty()) {
            refreshCameraAgentIds(cl)
        }
        val peerStr = peer?.toString() ?: ""
        if (peerStr.contains("Profile Version:2.0")) {
            cameraAgentIds["app:camera.helper.provider:2.0"]?.let { return it }
        }
        return cameraAgentIds["app:camera.helper.provider:1.0"]
            ?: cameraAgentIds["app:camera.helper.provider:2.0"]
            ?: cameraAgentIds.values.firstOrNull()
    }

    /**
     * Traces OAF SDP queries from OPPO Watch X2 and phone info sync so we can see
     * the exact URN / capability the watch checks when opening Camera Assistant.
     */
    private fun hookOafSdpDiagnostics(module: XposedModule, cl: ClassLoader) {
        try {
            val sdpClass = loadClassOrNull(cl, "com.heytap.accessory.sdp.service.b")
            if (sdpClass != null) {
                for (m in sdpClass.declaredMethods) {
                    if (Modifier.isAbstract(m.modifiers)) continue
                    if ((m.name == "a" || m.name == "b") &&
                        m.parameterTypes.any { it == String::class.java }
                    ) {
                        module.hook(m).intercept { chain ->
                            val strArgs = chain.args.filterIsInstance<String>()
                            if (cameraSessionActive &&
                                m.name == "a" &&
                                m.parameterTypes.size == 2 &&
                                m.parameterTypes[0] == String::class.java &&
                                m.parameterTypes[1] == String::class.java &&
                                chain.args.getOrNull(1) == HOST_AGENT_IMPL
                            ) {
                                val camDesc = cameraServiceDesc
                                if (camDesc != null) {
                                    BridgeLog.i(TAG, "SDP.a(${strArgs.joinToString()}) -> OVERRIDDEN with $camDesc")
                                    return@intercept camDesc
                                }
                            }
                            if (strArgs.any {
                                    it.contains("camera", ignoreCase = true) ||
                                        it.contains("photo", ignoreCase = true) ||
                                        it.contains("watch", ignoreCase = true)
                                }
                            ) {
                                val res = chain.proceed()
                                BridgeLog.i(TAG, "SDP.${m.name}(${strArgs.joinToString()}) -> $res")
                                return@intercept res
                            }
                            chain.proceed()
                        }
                    }
                }
                BridgeLog.i(TAG, "Hooked sdp.service.b query trace")
            }
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "sdp.service.b hook failed: ${t.message}")
        }

        try {
            val fwkClass = loadClassOrNull(cl, "com.heytap.accessory.platform.services.FrameworkService")
            if (fwkClass != null) {
                for (m in fwkClass.declaredMethods) {
                    if (m.name == "saveServiceToDb" && !Modifier.isAbstract(m.modifiers)) {
                        module.hook(m).intercept { chain ->
                            val desc = chain.args.firstOrNull()
                            val res = chain.proceed()
                            if (desc.toString().contains("camera", ignoreCase = true)) {
                                BridgeLog.i(TAG, "saveServiceToDb($desc) -> $res")
                            }
                            res
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "saveServiceToDb hook failed: ${t.message}")
        }

        try {
            val infoBuilder = loadClassOrNull(cl, "com.heytap.health.protocol.dm.DMProto\$OnlineDeviceInfo\$Builder")
            if (infoBuilder != null) {
                val setRom = infoBuilder.getDeclaredMethod("setRomVersion", String::class.java)
                module.hook(setRom).intercept { chain ->
                    BridgeLog.i(TAG, "OnlineDeviceInfo.setRomVersion(${chain.args[0]})")
                    chain.proceed()
                }
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * Hooks BaseJobAgent connection callbacks & concrete BaseSocket.handleIncomingData / handleConnectionLoss.
     */
    private fun hookOafBaseJobAgentAndSocket(module: XposedModule, cl: ClassLoader) {
        // 1. Capture BaseJobAgent + PeerAgent when watch connects to our hosted camera agent
        try {
            val agentClass = loadClassOrNull(cl, HOST_AGENT_IMPL)
            if (agentClass != null) {
                for (m in agentClass.methods) {
                    if (m.name == "onServiceConnectionResponse" && !Modifier.isAbstract(m.modifiers)) {
                        module.hook(m).intercept { chain ->
                            val peer = chain.args.getOrNull(0)
                            val socket = chain.args.getOrNull(1)
                            val result = chain.args.getOrNull(2)
                            BridgeLog.i(TAG, "$HOST_AGENT_IMPL.onServiceConnectionResponse(peer=$peer, socket=$socket, res=$result)")
                            if (chain.thisObject != null && peer != null &&
                                peer.toString().contains("cameraassistant", ignoreCase = true)
                            ) {
                                lastCameraAgent = chain.thisObject
                                lastCameraPeer = peer
                                cameraSessionActive = (result == 0)
                            }
                            chain.proceed()
                        }
                    }
                }
                BridgeLog.i(TAG, "Hooked $HOST_AGENT_IMPL.onServiceConnectionResponse")
            }
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "Host agent hook failed: ${t.message}")
        }

        // 1b. Rewrite localAgentId in BaseSocket.acceptServiceConnection for cameraassistant peer
        //     ScreenShotAgent's own mAgentId belongs to wear:systemui.screenshot, which causes
        //     FrameworkConnection.a() to fail with 1286 -> 10012 (connectionId mismatch).
        try {
            val baseSocketClass = loadClassOrNull(cl, "com.heytap.accessory.BaseSocket")
            if (baseSocketClass != null) {
                for (m in baseSocketClass.declaredMethods) {
                    if (m.name == "acceptServiceConnection" &&
                        !Modifier.isAbstract(m.modifiers) &&
                        m.parameterTypes.size >= 2 &&
                        m.parameterTypes[0] == String::class.java
                    ) {
                        module.hook(m).intercept { chain ->
                            val origId = chain.args[0] as? String
                            val peer = chain.args[1]
                            if (peer != null && peer.toString().contains("cameraassistant", ignoreCase = true)) {
                                val camAgentId = resolveCameraAgentId(cl, peer)
                                BridgeLog.i(
                                    TAG,
                                    "BaseSocket.acceptServiceConnection(origId=$origId -> camAgentId=$camAgentId, map=$cameraAgentIds)"
                                )
                                if (camAgentId != null && camAgentId != origId) {
                                    val newArgs = chain.args.toTypedArray()
                                    newArgs[0] = camAgentId
                                    return@intercept chain.proceed(newArgs)
                                }
                            }
                            chain.proceed()
                        }
                        BridgeLog.i(TAG, "Hooked BaseSocket.acceptServiceConnection for camera agentId rewrite")
                    }
                }
            }
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "BaseSocket.acceptServiceConnection hook failed: ${t.message}")
        }

        // 1c. Allow StreamTransfer on our borrowed ScreenShotAgent to see the camera agentId
        try {
            val baseJobAgentClass = loadClassOrNull(cl, "com.heytap.accessory.BaseJobAgent")
            if (baseJobAgentClass != null) {
                for (m in baseJobAgentClass.declaredMethods) {
                    if (m.name == "getLocalAgentId" && m.parameterTypes.isEmpty() && !Modifier.isAbstract(m.modifiers)) {
                        module.hook(m).intercept { chain ->
                            val overrideId = activeStreamAgentId.get()
                            if (overrideId != null) {
                                return@intercept overrideId
                            }
                            chain.proceed()
                        }
                        BridgeLog.i(TAG, "Hooked BaseJobAgent.getLocalAgentId for StreamTransfer override")
                    }
                }
            }
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "BaseJobAgent.getLocalAgentId hook failed: ${t.message}")
        }

        // 2. Log ServiceConnectionIndicationReceiver
        try {
            val receiverClass = loadClassOrNull(cl, "com.heytap.accessory.platform.ServiceConnectionIndicationReceiver")
            if (receiverClass != null) {
                val onReceive = receiverClass.getDeclaredMethod("onReceive", Context::class.java, Intent::class.java)
                module.hook(onReceive).intercept { chain ->
                    val intent = chain.args[1] as? Intent
                    val impl = intent?.getStringExtra("agentImplclass")
                    BridgeLog.i(TAG, "OAF ServiceConnectionIndication action=${intent?.action} impl=$impl")
                    chain.proceed()
                }
            }
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "ServiceConnectionIndicationReceiver hook failed: ${t.message}")
        }

        // 3. Intercept concrete BaseSocket.handleIncomingData(int channelId, Bundle) on channel 104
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
                                activeCameraSocket = socketObj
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
                                    openOafStream = { pipeIn: ParcelFileDescriptor.AutoCloseInputStream ->
                                        val agent = lastCameraAgent
                                        val peer = lastCameraPeer ?: try {
                                            baseSocketClass.getMethod("getConnectedPeerAgent").invoke(socketObj)
                                        } catch (_: Throwable) {
                                            null
                                        }
                                        if (agent != null && peer != null) {
                                            val camAgentId = resolveCameraAgentId(cl, peer)
                                            activeStreamAgentId.set(camAgentId)
                                            try {
                                                activeSession?.invokeOafStreamTransfer(agent, peer, pipeIn)
                                            } finally {
                                                activeStreamAgentId.remove()
                                            }
                                        } else {
                                            BridgeLog.e(TAG, "Cannot start StreamTransfer: agent=$agent peer=$peer")
                                        }
                                    }
                                ).also { activeSession = it }
                                session.onWatchControlPacket(chId, data)
                                // Consume camera channel 104 packet so ScreenShotAgent does not choke on it
                                return@intercept null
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
                if (chain.thisObject != null && chain.thisObject === activeCameraSocket) {
                    BridgeLog.i(TAG, "Camera BaseSocket connection lost, stopping active session & closing camera")
                    cameraSessionActive = false
                    activeCameraSocket = null
                    activeSession?.stop(closePhoneCamera = true)
                    activeSession = null
                }
                res
            }
            BridgeLog.i(TAG, "Hooked BaseSocket.handleIncomingData & handleConnectionLoss (ch=${WatchAgentProtocol.CHANNEL_CONTROL})")
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "OAF BaseSocket hook failed: ${t.message}", t)
        }
    }
}
