package io.github.gcbond.openhc.platform.usbbt

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.EVT_AUTHENTICATION_COMPLETE
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.EVT_CONNECTION_COMPLETE
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.EVT_CONNECTION_REQUEST
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.EVT_DISCONNECTION_COMPLETE
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.EVT_ENCRYPTION_CHANGE
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.OP_ACCEPT_CONNECTION_REQUEST
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.OP_AUTHENTICATION_REQUESTED
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.OP_CREATE_CONNECTION
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.OP_DISCONNECT
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.OP_RESET
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.OP_SET_CONNECTION_ENCRYPTION
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.OP_WRITE_SCAN_ENABLE
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.encodeAcceptConnection
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.encodeAuthenticationRequested
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.encodeBdAddr
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.encodeCreateConnection
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.encodeDisconnect
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.encodeSetConnectionEncryption
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.parseConnectionComplete
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.parseConnectionRequest
import io.github.gcbond.openhc.platform.usbbt.HciProtocol.parseDisconnectionComplete
import java.io.Closeable
import java.io.IOException
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * OpenHC 外置 USB 蓝牙总控：
 * - 枚举 USB 蓝牙适配器、请求 USB 权限、加载 Realtek/Broadcom 固件并初始化 HCI；
 * - 维护 ACL 连接、L2CAP 与多路复用 RFCOMM（支持 HiCar 扫码建链的动态服务端监听 + 主动回连的多 DLC 客户端）；
 * - 暴露设备状态、自检与配对记录管理给上层调度和设置页。
 *
 * 线程安全：对外方法可在任意线程调用，阻塞型 USB/HCI 初始化与连接操作在后台线程运行。
 */
class UsbBtManager(context: Context) {

    companion object {
        private const val TAG = "OpenHC-UsbBtManager"
        private const val CONNECT_TIMEOUT_MS = 10_000L
        private const val PERMISSION_DEBOUNCE_MS = 10_000L
        private const val MIN_RFCOMM_CHANNEL = 1
        private const val MAX_RFCOMM_CHANNEL = 30
    }

    /** 一条已打开的 RFCOMM DLC，封装收发与单通道关闭。 */
    data class OpenDlc(
        val aclHandle: Int,
        val remoteAddress: String,
        val rfcomm: RfcommLayer,
        val dlc: RfcommLayer.Dlc,
        val serverChannel: Int,
        val onClose: () -> Unit,
    )

    /** 给设置页展示的快照（非阻塞）。 */
    data class StatusInfo(
        val donglePresent: Boolean,
        val enabled: Boolean,
        val vendorLabel: String?,
        val vendorId: Int?,
        val productId: Int?,
        val hasPermission: Boolean,
        val awaitingPermission: Boolean,
        val localBdAddr: String?,
        val aclCount: Int,
        val pairedCount: Int,
        val lastError: String?,
        val initSteps: List<String>,
    )

    private data class RegisteredServer(
        val channel: Int,
        val serviceName: String,
        val uuid: UUID,
        val onAccepted: (OpenDlc) -> Unit,
    )

    private data class PendingAcl(
        val latch: CountDownLatch = CountDownLatch(1),
        @Volatile var handle: Int = -1,
        @Volatile var status: Int = -1,
    )

    private val appContext: Context = context.applicationContext ?: context
    private val usbManager: UsbManager? = runCatching {
        appContext.getSystemService(Context.USB_SERVICE) as? UsbManager
    }.getOrNull()
    private val detector = UsbBtDongleDetector(appContext)
    private val linkKeys = LinkKeyStore(appContext)

    private val lock = Any()
    private val shutdownLock = Any()
    private val serverLock = Any()

    @Volatile private var hci: UsbBtHci? = null
    private var pairingAgent: UsbBtPairingAgent? = null
    @Volatile private var activeDevice: UsbDevice? = null
    @Volatile var localBdAddr: String? = null
        private set
    @Volatile private var dongleLabel: String? = null
    @Volatile private var lastError: String? = null
    @Volatile private var initSteps: List<String> = emptyList()

    private val pendingAcl = ConcurrentHashMap<String, PendingAcl>()
    private val l2capLayers = ConcurrentHashMap<Int, L2capLayer>()
    private val rfcommLayers = ConcurrentHashMap<Int, RfcommLayer>()
    private val aclRecoveryPolicy = UsbBtAclRecoveryPolicy()
    private val inboundHandles = Collections.newSetFromMap(ConcurrentHashMap<Int, Boolean>())

    /** 已注册的 RFCOMM 服务端（通道号 1..30 -> 监听信息）。 */
    private val registeredServers = LinkedHashMap<Int, RegisteredServer>()

    /** (aclHandle, dlci) -> DLC 关闭回调。 */
    private val dlcCloseListeners = ConcurrentHashMap<Pair<Int, Int>, () -> Unit>()

    private val aclHandleByAddr = ConcurrentHashMap<String, Int>()
    private val aclAddrByHandle = ConcurrentHashMap<Int, String>()
    private val aclRefCount = ConcurrentHashMap<Int, AtomicInteger>()
    private val encryptedHandles = ConcurrentHashMap<Int, Boolean>()
    private val authLatches = ConcurrentHashMap<Int, CountDownLatch>()
    private val encryptLatches = ConcurrentHashMap<Int, CountDownLatch>()
    private val authenticationLocks = ConcurrentHashMap<Int, Any>()
    private val authenticationStatus = ConcurrentHashMap<Int, Int>()

    private val pumpRunning = AtomicBoolean(false)
    private var eventPumpThread: Thread? = null
    private var aclPumpThread: Thread? = null
    private var usbReceivers: Closeable? = null

    private val awaitingPermission = AtomicBoolean(false)
    @Volatile private var lastPermissionRequestMillis = 0L

    /** 手机经 USB 蓝牙 ACL 连上 / 断开时回调（true=连上，false=断开）。 */
    @Volatile var onPeerAclChanged: ((connected: Boolean, address: String) -> Unit)? = null

    init {
        runCatching { ensureUsbReceivers() }
    }

    // ------------------------------------------------------------------
    // 生命周期与状态
    // ------------------------------------------------------------------

    fun isDonglePresent(): Boolean {
        val mgr = usbManager ?: return false
        return runCatching { detector.findDongles(mgr).isNotEmpty() }.getOrDefault(false)
    }

    fun isEnabled(): Boolean = hci != null && pumpRunning.get()

    fun ensureEnabled(): Boolean = enable()

    fun enable(): Boolean = synchronized(shutdownLock) {
        synchronized(lock) {
            if (isEnabled()) return true
            ensureUsbReceivers()
            val mgr = usbManager ?: run {
                lastError = "当前系统不支持 USB 主机模式"
                return false
            }
            val candidates = runCatching { detector.findDongles(mgr) }.getOrElse { emptyList() }
            if (candidates.isEmpty()) {
                lastError = "未检测到外置 USB 蓝牙适配器"
                UsbBtLog.w(TAG, "enable: no dongle found")
                return false
            }

            val (granted, ungranted) = candidates.partition { mgr.hasPermission(it.device) }
            var failureReason: String? = null

            for (dongle in granted) {
                val opened = UsbBtHci.open(mgr, dongle.device)
                if (opened == null) {
                    failureReason = "打开 USB 蓝牙接口失败（${dongle.vendorLabel}）"
                    UsbBtLog.w(TAG, "enable: UsbBtHci.open failed for ${dongle.vendorLabel}")
                    continue
                }
                val firmwareLoader = UsbBtFirmwareLoader(opened, appContext.assets)
                when (val init = opened.initialize(localName = UsbBtIdentity.DEFAULT_NAME, firmwareLoader = firmwareLoader)) {
                    is UsbBtHci.HciResult.Failed -> {
                        failureReason = "外置蓝牙初始化失败：${init.reason}"
                        UsbBtLog.w(TAG, "enable: HCI init failed for ${dongle.vendorLabel}: ${init.reason}")
                        runCatching { opened.close() }
                        continue
                    }
                    is UsbBtHci.HciResult.Ok -> {
                        activeDevice = dongle.device
                        localBdAddr = init.value.bdAddr
                        dongleLabel = dongle.vendorLabel
                        initSteps = init.value.steps
                        lastError = null
                        hci = opened
                        pairingAgent = UsbBtPairingAgent(opened, linkKeys).also { it.start() }
                        startPump(opened)
                        awaitingPermission.set(false)
                        UsbBtLog.i(
                            TAG,
                            "USB Bluetooth enabled: bdAddr=${maskAddr(localBdAddr)} vendor=${dongle.vendorLabel} adv=${init.value.advertisingName}",
                        )
                        return true
                    }
                }
            }

            if (ungranted.isNotEmpty()) {
                val target = ungranted.first()
                val now = System.currentTimeMillis()
                if (awaitingPermission.compareAndSet(false, true) || (now - lastPermissionRequestMillis > PERMISSION_DEBOUNCE_MS)) {
                    lastPermissionRequestMillis = now
                    awaitingPermission.set(true)
                    UsbBtLog.i(TAG, "enable: requesting USB permission for ${target.vendorLabel}")
                    detector.ensurePermission(mgr, target)
                }
                lastError = "等待授予外置 USB 蓝牙权限（${target.vendorLabel}）"
                return false
            }

            lastError = failureReason ?: "所有候选外置 USB 蓝牙均无法初始化"
            UsbBtLog.w(TAG, "enable failed: $lastError")
            return false
        }
    }

    fun disable() {
        if (!isEnabled() && synchronized(lock) { hci == null && activeDevice == null } && !pumpRunning.get()) {
            return
        }
        shutdown(unregisterReceivers = false)
    }

    fun shutdown(unregisterReceivers: Boolean = false) {
        shutdownInternal(unregisterReceivers = unregisterReceivers, gracefulRadioOff = false)
    }

    fun getStatus(): StatusInfo {
        val mgr = usbManager
        val active = synchronized(lock) { activeDevice }
        val dongle = active?.let { detector.identify(it) } ?: runCatching {
            mgr?.let { detector.findDongles(it).firstOrNull() }
        }.getOrNull()
        val dev = dongle?.device
        val hasPerm = if (mgr != null && dev != null) mgr.hasPermission(dev) else false
        return StatusInfo(
            donglePresent = dongle != null,
            enabled = isEnabled(),
            vendorLabel = dongle?.vendorLabel,
            vendorId = dev?.vendorId,
            productId = dev?.productId,
            hasPermission = hasPerm,
            awaitingPermission = awaitingPermission.get(),
            localBdAddr = localBdAddr,
            aclCount = aclHandleByAddr.size,
            pairedCount = linkKeys.peers().size,
            lastError = lastError,
            initSteps = initSteps,
        )
    }

    /**
     * 自检：若外置蓝牙已在运行，则直接汇报当前运行健康状态（不抢占正在使用的 USB 接口）；
     * 否则执行底层的重置、版本、BD_ADDR 与缓冲区自检。
     */
    fun selfTest(): UsbBtSelfTest.Report {
        if (isEnabled()) {
            val addr = localBdAddr
            val status = getStatus()
            val details = ArrayList<String>(initSteps.size + 3)
            status.vendorLabel?.let { details += "设备: $it" }
            details.addAll(initSteps)
            details += "当前活跃 ACL 连接: ${status.aclCount}"
            details += "已保存配对记录: ${status.pairedCount} 台"
            return UsbBtSelfTest.Report(
                ok = true,
                status = "Active",
                message = "外置 USB 蓝牙运行正常" + (addr?.let { " (MAC: $it)" } ?: ""),
                device = activeDevice,
                bdAddr = addr,
                vendorLabel = status.vendorLabel,
                details = details,
            )
        }
        return UsbBtSelfTest.run(appContext)
    }

    fun pairedPeers(): List<Pair<String, String?>> =
        linkKeys.peers().sorted().map { addr -> addr to linkKeys.loadPeerName(addr) }

    fun clearPairedPeers() {
        linkKeys.clearAll()
    }

    fun peerName(address: String): String? = linkKeys.loadPeerName(address.uppercase())

    fun isPeerConnected(address: String): Boolean =
        aclHandleByAddr.containsKey(address.trim().uppercase())

    // ------------------------------------------------------------------
    // 动态 RFCOMM 服务端（扫码连入 / 认证子通道）
    // ------------------------------------------------------------------

    /**
     * 登记一个 RFCOMM 服务端监听并立即在 SDP 中公开；返回分配的 RFCOMM 通道号（1..30）。
     */
    fun registerServer(serviceName: String, uuid: UUID, onAccepted: (OpenDlc) -> Unit): Int = synchronized(serverLock) {
        val activeInboundChannels = HashSet<Int>()
        for (handle in inboundHandles) {
            rfcommLayers[handle]?.activeDlcs?.values?.forEach { activeInboundChannels.add(it.serverChannel) }
        }
        val channel = (MIN_RFCOMM_CHANNEL..MAX_RFCOMM_CHANNEL).firstOrNull { ch ->
            !registeredServers.containsKey(ch) && ch !in activeInboundChannels
        } ?: throw IOException("没有可用的 RFCOMM 通道号（1..30 已占满）")
        registeredServers[channel] = RegisteredServer(channel, serviceName, uuid, onAccepted)
        UsbBtLog.i(TAG, "registered RFCOMM server ch=$channel uuid=$uuid name=$serviceName")
        channel
    }

    /** 撤掉服务端监听与 SDP 记录（不影响已经连上的 DLC）。 */
    fun unregisterServer(channel: Int) {
        val removed = synchronized(serverLock) { registeredServers.remove(channel) }
        if (removed != null) {
            UsbBtLog.i(TAG, "unregistered RFCOMM server ch=$channel")
        }
    }

    fun registerDlcCloseListener(aclHandle: Int, dlci: Int, onClosed: () -> Unit) {
        dlcCloseListeners[aclHandle to dlci] = onClosed
    }

    private fun currentSdpRecords(): List<SdpRecord> {
        val snapshot = synchronized(serverLock) { registeredServers.values.toList() }
        return snapshot.mapIndexed { idx, srv ->
            SdpCodec.rfcommServiceRecord(
                handle = SdpCodec.HANDLE_BASE + idx,
                uuid = srv.uuid,
                rfcommChannel = srv.channel,
                serviceName = srv.serviceName,
            )
        }
    }

    // ------------------------------------------------------------------
    // 多 DLC RFCOMM 客户端（主动回连控制通道 / 认证子通道）
    // ------------------------------------------------------------------

    /**
     * 主动连向手机 [remoteAddress] 的 RFCOMM 服务；同一对设备复用已有 ACL 和 RFCOMM 会话。
     */
    fun connectRfcomm(
        remoteAddress: String,
        uuid: UUID,
        channel: Int?,
        secure: Boolean,
        onNote: (String) -> Unit = {},
    ): OpenDlc {
        if (!ensureEnabled()) {
            throw IOException(lastError ?: "外置 USB 蓝牙未启用")
        }
        val h = synchronized(lock) { hci } ?: throw IOException("外置 USB 蓝牙未启用")
        val handle = createAclConnection(h, remoteAddress)
        val freshAcl = (aclRefCount[handle]?.get() ?: 0) == 1
        val isInbound = inboundHandles.contains(handle)
        try {
            val l2cap = getOrCreateL2cap(handle, h)
            if (secure) {
                authenticateAndEncrypt(h, handle)
            }
            val targetChannel = if (channel != null) {
                onNote("外置 USB 蓝牙：按通道号 $channel 直连")
                channel
            } else {
                onNote("外置 USB 蓝牙：通过 SDP 查询 $uuid")
                val sdp = SdpClient(l2cap, handle, uuidBigEndian(uuid))
                try {
                    when (val r = sdp.findRfcommChannel()) {
                        is SdpClient.SdpResult.Ok -> {
                            UsbBtLog.i(TAG, "SDP resolved ch=${r.value} for $uuid")
                            r.value
                        }
                        is SdpClient.SdpResult.Failed ->
                            throw IOException("SDP 查询失败：${r.reason}")
                    }
                } finally {
                    sdp.close()
                }
            }

            val rfcomm = getOrCreateOutboundRfcomm(handle, l2cap)
            val dlc = when (val r = rfcomm.openDlc(targetChannel)) {
                is RfcommLayer.RfcommResult.Ok -> r.value
                is RfcommLayer.RfcommResult.Failed -> {
                    if (rfcomm.activeDlcs.isEmpty()) {
                        rfcommLayers.remove(handle, rfcomm)
                        runCatching { rfcomm.close() }
                    }
                    throw IOException("打开 RFCOMM 通道 $targetChannel 失败：${r.reason}")
                }
            }

            val normalizedAddr = remoteAddress.trim().uppercase()
            UsbBtLog.i(
                TAG,
                "connectRfcomm connected handle=0x${handle.toString(16)} ch=$targetChannel dlci=${dlc.dlci}",
            )
            val dlcClosed = AtomicBoolean(false)
            return OpenDlc(
                aclHandle = handle,
                remoteAddress = normalizedAddr,
                rfcomm = rfcomm,
                dlc = dlc,
                serverChannel = targetChannel,
                onClose = {
                    if (dlcClosed.compareAndSet(false, true)) {
                        closeDlcAndRelease(handle, rfcomm, dlc)
                    }
                },
            )
        } catch (t: Throwable) {
            if (freshAcl && !isInbound) {
                forceDropAcl(handle)
            } else {
                releaseAclRef(handle)
            }
            throw t
        }
    }

    private fun getOrCreateOutboundRfcomm(handle: Int, l2cap: L2capLayer): RfcommLayer {
        rfcommLayers[handle]?.let { return it }
        return synchronized(rfcommLayers) {
            rfcommLayers[handle] ?: run {
                val chan = when (val r = l2cap.connect(HciProtocol.L2CAP_PSM_RFCOMM)) {
                    is L2capLayer.L2capResult.Ok -> r.value
                    is L2capLayer.L2capResult.Failed -> {
                        rfcommLayers[handle]?.let { return@run it }
                        throw IOException("RFCOMM L2CAP 连接失败：${r.reason}")
                    }
                }
                RfcommLayer(l2cap, chan, initiator = true).also { layer ->
                    layer.onDlcClosed = { closedDlci ->
                        dlcCloseListeners.remove(handle to closedDlci)?.invoke()
                    }
                    rfcommLayers[handle] = layer
                }
            }
        }
    }

    private fun closeDlcAndRelease(handle: Int, rfcomm: RfcommLayer, dlc: RfcommLayer.Dlc) {
        dlcCloseListeners.remove(handle to dlc.dlci)
        runCatching { rfcomm.closeDlc(dlc) }
        releaseAclRef(handle)
    }

    // ------------------------------------------------------------------
    // ACL 与 L2CAP 管理
    // ------------------------------------------------------------------

    private fun createAclConnection(h: UsbBtHci, bdAddr: String): Int {
        val key = bdAddr.trim().uppercase()
        aclHandleByAddr[key]?.let { existing ->
            aclRefCount.getOrPut(existing) { AtomicInteger(0) }.incrementAndGet()
            UsbBtLog.i(TAG, "ACL reused: ${maskAddr(key)} handle=0x${existing.toString(16)}")
            return existing
        }
        val addrBytes = encodeBdAddr(key) ?: throw IOException("蓝牙地址格式不对：$bdAddr")
        val pending = PendingAcl()
        pendingAcl[key] = pending
        try {
            when (val r = h.sendCommand(OP_CREATE_CONNECTION, encodeCreateConnection(addrBytes))) {
                is UsbBtHci.HciResult.Failed -> throw IOException("建立蓝牙连接失败：${r.reason}")
                is UsbBtHci.HciResult.Ok -> Unit
            }
            if (!pending.latch.await(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                throw IOException("连接手机蓝牙超时")
            }
            if (pending.status != 0) {
                val failedStatus = pending.status
                handleAclConnectionFailure(failedStatus, key)
                throw IOException("蓝牙 ACL 连接失败 status=0x${failedStatus.toString(16)}")
            }
            aclRecoveryPolicy.recordSuccess()
            val handle = pending.handle
            aclHandleByAddr[key] = handle
            aclAddrByHandle[handle] = key
            aclRefCount.getOrPut(handle) { AtomicInteger(0) }.incrementAndGet()
            UsbBtLog.i(TAG, "ACL up: ${maskAddr(key)} handle=0x${handle.toString(16)}")
            return handle
        } finally {
            pendingAcl.remove(key)
        }
    }

    private fun handleAclConnectionFailure(status: Int, bdAddr: String) {
        when (val action = aclRecoveryPolicy.recordFailure(status)) {
            is UsbBtAclRecoveryPolicy.Action.None -> return
            is UsbBtAclRecoveryPolicy.Action.Cooldown -> {
                val staleHandles = aclHandleByAddr.values.toSet()
                UsbBtLog.w(
                    TAG,
                    "ACL status=0xd (${action.consecutiveCount}/${UsbBtAclRecoveryPolicy.DEFAULT_RESET_THRESHOLD}) for ${maskAddr(bdAddr)}; " +
                        "dropping ${staleHandles.size} tracked handle(s) and backing off ${action.delayMs}ms",
                )
                staleHandles.forEach { forceDropAcl(it) }
                if (isEnabled()) {
                    try {
                        Thread.sleep(action.delayMs)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                }
            }
            is UsbBtAclRecoveryPolicy.Action.RecoverController -> {
                UsbBtLog.w(
                    TAG,
                    "ACL status=0xd reached threshold (${action.consecutiveCount}); re-initializing USB Bluetooth controller",
                )
                shutdownInternal(unregisterReceivers = false, gracefulRadioOff = false)
                try {
                    Thread.sleep(action.delayMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                val reenabled = runCatching { enable() }.getOrDefault(false)
                UsbBtLog.i(TAG, "ACL recovery complete; reenabled=$reenabled")
            }
        }
    }

    private fun getOrCreateL2cap(handle: Int, h: UsbBtHci): L2capLayer {
        l2capLayers[handle]?.let { return it }
        return synchronized(l2capLayers) {
            l2capLayers[handle] ?: run {
                val l2cap = L2capLayer(aclHandle = handle, hci = h, aclMtu = h.aclDataPacketLength)
                l2cap.registerSdpServer { currentSdpRecords() }
                l2cap.registerService(HciProtocol.L2CAP_PSM_RFCOMM) { channel ->
                    val rfcomm = RfcommLayer(l2cap, channel, initiator = false)
                    rfcommLayers[handle] = rfcomm
                    rfcomm.acceptInboundDlc = { serverChannel ->
                        synchronized(serverLock) { registeredServers.containsKey(serverChannel) }
                    }
                    rfcomm.onDlcOpened = { dlc ->
                        val srv = synchronized(serverLock) { registeredServers[dlc.serverChannel] }
                        if (srv == null) {
                            UsbBtLog.w(TAG, "Inbound RFCOMM DLC ch=${dlc.serverChannel} has no server; closing")
                            rfcomm.closeDlc(dlc)
                        } else {
                            aclRefCount.getOrPut(handle) { AtomicInteger(0) }.incrementAndGet()
                            val remoteAddr = aclAddrByHandle[handle] ?: ""
                            val dlcClosed = AtomicBoolean(false)
                            val openDlc = OpenDlc(
                                aclHandle = handle,
                                remoteAddress = remoteAddr,
                                rfcomm = rfcomm,
                                dlc = dlc,
                                serverChannel = dlc.serverChannel,
                                onClose = {
                                    if (dlcClosed.compareAndSet(false, true)) {
                                        closeDlcAndRelease(handle, rfcomm, dlc)
                                    }
                                },
                            )
                            srv.onAccepted(openDlc)
                        }
                    }
                    rfcomm.onDlcClosed = { closedDlci ->
                        dlcCloseListeners.remove(handle to closedDlci)?.invoke()
                    }
                    { payload -> rfcomm.onRfcommFrame(payload) }
                }
                l2capLayers[handle] = l2cap
                l2cap
            }
        }
    }

    private fun releaseAclRef(handle: Int) {
        val remaining = aclRefCount[handle]?.decrementAndGet() ?: 0
        val noDlcs = rfcommLayers[handle]?.activeDlcs?.isEmpty() != false
        if (remaining <= 0 && noDlcs) {
            forceDropAcl(handle)
        }
    }

    private fun forceDropAcl(handle: Int) {
        aclRefCount.remove(handle)
        val addr = aclAddrByHandle.remove(handle)
        if (addr != null) {
            aclHandleByAddr.remove(addr)
        } else {
            aclHandleByAddr.entries.find { it.value == handle }?.let { aclHandleByAddr.remove(it.key) }
        }
        inboundHandles.remove(handle)
        encryptedHandles.remove(handle)
        authenticationLocks.remove(handle)
        authenticationStatus.remove(handle)
        rfcommLayers.remove(handle)?.let { runCatching { it.close() } }
        l2capLayers.remove(handle)?.let { runCatching { it.close() } }
        notifyDlcClosuresForHandle(handle)
        val h = synchronized(lock) { hci } ?: return
        runCatching { h.sendCommand(OP_DISCONNECT, encodeDisconnect(handle)) }
        UsbBtLog.i(TAG, "ACL down: handle=0x${handle.toString(16)}")
    }

    private fun onPeerDisconnected(handle: Int) {
        inboundHandles.remove(handle)
        aclRefCount.remove(handle)
        val addr = aclAddrByHandle.remove(handle)
        if (addr != null) {
            aclHandleByAddr.remove(addr)
        } else {
            aclHandleByAddr.entries.find { it.value == handle }?.let { aclHandleByAddr.remove(it.key) }
        }
        rfcommLayers.remove(handle)?.let { runCatching { it.close() } }
        l2capLayers.remove(handle)?.let { runCatching { it.close() } }
        encryptedHandles.remove(handle)
        authenticationStatus[handle] = -1
        authLatches.remove(handle)?.countDown()
        encryptLatches.remove(handle)?.countDown()
        notifyDlcClosuresForHandle(handle)
        UsbBtLog.i(TAG, "ACL down (peer disconnected): handle=0x${handle.toString(16)}")
        if (addr != null) {
            onPeerAclChanged?.invoke(false, addr)
        }
    }

    private fun notifyDlcClosuresForHandle(handle: Int) {
        val keys = dlcCloseListeners.keys.filter { it.first == handle }
        for (key in keys) {
            dlcCloseListeners.remove(key)?.invoke()
        }
    }

    private fun authenticateAndEncrypt(h: UsbBtHci, handle: Int, timeoutMs: Long = 35_000L): Unit =
        synchronized(authenticationLocks.getOrPut(handle) { Any() }) {
            if (encryptedHandles[handle] == true) return
            authenticationStatus.remove(handle)
            val authLatch = CountDownLatch(1)
            authLatches[handle] = authLatch
            try {
                val authRes = h.sendCommand(OP_AUTHENTICATION_REQUESTED, encodeAuthenticationRequested(handle))
                UsbBtLog.i(TAG, "Authentication_Requested for handle=0x${handle.toString(16)}: $authRes")
                if (authRes is UsbBtHci.HciResult.Ok) {
                    if (!authLatch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                        throw IOException("蓝牙配对确认超时")
                    }
                    if (authenticationStatus[handle] != 0) {
                        throw IOException("蓝牙认证失败：status=0x${authenticationStatus[handle]?.toString(16)}")
                    }
                } else {
                    throw IOException("发起蓝牙认证失败：$authRes")
                }
            } finally {
                authLatches.remove(handle)
            }

            if (encryptedHandles[handle] == true) return

            val encryptLatch = CountDownLatch(1)
            encryptLatches[handle] = encryptLatch
            try {
                val encRes = h.sendCommand(OP_SET_CONNECTION_ENCRYPTION, encodeSetConnectionEncryption(handle, true))
                UsbBtLog.i(TAG, "Set_Connection_Encryption for handle=0x${handle.toString(16)}: $encRes")
                if (encRes is UsbBtHci.HciResult.Ok) {
                    encryptLatch.await(5_000L, TimeUnit.MILLISECONDS)
                }
                if (encryptedHandles[handle] != true) {
                    throw IOException("蓝牙链路加密未建立")
                }
            } finally {
                encryptLatches.remove(handle)
            }
        }

    // ------------------------------------------------------------------
    // HCI 事件泵与 ACL 接收泵
    // ------------------------------------------------------------------

    private fun startPump(h: UsbBtHci) {
        if (!pumpRunning.compareAndSet(false, true)) return
        eventPumpThread = Thread({
            while (pumpRunning.get()) {
                val event = runCatching { h.pollEvent(100) }.getOrNull() ?: continue
                pairingAgent?.onEvent(event)
                when (event.code) {
                    EVT_CONNECTION_REQUEST -> {
                        val req = parseConnectionRequest(event)
                        if (req != null) {
                            UsbBtLog.i(
                                TAG,
                                "incoming connection request from ${maskAddr(req.bdAddr)} linkType=${req.linkType} CoD=0x${req.classOfDevice.toString(16)}",
                            )
                            if (req.linkType == 1) {
                                val acceptCmd = encodeAcceptConnection(req.rawAddr)
                                val res = h.sendCommand(OP_ACCEPT_CONNECTION_REQUEST, acceptCmd)
                                UsbBtLog.i(TAG, "accept connection result for ${maskAddr(req.bdAddr)}: $res")
                            }
                        }
                    }
                    EVT_CONNECTION_COMPLETE -> {
                        val cc = parseConnectionComplete(event)
                        if (cc != null && cc.bdAddr != null) {
                            val key = cc.bdAddr.uppercase()
                            if (cc.status == 0) {
                                aclHandleByAddr[key] = cc.handle
                                aclAddrByHandle[cc.handle] = key
                                val wasOutbound = pendingAcl[key] != null
                                if (!wasOutbound) {
                                    inboundHandles.add(cc.handle)
                                }
                                if (cc.encryptionEnabled) {
                                    encryptedHandles[cc.handle] = true
                                }
                                getOrCreateL2cap(cc.handle, h)
                                UsbBtLog.i(
                                    TAG,
                                    "ACL up: ${maskAddr(key)} handle=0x${cc.handle.toString(16)} encrypted=${cc.encryptionEnabled} outbound=$wasOutbound",
                                )
                                if (!wasOutbound) {
                                    onPeerAclChanged?.invoke(true, key)
                                }
                            } else {
                                UsbBtLog.w(TAG, "ACL connection failed: ${maskAddr(key)} status=0x${cc.status.toString(16)}")
                            }
                            pendingAcl[key]?.let { pending ->
                                pending.handle = cc.handle
                                pending.status = cc.status
                                pending.latch.countDown()
                            }
                        }
                    }
                    EVT_AUTHENTICATION_COMPLETE -> {
                        if (event.params.size >= 3) {
                            val status = event.params[0].toInt() and 0xFF
                            val handle = (event.params[1].toInt() and 0xFF) or
                                (((event.params[2].toInt() and 0xFF) and 0x0F) shl 8)
                            UsbBtLog.i(TAG, "HCI auth complete handle=0x${handle.toString(16)} status=0x${status.toString(16)}")
                            if (status != 0x0c) {
                                authenticationStatus[handle] = status
                                authLatches[handle]?.countDown()
                            }
                        }
                    }
                    EVT_ENCRYPTION_CHANGE -> {
                        if (event.params.size >= 4) {
                            val status = event.params[0].toInt() and 0xFF
                            val handle = (event.params[1].toInt() and 0xFF) or
                                (((event.params[2].toInt() and 0xFF) and 0x0F) shl 8)
                            val enabled = event.params[3].toInt() and 0xFF
                            UsbBtLog.i(TAG, "HCI encryption change handle=0x${handle.toString(16)} status=0x${status.toString(16)} enabled=$enabled")
                            if (status == 0 && enabled != 0) {
                                encryptedHandles[handle] = true
                            }
                            encryptLatches[handle]?.countDown()
                        }
                    }
                    EVT_DISCONNECTION_COMPLETE -> {
                        val dc = parseDisconnectionComplete(event)
                        if (dc != null && dc.status == 0) {
                            UsbBtLog.i(TAG, "ACL disconnected: handle=0x${dc.handle.toString(16)} reason=0x${dc.reason.toString(16)}")
                            onPeerDisconnected(dc.handle)
                        }
                    }
                }
            }
        }, "OpenHC-UsbBtEventPump").apply {
            isDaemon = true
            start()
        }

        aclPumpThread = Thread({
            while (pumpRunning.get()) {
                if (aclHandleByAddr.isEmpty()) {
                    try {
                        Thread.sleep(200)
                    } catch (_: InterruptedException) {
                        break
                    }
                    continue
                }
                val packets = runCatching { h.pollAclPackets(50) }.getOrNull()
                if (!packets.isNullOrEmpty()) {
                    for (acl in packets) {
                        l2capLayers[acl.handle]?.onAclPacket(acl)
                    }
                }
            }
        }, "OpenHC-UsbBtAclPump").apply {
            isDaemon = true
            start()
        }
    }

    private fun shutdownInternal(unregisterReceivers: Boolean, gracefulRadioOff: Boolean): String = synchronized(shutdownLock) {
        val wasActive = isEnabled() || synchronized(lock) { hci != null || activeDevice != null } || pumpRunning.get()
        val closingHci = synchronized(lock) { hci }
        val shutdownResults = mutableListOf<String>()

        val closingPairingAgent = pairingAgent
        pairingAgent = null
        closingPairingAgent?.stop()

        if (closingHci != null && gracefulRadioOff) {
            rfcommLayers.values.toList().forEach { runCatching { it.close() } }
            val handles = aclHandleByAddr.values.toSet()
            handles.forEach { handle ->
                runCatching { closingHci.sendCommand(OP_DISCONNECT, encodeDisconnect(handle), timeoutMs = 1_000) }
            }
            runCatching { closingHci.sendCommand(OP_WRITE_SCAN_ENABLE, byteArrayOf(0), timeoutMs = 1_000) }
            runCatching { closingHci.sendCommand(OP_RESET, byteArrayOf(), timeoutMs = 1_000) }
        }

        pumpRunning.set(false)
        eventPumpThread?.interrupt()
        runCatching { eventPumpThread?.join(300) }
        eventPumpThread = null
        aclPumpThread?.interrupt()
        runCatching { aclPumpThread?.join(300) }
        aclPumpThread = null

        if (unregisterReceivers) {
            runCatching { usbReceivers?.close() }
            usbReceivers = null
        }
        awaitingPermission.set(false)

        val detachedHci = synchronized(lock) {
            val toClose = hci
            hci = null
            activeDevice = null
            localBdAddr = null
            dongleLabel = null
            initSteps = emptyList()
            toClose
        }
        detachedHci?.let { runCatching { it.close() } }

        synchronized(serverLock) { registeredServers.clear() }
        rfcommLayers.values.forEach { runCatching { it.close() } }
        rfcommLayers.clear()
        l2capLayers.values.forEach { runCatching { it.close() } }
        l2capLayers.clear()

        val allHandles = aclHandleByAddr.values.toSet()
        allHandles.forEach { notifyDlcClosuresForHandle(it) }
        dlcCloseListeners.clear()
        aclHandleByAddr.clear()
        aclAddrByHandle.clear()
        aclRefCount.clear()
        inboundHandles.clear()
        pendingAcl.clear()
        encryptedHandles.clear()
        authLatches.values.forEach { it.countDown() }
        authLatches.clear()
        encryptLatches.values.forEach { it.countDown() }
        encryptLatches.clear()
        authenticationLocks.clear()
        authenticationStatus.clear()
        aclRecoveryPolicy.reset()

        if (wasActive) {
            UsbBtLog.i(TAG, "USB Bluetooth shut down")
        }
        shutdownResults.joinToString(" ")
    }

    // ------------------------------------------------------------------
    // USB 广播监听
    // ------------------------------------------------------------------

    private fun ensureUsbReceivers() {
        if (usbReceivers != null) return
        val permissionAction = UsbBtDongleDetector.permissionAction(appContext.packageName)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    permissionAction -> {
                        val device = deviceExtra(intent)
                        val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                        UsbBtLog.i(TAG, "USB permission result: granted=$granted device=${device?.deviceName}")
                        if (granted && device != null && detector.identify(device) != null) {
                            Thread({
                                runCatching { enable() }
                                    .onFailure { UsbBtLog.w(TAG, "permission retry enable failed", it) }
                            }, "OpenHC-UsbBtPermRetry").apply {
                                isDaemon = true
                                start()
                            }
                        } else {
                            awaitingPermission.set(false)
                            if (!granted) {
                                lastError = "用户拒绝了外置 USB 蓝牙的 USB 权限"
                            }
                        }
                    }
                    UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                        val device = deviceExtra(intent)
                        if (device != null && detector.identify(device) != null) {
                            UsbBtLog.i(TAG, "USB Bluetooth dongle attached: ${device.deviceName}")
                            Thread({
                                runCatching { enable() }
                                    .onFailure { UsbBtLog.w(TAG, "attach enable failed", it) }
                            }, "OpenHC-UsbBtAttach").apply {
                                isDaemon = true
                                start()
                            }
                        }
                    }
                    UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                        val device = deviceExtra(intent) ?: return
                        val currentActive = synchronized(lock) { activeDevice }
                        val isTargetDongle = if (currentActive != null) {
                            device.vendorId == currentActive.vendorId &&
                                device.productId == currentActive.productId &&
                                (device.deviceId == currentActive.deviceId || device.deviceName == currentActive.deviceName)
                        } else {
                            detector.identify(device) != null
                        }
                        if (isTargetDongle) {
                            UsbBtLog.i(TAG, "USB Bluetooth dongle detached: ${device.deviceName}")
                            lastError = "外置 USB 蓝牙适配器已拔出"
                            Thread({
                                runCatching { shutdown(unregisterReceivers = false) }
                                    .onFailure { UsbBtLog.w(TAG, "detach shutdown failed", it) }
                            }, "OpenHC-UsbBtDetach").apply {
                                isDaemon = true
                                start()
                            }
                        }
                    }
                }
            }
        }
        val filter = IntentFilter(permissionAction).apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            appContext.registerReceiver(receiver, filter)
        }
        usbReceivers = Closeable {
            runCatching { appContext.unregisterReceiver(receiver) }
        }
    }

    private fun deviceExtra(intent: Intent): UsbDevice? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }

    private fun maskAddr(addr: String?): String {
        if (addr == null) return "null"
        val up = addr.trim().uppercase()
        return if (up.length == 17) "${up.substring(0, 2)}:**:**:**:${up.substring(12)}" else up
    }
}
