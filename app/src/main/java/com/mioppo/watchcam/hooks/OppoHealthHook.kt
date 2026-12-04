package com.mioppo.watchcam.hooks

import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.ParcelFileDescriptor
import com.mioppo.watchcam.BridgeLog
import com.mioppo.watchcam.bridge.OppoWatchCameraSession
import com.mioppo.watchcam.proto.WatchAgentProtocol
import com.mioppo.watchcam.util.OafDexResolver
import com.mioppo.watchcam.util.OafResolvedTargets
import io.github.libxposed.api.XposedModule
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hooks OPPO Health (com.heytap.health) using libxposed API 102 + DexKit:
 * 1. Forces DMProto$RtosCameraSupport$Builder.setSupport(1) (CMD=172) to unlock RTOS watch preview.
 * 2. Spoofs OAF EndpointInfoParams vendorId="OPPO" & productId="PKB110" and CapEx appName="com.oplus.camera"
 *    so OPPO Watch DeviceManager enables camera_assistant_ability=1 automatically.
 * 3. Dynamically registers app:camera.helper.provider:1.0 (channels 104 & 110) into OAF's local SDP DB.
 * 4. Bridges channel 104 control packets + OAF StreamTransfer H.264 stream directly to Xiaomi Camera RCS.
 */
object OppoHealthHook {

    private const val TAG = "MiOppoBridge-OppoHealth"
    private const val HOST_AGENT_IMPL = "com.heytap.health.watch.oaf.ScreenShotAgent"
    private const val PROBE_STR = "__MIOPPO_PROBE__"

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

    @Volatile
    private var resolvedTargets: OafResolvedTargets? = null

    private val cameraAgentIds = ConcurrentHashMap<String, String>()

    @Volatile
    private var cameraServiceDesc: Any? = null

    @Volatile
    private var cameraSessionActive: Boolean = false

    private val activeStreamAgentId = ThreadLocal<String?>()
    private val profileRegistered = AtomicBoolean(false)

    // Cached (mAleRecords field, mNoOfRecords field) per CapEx params class
    private val capexParamsFieldCache = ConcurrentHashMap<Class<*>, Pair<Field, Field?>>()

    fun init(
        module: XposedModule,
        cl: ClassLoader,
        processName: String,
        apkPath: String?,
        cacheDir: File?
    ) {
        val targets = OafDexResolver.resolve(apkPath, cacheDir)
        resolvedTargets = targets

        hookApplicationContext(module)
        hookRtosCameraSupportUnlock(module, cl)
        hookOafAuthenticationBypass(module, cl)
        hookOafEndpointVendorId(module, cl, targets)
        hookOafCapexCameraAppName(module, cl, targets)
        hookOafDynamicCameraProfileRegistration(module, cl)
        hookOafSdpCameraOverride(module, cl, targets)
        hookOafBaseJobAgentAndSocket(module, cl)

        BridgeLog.i(TAG, "OppoHealth hooks ready (process=$processName, dexkitCache=${targets.fromCache})")
    }

    private fun loadClassOrNull(cl: ClassLoader, name: String): Class<*>? {
        return try {
            cl.loadClass(name)
        } catch (_: Throwable) {
            null
        }
    }

    private fun hookApplicationContext(module: XposedModule) {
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
                BridgeLog.d(TAG, "RtosCameraSupport.setSupport(${chain.args[0]}) -> 1")
                chain.proceed(arrayOf<Any?>(1))
            }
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
            for (m in authClass.declaredMethods) {
                if (m.name == "check" && !Modifier.isAbstract(m.modifiers)) {
                    module.hook(m).intercept { 0 }
                }
            }
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "AuthenticationManager hook failed: ${t.message}")
        }
    }

    /**
     * Spoofs OAF handshake EndpointInfoParams.mVendorId -> "OPPO" and mProductId -> "PKB110".
     * Dynamically locates the two String setters by probing EndpointInfoParams.toString().
     */
    private fun hookOafEndpointVendorId(module: XposedModule, cl: ClassLoader, targets: OafResolvedTargets) {
        try {
            val endpointCls = loadClassOrNull(cl, targets.endpointInfoClass) ?: return
            var setVendorId: Method? = null
            var setProductId: Method? = null

            // Probe (String)V setters against toString() so obfuscated setter names never break on updates
            try {
                val ctor = endpointCls.getDeclaredConstructor().apply { isAccessible = true }
                for (m in endpointCls.declaredMethods) {
                    if (Modifier.isStatic(m.modifiers) || Modifier.isAbstract(m.modifiers)) continue
                    if (m.returnType == Void.TYPE && m.parameterTypes.size == 1 && m.parameterTypes[0] == String::class.java) {
                        val probe = ctor.newInstance()
                        m.isAccessible = true
                        m.invoke(probe, PROBE_STR)
                        val str = probe.toString()
                        if (str.contains("mVendorId='$PROBE_STR'")) {
                            setVendorId = m
                        } else if (str.contains("mProductId='$PROBE_STR'")) {
                            setProductId = m
                        }
                    }
                }
            } catch (_: Throwable) {
            }

            // Fallback to known v6.11.10 names if probing failed
            if (setVendorId == null) {
                setVendorId = runCatching { endpointCls.getDeclaredMethod("e", String::class.java) }.getOrNull()
            }
            if (setProductId == null) {
                setProductId = runCatching { endpointCls.getDeclaredMethod("d", String::class.java) }.getOrNull()
            }

            if (setVendorId != null) {
                module.hook(setVendorId).intercept { chain ->
                    val orig = chain.args[0] as? String
                    if (orig != null && !orig.equals("OPPO", ignoreCase = true) && !orig.equals("OPLUS", ignoreCase = true)) {
                        BridgeLog.d(TAG, "EndpointInfoParams.vendorId($orig -> OPPO)")
                        return@intercept chain.proceed(arrayOf<Any?>("OPPO"))
                    }
                    chain.proceed()
                }
            } else {
                BridgeLog.e(TAG, "EndpointInfoParams setVendorId method not found in ${endpointCls.name}")
            }

            if (setProductId != null) {
                module.hook(setProductId).intercept { chain ->
                    val orig = chain.args[0] as? String
                    if (!orig.isNullOrEmpty() && !orig.equals("PKB110", ignoreCase = true)) {
                        BridgeLog.d(TAG, "EndpointInfoParams.productId($orig -> PKB110)")
                        return@intercept chain.proceed(arrayOf<Any?>("PKB110"))
                    }
                    chain.proceed()
                }
            } else {
                BridgeLog.e(TAG, "EndpointInfoParams setProductId method not found in ${endpointCls.name}")
            }
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "EndpointInfoParams hook failed: ${t.message}")
        }
    }

    /**
     * Splits app:camera.helper.provider into its own CapEx ALE record with appName="com.oplus.camera"
     * right before CapEx response / incremental update serialization.
     * Matches serializer methods strictly by parameter types (long, long, ParamsClass) — no obfuscated names.
     */
    private fun hookOafCapexCameraAppName(module: XposedModule, cl: ClassLoader, targets: OafResolvedTargets) {
        try {
            val protoD = loadClassOrNull(cl, targets.capexProtoClass) ?: return
            val protoB = loadClassOrNull(cl, targets.capexFullParamsClass)
            val protoC = loadClassOrNull(cl, targets.capexUpdateParamsClass)

            for (m in protoD.declaredMethods) {
                if (Modifier.isAbstract(m.modifiers)) continue
                val pts = m.parameterTypes
                if (pts.size == 3 &&
                    pts[0] == Long::class.javaPrimitiveType &&
                    pts[1] == Long::class.javaPrimitiveType
                ) {
                    if (protoB != null && pts[2] == protoB) {
                        module.hook(m).intercept { chain ->
                            splitCameraRecordForCapex(chain.args[2], protoB)
                            chain.proceed()
                        }
                    } else if (protoC != null && pts[2] == protoC) {
                        module.hook(m).intercept { chain ->
                            splitCameraRecordForCapex(chain.args[2], protoC)
                            chain.proceed()
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "CapEx appName hook failed: ${t.message}", t)
        }
    }

    private fun resolveCapexParamsFields(paramsCls: Class<*>): Pair<Field, Field?>? {
        capexParamsFieldCache[paramsCls]?.let { return it }
        var listField: Field? = null
        var countField: Field? = null

        try {
            val ctor = paramsCls.getDeclaredConstructor().apply { isAccessible = true }
            for (f in paramsCls.declaredFields) {
                if (Modifier.isStatic(f.modifiers)) continue
                f.isAccessible = true
                if (List::class.java.isAssignableFrom(f.type)) {
                    val probe = ctor.newInstance()
                    f.set(probe, listOf(PROBE_STR))
                    if (probe.toString().contains("mAleRecords=[$PROBE_STR]")) {
                        listField = f
                    }
                } else if (f.type == Int::class.javaPrimitiveType) {
                    val probe = ctor.newInstance()
                    f.setInt(probe, 13579)
                    if (probe.toString().contains("mNoOfRecords=13579")) {
                        countField = f
                    }
                }
            }
        } catch (_: Throwable) {
        }

        if (listField == null) {
            listField = paramsCls.declaredFields.firstOrNull {
                !Modifier.isStatic(it.modifiers) && List::class.java.isAssignableFrom(it.type)
            }?.apply { isAccessible = true }
        }
        val resolved = listField?.let { Pair(it, countField) } ?: return null
        capexParamsFieldCache[paramsCls] = resolved
        return resolved
    }

    @Suppress("UNCHECKED_CAST")
    private fun splitCameraRecordForCapex(paramsObj: Any?, paramsCls: Class<*>) {
        if (paramsObj == null) return
        try {
            val (listField, countField) = resolveCapexParamsFields(paramsCls) ?: return
            val records = listField.get(paramsObj) as? MutableList<Any> ?: return
            if (records.isEmpty()) return

            val toAdd = ArrayList<Any>()
            for (rec in records) {
                val recCls = rec.javaClass
                val recFields = recCls.declaredFields.filter { !Modifier.isStatic(it.modifiers) }
                val agentsField = recFields.firstOrNull { List::class.java.isAssignableFrom(it.type) }
                    ?.apply { isAccessible = true } ?: continue
                val appNameField = recFields.firstOrNull { f ->
                    if (f.type != String::class.java) return@firstOrNull false
                    f.isAccessible = true
                    val v = f.get(rec) as? String
                    v != null && v.contains('.')
                } ?: continue

                val appName = appNameField.get(rec) as? String ?: continue
                if (appName == "com.oplus.camera" || appName == "com.oppo.camera") continue

                val agents = agentsField.get(rec) as? MutableList<Any> ?: continue
                val camAgents = ArrayList<Any>()
                val iter = agents.iterator()
                while (iter.hasNext()) {
                    val ag = iter.next()
                    val isCameraAgent = ag.javaClass.declaredFields.any { f ->
                        !Modifier.isStatic(f.modifiers) && f.type == String::class.java && runCatching {
                            f.isAccessible = true
                            f.get(ag) == "app:camera.helper.provider"
                        }.getOrDefault(false)
                    }
                    if (isCameraAgent) {
                        camAgents.add(ag)
                        iter.remove()
                    }
                }
                if (camAgents.isNotEmpty()) {
                    val ctor = recCls.getDeclaredConstructor().apply { isAccessible = true }
                    val newRec = ctor.newInstance()
                    for (f in recFields) {
                        f.isAccessible = true
                        f.set(newRec, f.get(rec))
                    }
                    appNameField.set(newRec, "com.oplus.camera")
                    agentsField.set(newRec, camAgents)
                    toAdd.add(newRec)
                }
            }
            if (toAdd.isNotEmpty()) {
                records.addAll(toAdd)
                countField?.setInt(paramsObj, records.size)
                BridgeLog.d(TAG, "CapEx exposed app:camera.helper.provider as com.oplus.camera (records=${records.size})")
            }
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "splitCameraRecordForCapex failed: ${t.message}", t)
        }
    }

    /**
     * Dynamically injects app:camera.helper.provider:1.0 into OPPO Health's embedded OAF SDP DB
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
                        BridgeLog.i(TAG, "Registered camera provider profile (ok=$ok, agents=$cameraAgentIds)")
                    } catch (t: Throwable) {
                        profileRegistered.set(false)
                        BridgeLog.e(TAG, "registerServiceProfileDynamic failed: ${t.message}", t)
                    }
                }
                res
            }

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

        val regex = Regex("""agentId=([^,}]+).*profileId=([^,}]+)""")
        val match = regex.find(str)
        if (match != null) {
            val agentId = match.groupValues[1].trim()
            val profileId = match.groupValues[2].trim()
            if (agentId.isNotEmpty() && profileId.isNotEmpty()) {
                cameraAgentIds[profileId] = agentId
                cameraServiceDesc = desc
                BridgeLog.d(TAG, "Captured camera SDP desc: $profileId -> agentId=$agentId")
                return
            }
        }
        try {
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
                BridgeLog.d(TAG, "Captured camera SDP desc (fields): $profileId -> agentId=$agentId")
            }
        } catch (_: Throwable) {
        }
    }

    private fun refreshCameraAgentIds(cl: ClassLoader) {
        try {
            val sdpClsName = resolvedTargets?.sdpManagerClass ?: "com.heytap.accessory.sdp.service.b"
            val sdpClass = loadClassOrNull(cl, sdpClsName) ?: return

            val getInstance = sdpClass.declaredMethods.firstOrNull { m ->
                Modifier.isStatic(m.modifiers) &&
                    m.parameterTypes.isEmpty() &&
                    m.returnType == sdpClass
            }?.apply { isAccessible = true } ?: return
            val sdpInstance = getInstance.invoke(null) ?: return

            val listAllMethod = sdpClass.declaredMethods.firstOrNull { m ->
                !Modifier.isStatic(m.modifiers) &&
                    !Modifier.isAbstract(m.modifiers) &&
                    m.parameterTypes.isEmpty() &&
                    List::class.java.isAssignableFrom(m.returnType)
            }?.apply { isAccessible = true }

            val allDescs = runCatching {
                listAllMethod?.invoke(sdpInstance) as? List<*>
            }.getOrNull() ?: runCatching {
                val byPkg = sdpClass.declaredMethods.firstOrNull { m ->
                    !Modifier.isStatic(m.modifiers) &&
                        m.parameterTypes.size == 1 &&
                        m.parameterTypes[0] == String::class.java &&
                        List::class.java.isAssignableFrom(m.returnType)
                }?.apply { isAccessible = true }
                byPkg?.invoke(sdpInstance, "com.heytap.health") as? List<*>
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
     * Overrides SDP's (pkg, implClass) -> FrameworkServiceDescription lookup during active camera
     * sessions so StreamTransfer resolves our borrowed ScreenShotAgent to the camera agentId.
     */
    private fun hookOafSdpCameraOverride(module: XposedModule, cl: ClassLoader, targets: OafResolvedTargets) {
        try {
            val sdpClass = loadClassOrNull(cl, targets.sdpManagerClass) ?: return
            val descClass = loadClassOrNull(cl, "com.heytap.accessory.base.bean.FrameworkServiceDescription") ?: return

            val lookupMethod = sdpClass.declaredMethods.firstOrNull { m ->
                !Modifier.isStatic(m.modifiers) &&
                    !Modifier.isAbstract(m.modifiers) &&
                    m.parameterTypes.size == 2 &&
                    m.parameterTypes[0] == String::class.java &&
                    m.parameterTypes[1] == String::class.java &&
                    m.returnType == descClass
            }

            if (lookupMethod != null) {
                module.hook(lookupMethod).intercept { chain ->
                    if (cameraSessionActive && chain.args.getOrNull(1) == HOST_AGENT_IMPL) {
                        val camDesc = cameraServiceDesc
                        if (camDesc != null) {
                            BridgeLog.d(TAG, "SDP lookup overridden with cameraServiceDesc")
                            return@intercept camDesc
                        }
                    }
                    chain.proceed()
                }
            } else {
                BridgeLog.e(TAG, "SDP (String,String)->FrameworkServiceDescription method not found in ${sdpClass.name}")
            }
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "SDP camera override hook failed: ${t.message}")
        }
    }

    /**
     * Hooks BaseJobAgent connection callbacks & BaseSocket.handleIncomingData / handleConnectionLoss.
     */
    private fun hookOafBaseJobAgentAndSocket(module: XposedModule, cl: ClassLoader) {
        try {
            val agentClass = loadClassOrNull(cl, HOST_AGENT_IMPL)
            if (agentClass != null) {
                for (m in agentClass.methods) {
                    if (m.name == "onServiceConnectionResponse" && !Modifier.isAbstract(m.modifiers)) {
                        module.hook(m).intercept { chain ->
                            val peer = chain.args.getOrNull(0)
                            val result = chain.args.getOrNull(2)
                            if (chain.thisObject != null && peer != null &&
                                peer.toString().contains("cameraassistant", ignoreCase = true)
                            ) {
                                lastCameraAgent = chain.thisObject
                                lastCameraPeer = peer
                                cameraSessionActive = (result == 0)
                                BridgeLog.i(TAG, "Watch cameraassistant connected (res=$result)")
                            }
                            chain.proceed()
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "Host agent hook failed: ${t.message}")
        }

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
                                if (camAgentId != null && camAgentId != origId) {
                                    BridgeLog.d(TAG, "BaseSocket.acceptServiceConnection($origId -> $camAgentId)")
                                    val newArgs = chain.args.toTypedArray()
                                    newArgs[0] = camAgentId
                                    return@intercept chain.proceed(newArgs)
                                }
                            }
                            chain.proceed()
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "BaseSocket.acceptServiceConnection hook failed: ${t.message}")
        }

        try {
            val baseJobAgentClass = loadClassOrNull(cl, "com.heytap.accessory.BaseJobAgent")
            if (baseJobAgentClass != null) {
                for (m in baseJobAgentClass.declaredMethods) {
                    if (m.name == "getLocalAgentId" && m.parameterTypes.isEmpty() && !Modifier.isAbstract(m.modifiers)) {
                        module.hook(m).intercept { chain ->
                            activeStreamAgentId.get() ?: chain.proceed()
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "BaseJobAgent.getLocalAgentId hook failed: ${t.message}")
        }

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
                    BridgeLog.i(TAG, "Camera BaseSocket disconnected, stopping session")
                    cameraSessionActive = false
                    activeCameraSocket = null
                    activeSession?.stop(closePhoneCamera = true)
                    activeSession = null
                }
                res
            }
        } catch (t: Throwable) {
            BridgeLog.e(TAG, "OAF BaseSocket hook failed: ${t.message}", t)
        }
    }
}
