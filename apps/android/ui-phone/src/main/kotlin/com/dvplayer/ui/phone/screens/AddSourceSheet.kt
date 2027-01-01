package com.dvplayer.ui.phone.screens

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.dvplayer.core.PlexLogin
import com.dvplayer.core.PlexLoginException
import com.dvplayer.core.PlexServer
import com.dvplayer.core.SourceConfig
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvRadius
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.design.clickableNoRipple
import com.dvplayer.design.pressScale
import com.dvplayer.data.SourceAddress
import com.dvplayer.data.sourceKindLabel
import com.dvplayer.data.LibraryCollageOptions
import com.dvplayer.data.LibraryCollageStyle
import com.dvplayer.data.lockedSourceKind
import com.dvplayer.ui.phone.data.SourceKindCatalog
import com.dvplayer.ui.phone.ui.DvPill
import com.dvplayer.ui.phone.ui.SecretRevealToggle
import com.dvplayer.ui.phone.ui.imeBringIntoView
import com.dvplayer.ui.phone.ui.rememberSecretReveal
import com.dvplayer.ui.phone.screens.cloud.CloudLoginPanel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * 添加 / 编辑媒体源的底部抽屉。
 *
 * 从底部弹起（spring 滑入 + 蒙层淡入），往下拖标题上方那道handle 或点蒙层可以收起；
 * 收起动画走完才回调 [onDismiss] / [onConfirm]，所以关闭过程也是连贯的。
 *
 * [initial] 不为空就是编辑：名称、种类、地址、用户名预填，`id` / `dataDir` / `proxy`
 * 原样保留。密码以脱敏形态回显已存值（点眼睛可查明文），不动它即沿用原凭据；
 * 保存时框内为空按「不修改」处理、沿用配置里那份，避免把密码误清掉。
 *
 * 密码还是走 [SourceConfig.password]（明文进 SharedPreferences）——这是现有契约，
 * 核心的 emby 适配器从配置里读。SMB / WebDAV 的凭据才走 Keystore 加密的
 * `CredentialStore`。改这条要动 Rust 侧，不在这一批。
 */
@Composable
fun AddSourceSheet(
    onDismiss: () -> Unit,
    /** 回调参数依次是源配置、海报墙选项、是否设为隐私、本次隐私密码（空即免密）；返回非空错误文案则保留表单与输入。 */
    onConfirm: suspend (SourceConfig, LibraryCollageOptions, Boolean, String) -> String?,
    initial: SourceConfig? = null,
    /** 新增时「添加」弹框选中的类型；编辑时以 [initial] 为准。 */
    presetKind: String? = null,
    initialCollage: LibraryCollageOptions = LibraryCollageOptions(),
    /**
     * 从隐私管理弹层编辑隐藏源时为 true：隐私开关锁定为开且不渲染密码区，
     * 保存只更新源配置，不修改原隐私记录。
     */
    privacyLocked: Boolean = false,
) {
    val p = DvTheme.palette
    val editing = initial != null
    // 旧配置里飞牛可能写成 `feiniu`，抽屉里统一归到 `fnos` 这一档。
    // 新增类型由「添加」弹框选定，表单里不再切类型。
    val startingKind = if (initial != null) {
        initial.kind.let { if (it.equals("feiniu", true)) "fnos" else it.lowercase() }
    } else {
        SourceKindCatalog.normalize(presetKind ?: "emby")
    }
    var kind by remember { mutableStateOf(startingKind) }
    var onlineScrape by remember { mutableStateOf(initial?.onlineScrape ?: false) }
    var name by remember {
        mutableStateOf(
            initial?.name
                ?: if (startingKind == "local" || startingKind == "p115" || startingKind == "quark") {
                    sourceKindLabel(startingKind)
                } else {
                    ""
                },
        )
    }
    // 地址拆成「协议 / 主机 / 端口」三栏：手机上敲 `http://` 很费劲，而且从
    // 别处复制来的地址通常已经带了协议，粘进主机栏也能自动拆开。
    // 本地 / STRM 的 base 是文件系统路径而非 URL（SourceAddress.parse 会在第一个
    // `/` 处截断，纯路径解析为 null），目录栏直接种 base 原文，见 [formDirSeed]。
    val localSeed = isLocalFormKind(startingKind)
    val initialParts = remember {
        if (localSeed) null else SourceAddress.parse(initial?.base.orEmpty())
    }
    var scheme by remember {
        mutableStateOf(initialParts?.scheme ?: "http")
    }
    var host by remember { mutableStateOf(formDirSeed(initial, initialParts)) }
    var portText by remember {
        mutableStateOf(initialParts?.port?.toString().orEmpty())
    }
    // 上一次地址栏里的文本。用来区分「逐字符输入」和「整段粘贴」：只有粘贴
    // （一次跳变很多）才拆进三栏，逐字符输入时拆会把后面的字符接到错的地方。
    var lastHostTyped by remember { mutableStateOf(host) }
    // 网络源的备用线路：每行和主线路一样拆成「协议 / 主机 / 端口」，
    // 免得在小屏上改一条长 URL。平时收进一张摘要卡，点开才展开编辑。
    var extraLines by remember {
        mutableStateOf(
            initial?.lines.orEmpty().map { url ->
                lineDraftOf(url, initial?.lineNames?.get(url).orEmpty())
            },
        )
    }
    var mainLineName by remember {
        mutableStateOf(initial?.let { it.lineNames[it.base] }.orEmpty())
    }
    var linesExpanded by remember { mutableStateOf(false) }
    // 刚添加的那一行：展开后请求焦点，键盘直接弹出来。
    var focusLineId by remember { mutableStateOf<String?>(null) }
    // 本地源的多目录：第一行就是 `base`，第二个起放这里；保存时多目录再拼成
    // `paths`（和桌面一致：单目录只写 base，paths 留空）。
    var moreDirs by remember { mutableStateOf(initial?.paths?.drop(1).orEmpty()) }
    var userName by remember { mutableStateOf(initial?.username.orEmpty()) }
    // 编辑时回显已存密码（框内脱敏、点眼睛可看明文）；新增时为空。保存语义见
    // submit()：不动它 / 清空都沿用原密码，填了新值才覆盖。
    var pass by remember { mutableStateOf(initial?.password.orEmpty()) }
    var proxy by remember { mutableStateOf(initial?.proxy.orEmpty()) }
    // 默认沿用旧行为：接受自签名证书（mpv 的 tls-verify=no）。只有 https 源才显示。
    var allowSelfSigned by remember { mutableStateOf(initial?.allowSelfSigned ?: true) }
    // 普通表单只服务可见源，隐私开关默认关；隐私密码独立于登录密码，空字符串即免密。
    var privateEnabled by remember { mutableStateOf(privacyLocked) }
    var privacyPassword by remember { mutableStateOf("") }
    var submitError by remember { mutableStateOf<String?>(null) }
    var collage by remember(initial?.id, initialCollage) { mutableStateOf(initialCollage) }
    var collageStyleExpanded by remember { mutableStateOf(false) }

    // Plex 网页登录：会话、返回的服务器、选中项、状态行。
    var plexSession by remember { mutableStateOf<String?>(null) }
    var plexServers by remember { mutableStateOf<List<PlexServer>>(emptyList()) }
    var plexSelected by remember { mutableStateOf("") }
    var plexStatus by remember { mutableStateOf<String?>(null) }
    var plexStatusIsError by remember { mutableStateOf(false) }

    // 面板不走 dismiss() 也被销毁时（导航切走 / 父视图移除）的兜底清理：
    // 此时组合的 scope 正随组合一起拆掉，靠不住，只能另发清理——cancel
    // 幂等，失败还有核心的 TTL（600s）兜底。正常关闭仍走 dismiss()。
    DisposableEffect(Unit) {
        onDispose {
            plexSession?.let { session ->
                GlobalScope.launch(Dispatchers.IO) { PlexLogin.cancel(session) }
            }
        }
    }

    val isLocal = kind == "local" || kind == "strm"
    // Plex 没有账号密码，也不让手填地址：登录后由核心带出主地址和全部线路。
    val isPlex = kind == "plex"
    // 网盘源没有地址 / 用户名密码：扫码或粘贴 Cookie，凭据写 Keystore。
    val isCloud = kind == "p115" || kind == "quark"
    var cloudCredential by remember(kind) { mutableStateOf(initial?.credential.orEmpty()) }
    var cloudAccount by remember(kind) { mutableStateOf(initial?.account.orEmpty()) }
    // 拼成核心要的完整 URL；本地源直接用目录原文。
    //
    // 新建时端口留空按类型补默认端口（Emby 8096、FnOS 8005）；编辑已有源时
    // 不补，免得把原来不带端口的老配置（80 / 443 反代）改成别的端口。
    val base = if (isLocal || isCloud) {
        host
    } else {
        SourceAddress.compose(
            scheme = scheme,
            host = host,
            portText = portText,
            fallbackPort = if (editing) null else SourceAddress.defaultPort(kind),
        )
    }
    val addressError = if (isLocal || isCloud) null else SourceAddress.validate(host, portText)
    // 备用线路同样要能解析；任何一条不合法就不让提交，并就地标出来。
    val lineErrors = extraLines.map { SourceAddress.validate(it.host, it.port) }
    // Plex / Emby / Jellyfin 登录后会由核心回报服务器名；无需强迫用户填写占位名称。
    val usesServerName = kind == "plex" || kind == "emby" || kind == "jellyfin"
    val canSubmit = if (isCloud) {
        name.isNotBlank() && cloudCredential.isNotBlank()
    } else {
        (name.isNotBlank() || usesServerName) && host.isNotBlank() &&
            addressError == null && lineErrors.all { it == null }
    }

    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    // 0 = 完全收起，1 = 完全展开。拖动时直接改这个值，面板位置和蒙层透明度都跟着走。
    val progress = remember { Animatable(0f) }
    // 从类型弹框翻过来：新增时表单以 90° 侧面进入，编辑直接正面出现。
    val flip = remember { Animatable(if (presetKind != null && initial == null) 1f else 0f) }
    var sheetHeight by remember { mutableIntStateOf(0) }
    var closing by remember { mutableStateOf(false) }

    // ---- 本地源（local / strm）：选择文件夹与存储权限 ----
    // 选夹结果回填到哪一行：0 = 主目录（base），n >= 1 = moreDirs[n-1]。
    var pickerTarget by remember { mutableStateOf(0) }
    // 最近一次选夹 / 提交给出的目录校验错误；null = 通过或尚未校验。
    var localError by remember { mutableStateOf<String?>(null) }
    // Android 11+ 的「所有文件访问」没有结果回调：打开设置页后置位，
    // 回前台（ON_RESUME）时重校验目录。
    var awaitingAllFilesReturn by remember { mutableStateOf(false) }
    // 权限态修订号：授权弹窗回结果 / 从设置页回前台时 +1，驱动权限相关
    // 展示重算（isExternalStorageManager 是 binder 调用，不随每次重组跑）。
    var permissionTick by remember { mutableIntStateOf(0) }
    // 当前共享存储读权限态（按 permissionTick 缓存，别在每次重组里查）。
    val storageReadGranted = remember(permissionTick) { hasSharedStorageRead(context) }

    /** 重校验表单里所有非空目录；返回第一条错误（null = 都可用）。 */
    fun revalidateLocalDirs(): String? =
        ((listOf(host) + moreDirs).map { it.trim() }.filter { it.isNotEmpty() })
            .firstNotNullOfOrNull { checkPhoneLocalDir(it) }

    // 运行时权限弹窗（Android 10 及以下）：回结果立刻重校验目录。
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        permissionTick++
        localError = if (granted) {
            revalidateLocalDirs()
        } else {
            "未授予存储权限，读不到共享存储目录"
        }
    }

    /**
     * 申请共享存储读权限：Android 11+ 跳「所有文件访问」设置页（核心要扫目录
     * 里的任意文件——视频、.strm、.nfo——仅媒体读取权限不够），回前台由
     * ON_RESUME 观察者重校验；更早的版本弹系统运行时权限对话框。
     */
    fun requestSharedStorageRead() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            awaitingAllFilesReturn = true
            val opened = runCatching {
                context.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:${context.packageName}"),
                    ),
                )
            }.isSuccess || runCatching {
                context.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }.isSuccess
            if (!opened) {
                awaitingAllFilesReturn = false
                localError = "打不开「所有文件访问」设置页，请到系统设置里手动开启"
            }
        } else {
            permissionLauncher.launch(android.Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    // 系统文件夹选择器（SAF）：选中后把 tree URI 映射回文件系统路径填入；
    // 共享存储还读不到时直接进授权流，不留「选了也用不了」的假入口。
    val treePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val path = treeUriToFilePath(uri)
        if (path == null) {
            localError = "该文件夹无法自动映射成路径，请手动填写 /sdcard/... 形式的绝对路径"
            return@rememberLauncherForActivityResult
        }
        if (pickerTarget == 0) {
            host = path
        } else {
            val index = pickerTarget - 1
            if (index < moreDirs.size) {
                moreDirs = moreDirs.toMutableList().also { it[index] = path }
            }
        }
        localError = null
        // 选完夹立即查可读性；共享存储还没授权才先引导授权（回前台再校验），
        // 已授权时别再把人弹去设置页。
        if (needsStoragePermission(path, context) && !storageReadGranted) {
            requestSharedStorageRead()
        } else {
            localError = checkPhoneLocalDir(path)
        }
    }

    // 从「所有文件访问」设置页回前台（无结果回调）：重校验并刷新报错。
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && awaitingAllFilesReturn) {
                awaitingAllFilesReturn = false
                permissionTick++
                localError = revalidateLocalDirs()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    /** 按核心给的间隔轮询登录，直到授权 / 过期 / 关闭面板。 */
    fun pollPlex(session: String, firstDelayMs: Int = 2000) {
        scope.launch {
            var delay = firstDelayMs.coerceAtLeast(1000)
            while (plexSession == session) {
                kotlinx.coroutines.delay(delay.toLong())
                if (plexSession != session) return@launch
                // 一次网络抖动不该让整次登录作废：PIN 有 5 分钟，退避重试。
                // 只有会话失效 / 需要重新授权才结束（和 mac `isFatalForLogin` 同一条）。
                val fatalCodes = setOf("SESSION_UNKNOWN", "NEEDS_AUTH", "INVALID_ARGUMENT")
                val poll = try {
                    // PlexLogin 的所有方法都是阻塞 JNI 调用，必须离开主线程。
                    withContext(Dispatchers.IO) { PlexLogin.poll(session) }
                } catch (err: Exception) {
                    val code = (err as? PlexLoginException)?.code
                    if (code !in fatalCodes) {
                        plexStatus = "网络暂时不可用，正在重试…"
                        plexStatusIsError = false
                        delay = (delay * 2).coerceIn(1500, 5000)
                        continue
                    }
                    plexStatus = "登录状态读取失败：${err.message}"
                    plexStatusIsError = true
                    plexSession = null
                    return@launch
                }
                if (poll.isAuthorized) {
                    plexServers = poll.servers
                    plexSession = null
                    // 和 macOS / Windows 对齐：授权成功后把核心会话也丢掉，
                    // 服务器列表已经拿到，不再留着让核心白轮询。
                    withContext(Dispatchers.IO) { PlexLogin.cancel(session) }
                    plexStatus = if (poll.servers.isEmpty()) {
                        "登录成功，但这个账号没有可见的 Plex 服务器。"
                    } else {
                        "已登录，找到 ${poll.servers.size} 台服务器。"
                    }
                    plexStatusIsError = poll.servers.isEmpty()
                    val preferred = poll.servers.indexOfFirst { it.online }.let {
                        if (it >= 0) it else 0
                    }
                    poll.servers.getOrNull(preferred)?.let { server ->
                        plexSelected = server.machineId
                        SourceAddress.parse(server.base)?.let { parts ->
                            scheme = parts.scheme
                            host = parts.host
                            portText = parts.port?.toString().orEmpty()
                        }
                        pass = server.token
                        extraLines = server.lines.map { lineDraftOf(it) }
                        mainLineName = ""
                    }
                    return@launch
                }
                if (poll.isExpired) {
                    plexStatus = "登录已超时，请重新点「登录 Plex」。"
                    plexStatusIsError = true
                    plexSession = null
                    return@launch
                }
                delay = poll.pollAfterMs.coerceIn(1000, 30_000)
            }
        }
    }

    fun dismiss(confirm: SourceConfig? = null) {
        if (closing) return
        closing = true
        val confirmedCollage = collage
        val confirmedPrivate = if (privacyLocked) true else privateEnabled
        val confirmedPrivacyPassword = if (!privacyLocked && privateEnabled) privacyPassword else ""
        scope.launch {
            // 和 macOS / Windows 对齐：关掉面板就把进行中的 Plex 登录会话丢掉。
            plexSession?.let { session ->
                plexSession = null
                withContext(Dispatchers.IO) { PlexLogin.cancel(session) }
            }
            progress.animateTo(0f, tween(230, easing = FastOutLinearInEasing))
            if (confirm != null) {
                val error = onConfirm(confirm, confirmedCollage, confirmedPrivate, confirmedPrivacyPassword)
                if (error != null) {
                    submitError = error
                    closing = false
                    progress.animateTo(
                        1f,
                        spring(dampingRatio = 0.88f, stiffness = Spring.StiffnessMedium),
                    )
                }
            } else {
                onDismiss()
            }
        }
    }

    fun submit() {
        if (!canSubmit) return
        submitError = null
        // 编辑已有源时类型锁定：沿用原类型（含 feiniu 旧别名），只有新增才用
        // 弹框里选的类型。#26 的规则，和 DvRepository 保存前的兜底同一份。
        val savedKind = lockedSourceKind(initial, kind)
        val savedLocal = savedKind == "local" || savedKind == "strm"
        val savedPlex = savedKind == "plex"
        // 本地源先把目录清单理干净：去空白、去重，第一个当 base。
        val dirs = if (savedLocal) {
            (listOf(base) + moreDirs).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        } else {
            emptyList()
        }
        // 本地源保存前校验目录可读性（TV 端同口径）：读不到就就地拦下并给出
        // 授权入口，不做「保存了再连失败」的假失败。共享存储整体没授权时也
        // 拦——个别版本 listFiles() 对无权限目录返回空表而不是 null，光靠
        // checkPhoneLocalDir 拦不住。
        if (savedLocal) {
            val error = dirs.firstNotNullOfOrNull { checkPhoneLocalDir(it) }
                ?: if (dirs.any { needsStoragePermission(it, context) } &&
                    !hasSharedStorageRead(context)
                ) {
                    "读不到共享存储目录：请先授予存储权限（见下方「去授权」）"
                } else {
                    null
                }
            if (error != null) {
                localError = error
                return
            }
        }
        localError = null
        dismiss(
            SourceConfig(
                id = initial?.id ?: "s-" + UUID.randomUUID().toString().take(8),
                name = name.trim(),
                kind = savedKind,
                base = dirs.firstOrNull() ?: base.trim(),
                // 单目录只写 base（paths 为空），多目录才把全部路径存下来。
                paths = if (dirs.size > 1) dirs else emptyList(),
                username = if (isCloud) "" else userName.trim(),
                // 密码框已脱敏回显原值：不动它保存即沿用原凭据；框内被清空也按
                // 「不修改」处理（沿用旧密码），只有真正填了新值才覆盖。
                password = if (isCloud) "" else if (editing && pass.isEmpty()) initial!!.password else pass,
                dataDir = initial?.dataDir.orEmpty(),
                proxy = proxy.trim(),
                allowSelfSigned = allowSelfSigned,
                // 备用线路也统一拼成完整 URL，去掉空行、和主线路重复的。
                lines = if (savedLocal || isCloud) {
                    emptyList()
                } else {
                    val fallback = if (editing) null else SourceAddress.defaultPort(savedKind)
                    extraLines.map { it.toUrl(fallback) }
                        .filter { it.isNotBlank() && it != base.trim() }
                        .distinct()
                },
                credential = if (isCloud) cloudCredential else "",
                account = if (isCloud) cloudAccount else "",
                // 别名以 URL 为键：切线路 / 自动换线不会让名字错位。
                // Plex 的线路由登录带出、表单里没有别名输入：保留已有别名。
                onlineScrape = savedKind == "strm" && onlineScrape,
                lineNames = if (savedLocal || isCloud) {
                    emptyMap()
                } else if (savedPlex) {
                    initial?.lineNames.orEmpty()
                } else {
                    buildMap {
                        val primary = base.trim()
                        val primaryName = mainLineName.trim()
                        if (primary.isNotEmpty() && primaryName.isNotEmpty()) {
                            put(primary, primaryName)
                        }
                        val fallback = if (editing) null else SourceAddress.defaultPort(savedKind)
                        extraLines.forEach { draft ->
                            val url = draft.toUrl(fallback).trim()
                            val lineName = draft.name.trim()
                            if (url.isNotEmpty() && url != primary && lineName.isNotEmpty()) {
                                put(url, lineName)
                            }
                        }
                    }
                },
            ),
        )
    }

    BackHandler { dismiss() }
    LaunchedEffect(Unit) {
        progress.animateTo(
            targetValue = 1f,
            animationSpec = spring(dampingRatio = 0.88f, stiffness = Spring.StiffnessMedium),
        )
        if (flip.value > 0f) {
            flip.animateTo(0f, tween(300, easing = FastOutLinearInEasing))
        }
    }

    Box(Modifier.fillMaxSize()) {
        // 蒙层：跟抽屉一起淡入淡出，点它收起。
        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Color.Black.copy(
                        alpha = (if (p.isDark) 0.60f else 0.34f) * progress.value,
                    ),
                )
                .clickableNoRipple { dismiss() },
        )

        // 抽屉本体：让出键盘高度后再贴底，键盘弹起时整块抬上去。
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .imePadding(),
            contentAlignment = Alignment.BottomCenter,
        ) {
            val hostWidth = maxWidth
            // 高度跟着内容走：网络源多了代理一栏，一屏基本放得下；
            // 表单短（本地目录）时抽屉自己收，别留一大块空白。
            val maxSheetHeight = maxHeight * 0.92f
            val shape = RoundedCornerShape(topStart = DvRadius.Panel, topEnd = DvRadius.Panel)
            val surfaceTop = if (p.isDark) Color(0xFF171C26) else Color.White
            val footerBg = if (p.isDark) Color.White.copy(alpha = 0.06f) else Color.Black.copy(alpha = 0.045f)

            Column(
                modifier = Modifier
                    .widthIn(max = if (hostWidth < 600.dp) hostWidth else 620.dp)
                    .fillMaxWidth()
                    .heightIn(max = maxSheetHeight)
                    .onSizeChanged { sheetHeight = it.height }
                    .graphicsLayer {
                        translationY = (1f - progress.value) * size.height
                        rotationY = flip.value * 90f
                        cameraDistance = 16 * density
                    }
                    .clip(shape)
                    .drawBehind {
                        drawRect(Brush.verticalGradient(listOf(surfaceTop, p.surface)))
                        // 顶边 1dp 高光：中间亮、两头淡，和卡片、tab 胶囊一个语言。
                        drawRect(
                            brush = Brush.horizontalGradient(
                                listOf(
                                    Color.Transparent,
                                    Color.White.copy(
                                        alpha = if (p.isDark) 0.16f else 0.85f,
                                    ),
                                    Color.Transparent,
                                ),
                            ),
                            size = Size(size.width, 1.dp.toPx()),
                        )
                    }
                    .navigationBarsPadding(),
            ) {
                // 拖动把手：只有这一小块吃竖直拖动，里面的表单照常滚动。
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 9.dp, bottom = 7.dp)
                        .pointerInput(sheetHeight) {
                            if (sheetHeight <= 0) return@pointerInput
                            detectVerticalDragGestures(
                                onDragStart = { scope.launch { progress.stop() } },
                                onVerticalDrag = { change, drag ->
                                    change.consume()
                                    val next = (progress.value - drag / sheetHeight).coerceIn(0f, 1f)
                                    scope.launch { progress.snapTo(next) }
                                },
                                onDragEnd = {
                                    if (progress.value < 0.88f) {
                                        dismiss()
                                    } else {
                                        scope.launch {
                                            progress.animateTo(
                                                1f,
                                                spring(dampingRatio = 0.9f, stiffness = Spring.StiffnessMedium),
                                            )
                                        }
                                    }
                                },
                                onDragCancel = {
                                    scope.launch {
                                        progress.animateTo(1f, spring(stiffness = Spring.StiffnessMedium))
                                    }
                                },
                            )
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier
                            .size(width = 38.dp, height = 4.dp)
                            .clip(CircleShape)
                            .background(p.faint.copy(alpha = 0.45f)),
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 20.dp, end = 10.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            (if (editing) "编辑 " else "添加 ") + sourceKindLabel(kind),
                            style = DvType.SectionTitle,
                            color = p.text,
                        )
                        Text(
                            when {
                                editing && isCloud -> "重新扫码可换账号；不改就沿用已保存的登录"
                                editing -> "只改要改的，密码不变则保持原样"
                                // Plex 没有地址 / 密码可填：只有登录按钮。
                                isPlex -> "登录 Plex 后自动带出服务器与线路"
                                isCloud -> "扫码或粘贴 Cookie 登录网盘"
                                isLocal -> "本地目录直接读文件系统，不需要账号"
                                else -> "填服务器地址和账号"
                            },
                            style = DvType.Micro,
                            color = p.faint,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    Text(
                        "取消",
                        style = DvType.Micro,
                        color = p.muted,
                        modifier = Modifier
                            .clip(RoundedCornerShape(DvRadius.Control))
                            .clickableNoRipple { dismiss() }
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    )
                }

                Column(
                    modifier = Modifier
                        // fill = false：内容短时抽屉跟着收，留白不会被撑成一大块；
                        // 内容长（网络源含代理）时按 maxHeight 滚动。
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(9.dp),
                ) {

                    Field("名称", name, { name = it }, if (usesServerName) "留空使用服务器名称" else "名称")
                    if (isLocal) {
                        // 「选择文件夹」做成目录栏内的尾随图标：系统文件夹选择器
                        // （SAF），选中后映射成文件系统路径自动填入；共享存储还没
                        // 授权时直接进授权流。
                        Field(
                            "目录",
                            host,
                            { host = it },
                            "/sdcard/Movies",
                            trailing = {
                                Box(
                                    modifier = Modifier
                                        .semantics { contentDescription = "选择文件夹" }
                                        .clip(RoundedCornerShape(DvRadius.Control))
                                        .clickableNoRipple {
                                            pickerTarget = 0
                                            treePicker.launch(null)
                                        }
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    DvGlyph(DvGlyph.Folder, tint = p.accentInk, sizeDp = 16)
                                }
                            },
                        )
                    } else if (!isPlex && !isCloud) {
                        // 地址拆成「协议 / 主机 / 端口」：
                        // - 主机栏可以只写 `192.168.1.10`，也可以整段粘
                        //   `https://media.example.com:8096/web`，自动拆开；
                        // - 端口留空就用该协议的默认端口。
                        AddressFields(
                            scheme = scheme,
                            host = host,
                            port = portText,
                            kind = kind,
                            error = addressError,
                            onScheme = { scheme = it },
                            onHost = { value ->
                                // 整段粘进来的完整地址（`https://host:port/path`）或
                                // 「主机:端口」写法，拆进三栏，省得用户自己删协议和端口。
                                // 逐字符输入不拆：中途拆走端口，后面的字符会继续接在
                                // 主机栏里（`192.168.1.1` + `:8` 之后又接 `096`）。
                                val pasted = value.length > lastHostTyped.length + 1 ||
                                    !value.startsWith(lastHostTyped)
                                val parsed = SourceAddress.parse(value)
                                if (parsed != null && pasted && SourceAddress.shouldSplit(value)) {
                                    scheme = parsed.scheme
                                    host = parsed.host
                                    portText = parsed.port?.toString().orEmpty()
                                } else {
                                    host = value
                                }
                                lastHostTyped = host
                            },
                            onPort = { portText = it.filter(Char::isDigit) },
                        )
                        Field(
                            "主线路别名（可选）",
                            mainLineName,
                            { mainLineName = it },
                            "主线路",
                        )
                    }
                    if (isLocal) {
                        // 第二个目录起：一行一个，右侧「删除」。第一个目录（上面
                        // 那一栏）不能删，它是这个源的主目录。
                        moreDirs.forEachIndexed { index, dir ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(Modifier.weight(1f)) {
                                    Field(
                                        "目录 ${index + 2}",
                                        dir,
                                        { value ->
                                            moreDirs = moreDirs.toMutableList().also {
                                                it[index] = value
                                            }
                                        },
                                        "/sdcard/TV Shows",
                                        trailing = {
                                            Box(
                                                modifier = Modifier
                                                    .semantics { contentDescription = "选择文件夹" }
                                                    .clip(RoundedCornerShape(DvRadius.Control))
                                                    .clickableNoRipple {
                                                        pickerTarget = index + 1
                                                        treePicker.launch(null)
                                                    }
                                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                DvGlyph(DvGlyph.Folder, tint = p.accentInk, sizeDp = 16)
                                            }
                                        },
                                    )
                                }
                                Text(
                                    "删除",
                                    style = DvType.Micro,
                                    color = p.muted,
                                    modifier = Modifier
                                        .padding(start = 4.dp)
                                        .clip(RoundedCornerShape(DvRadius.Control))
                                        .clickableNoRipple {
                                            moreDirs = moreDirs.toMutableList().also {
                                                it.removeAt(index)
                                            }
                                        }
                                        .padding(horizontal = 8.dp, vertical = 10.dp),
                                )
                            }
                        }
                        Text(
                            "＋ 添加目录",
                            style = DvType.Micro,
                            color = p.accentInk,
                            modifier = Modifier
                                .clip(RoundedCornerShape(DvRadius.Control))
                                .clickableNoRipple { moreDirs = moreDirs + "" }
                                .padding(vertical = 6.dp, horizontal = 2.dp),
                        )
                        if (kind == "strm") {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text("联网刮削（TMDB，默认关）", style = DvType.Body, color = p.text)
                                    Text(
                                        "只在点「刮削」时请求 TMDB，不访问网盘。",
                                        style = DvType.Micro,
                                        color = p.faint,
                                    )
                                }
                                DvToggle(onlineScrape) { onlineScrape = it }
                            }
                        }
                        // 目录校验报错（选夹后 / 保存被拦时就地给出）；共享存储
                        // 还没授权时旁边放「去授权」入口，授权回来自动重校验。
                        val localErrorText = localError
                        if (localErrorText != null) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    localErrorText,
                                    style = DvType.Micro,
                                    color = p.danger,
                                    modifier = Modifier.weight(1f),
                                )
                                if (!storageReadGranted &&
                                    (listOf(host) + moreDirs).any {
                                        needsStoragePermission(it, context)
                                    }
                                ) {
                                    Text(
                                        "去授权",
                                        style = DvType.Micro,
                                        color = p.accentInk,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(DvRadius.Control))
                                            .clickableNoRipple { requestSharedStorageRead() }
                                            .padding(start = 8.dp, top = 6.dp, bottom = 6.dp),
                                    )
                                }
                            }
                        }
                    }
                    if (!isLocal && !isPlex && !isCloud) {
                        BackupLines(
                            lines = extraLines,
                            errors = lineErrors,
                            expanded = linesExpanded,
                            focusId = focusLineId,
                            kind = kind,
                            onExpand = { linesExpanded = true },
                            onCollapse = { linesExpanded = false },
                            onFocusConsumed = { focusLineId = null },
                            onChange = { index, next ->
                                extraLines = extraLines.toMutableList().also {
                                    it[index] = next
                                }
                            },
                            onRemove = { index ->
                                extraLines = extraLines.toMutableList().also {
                                    it.removeAt(index)
                                }
                            },
                            onMove = { from, to ->
                                if (to in extraLines.indices && from in extraLines.indices) {
                                    extraLines = extraLines.toMutableList().also {
                                        it.add(to, it.removeAt(from))
                                    }
                                }
                            },
                            onAdd = {
                                val draft = LineDraft()
                                extraLines = extraLines + draft
                                linesExpanded = true
                                focusLineId = draft.id
                            },
                            onPaste = { urls ->
                                val drafts = urls.map(::lineDraftOf)
                                if (drafts.isNotEmpty()) {
                                    // 空行让给刚粘贴的内容，别在列表里留一排空格子。
                                    extraLines = extraLines.filter { it.host.isNotBlank() } + drafts
                                    linesExpanded = true
                                }
                            },
                        )
                    }
                    if (isCloud) {
                        CloudLoginPanel(
                            kind = kind,
                            proxy = proxy.trim(),
                            initialCredential = cloudCredential,
                            initialAccount = cloudAccount,
                            onAuthenticated = { credential, account ->
                                cloudCredential = credential
                                cloudAccount = account
                            },
                        )
                        Field(
                            "HTTP 代理（可选）",
                            proxy,
                            { proxy = it },
                            "http://127.0.0.1:7890",
                        )
                    } else if (!isLocal) {
                        // Plex 没有账号密码：授权只能在官方页面完成，这里换成登录行。
                        if (isPlex) {
                            PlexLoginRow(
                                session = plexSession,
                                servers = plexServers,
                                selected = plexSelected,
                                status = plexStatus,
                                statusIsError = plexStatusIsError,
                                onSignIn = {
                                    scope.launch {
                                        plexStatus = null
                                        // PlexLogin.start 是阻塞调用（向 plex.tv 申请 PIN，
                                        // 最长 ~15s）：必须在工作线程，不能压着主线程。
                                        runCatching { withContext(Dispatchers.IO) { PlexLogin.start() } }
                                            .onSuccess { begun ->
                                                plexSession = begun.session
                                                // 只打开核心给出的官方地址。
                                                runCatching {
                                                    context.startActivity(
                                                        Intent(Intent.ACTION_VIEW, Uri.parse(begun.authUrl))
                                                    )
                                                }
                                                plexStatus = "已在浏览器打开 Plex 授权页，确认后回到这里。"
                                                plexStatusIsError = false
                                                pollPlex(
                                                    session = begun.session,
                                                    firstDelayMs = begun.pollAfterMs,
                                                )
                                            }
                                            .onFailure { err ->
                                                plexStatus = "无法开始登录：${err.message}"
                                                plexStatusIsError = true
                                            }
                                    }
                                },
                                onCancel = {
                                    // cancel 同为 JNI 调用：一并放到工作线程。
                                    scope.launch {
                                        plexSession?.let { session ->
                                            plexSession = null
                                            withContext(Dispatchers.IO) { PlexLogin.cancel(session) }
                                        }
                                        plexServers = emptyList()
                                        plexSelected = ""
                                        plexStatus = null
                                    }
                                },
                                onSelect = { machineId ->
                                    plexSelected = machineId
                                    plexServers.firstOrNull { it.machineId == machineId }?.let { server ->
                                        SourceAddress.parse(server.base)?.let { parts ->
                                            scheme = parts.scheme
                                            host = parts.host
                                            portText = parts.port?.toString().orEmpty()
                                        }
                                        pass = server.token
                                        extraLines = server.lines.map { lineDraftOf(it) }
                                        mainLineName = ""
                                    }
                                },
                            )
                        } else {
                            Field("用户名", userName, { userName = it }, "可留空")
                            Field(
                                "密码",
                                pass,
                                { pass = it },
                                if (editing) "不变则保持原样" else "",
                                isSecret = true,
                            )
                        }
                        Field(
                            "HTTP 代理（可选）",
                            proxy,
                            { proxy = it },
                            "http://127.0.0.1:7890",
                        )
                        // 自签名证书很常见（NAS 自签、群晖 / 飞牛的默认证书），所以默认
                        // 允许；关掉才走内置 Mozilla CA 的严格校验。
                        if (scheme == "https") {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text("允许自签名证书", style = DvType.Caption, color = p.text)
                                    Text(
                                        "自签名的 NAS 需要打开；关闭后按内置 CA 严格校验",
                                        style = DvType.Micro,
                                        color = p.faint,
                                    )
                                }
                                Spacer(Modifier.width(8.dp))
                                DvToggle(allowSelfSigned) { allowSelfSigned = it }
                            }
                        }
                    }

                    Text(
                        addressError ?: when (kind) {
                            "local" -> if (moreDirs.any { it.isNotBlank() }) {
                                "多个目录的内容会合并成一个媒体库，按路径区分条目。"
                            } else {
                                "本地目录直接读文件系统，不需要账号。"
                            }
                            "fnos" -> "FnOS 影视接口一般走 http://主机:8005（也有 15666）。"
                            "plex" -> "点「登录 Plex」在官方页面授权，登录后自动列出服务器，并带出主地址和全部备用线路。"
                            "p115" -> "扫码登录后按文件浏览；播放时才取直链，不在后台扫全盘。"
                            "quark" -> "扫码或粘贴 Cookie 登录后按文件浏览；播放时才取直链。"
                            else -> "地址填服务器根地址，不要带 /web 后缀。"
                        },
                        style = DvType.Micro,
                        color = if (addressError != null) p.danger else p.faint,
                        modifier = Modifier.padding(top = 1.dp),
                    )
                    if (!isLocal) {
                        Text(
                            "代理对这个源的接口、海报和播放都生效；只写 127.0.0.1:7890 也行，留空直连。",
                            style = DvType.Micro,
                            color = p.faint,
                        )
                    }
                    // 通用选项区（网盘、本地与媒体服务器都渲染）：隐私开关与独立密码草稿。
                    if (privacyLocked) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("隐私服务器", style = DvType.Caption, color = p.text)
                                Text(
                                    "已在隐私管理中隐藏；编辑保存不会修改隐私密码",
                                    style = DvType.Micro,
                                    color = p.faint,
                                )
                            }
                        }
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("隐私服务器", style = DvType.Caption, color = p.text)
                                Text(
                                    "从常规列表、搜索和观看记录中隐藏；长按「媒体库」标题进入",
                                    style = DvType.Micro,
                                    color = p.faint,
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            Box(Modifier.testTag("privacy-server-toggle")) {
                                DvToggle(privateEnabled) { on ->
                                    privateEnabled = on
                                    if (!on) privacyPassword = ""
                                    submitError = null
                                }
                            }
                        }
                        // 隐私密码控件只在开关打开时出现（与桌面端同一语义）：
                        // 关闭时整块隐藏 + 清草稿，不留一个禁用态的空框占位。
                        if (privateEnabled) {
                            Field(
                                "隐私密码",
                                privacyPassword,
                                { if (it.length <= 256) privacyPassword = it },
                                "留空则无需隐私密码",
                                isSecret = true,
                                modifier = Modifier.testTag("privacy-password-input"),
                            )
                        }
                    }
                    if (submitError != null) {
                        Text(
                            submitError!!,
                            style = DvType.Micro,
                            color = p.danger,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    // 和设置页的开关行同一套版式：左侧主文案 + 说明，右侧控件。
                    Row(
                        Modifier.fillMaxWidth().padding(top = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("为此媒体库生成海报墙", style = DvType.Caption, color = p.text)
                            Text(
                                "用库里的海报拼成一张合成封面，替换服务器自带的封面图",
                                style = DvType.Micro,
                                color = p.faint,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        DvToggle(collage.enabled) { collage = collage.copy(enabled = it) }
                    }
                    if (collage.enabled) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("海报墙风格", style = DvType.Caption, color = p.text)
                                Text(
                                    "17 款构图，按服务器分别保存",
                                    style = DvType.Micro,
                                    color = p.faint,
                                )
                            }
                            Box {
                                OutlinedButton(onClick = { collageStyleExpanded = true }) {
                                    Text("${collage.style.label} ▾")
                                }
                                DropdownMenu(
                                    expanded = collageStyleExpanded,
                                    onDismissRequest = { collageStyleExpanded = false },
                                ) {
                                    LibraryCollageStyle.entries.forEach { style ->
                                        DropdownMenuItem(
                                            text = { Text(style.label) },
                                            onClick = {
                                                collage = collage.copy(style = style)
                                                collageStyleExpanded = false
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // 内容区和底部按钮之间一条发丝线：键盘弹起时表单会在上面滚动，
                // 有这条线，被裁掉的半个输入框看起来是「滚出去的」而不是画歪了。
                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp)
                        .height(1.dp)
                        .background(p.divider),
                )

                val interaction = remember { MutableInteractionSource() }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 12.dp)
                        .height(46.dp)
                        .clip(RoundedCornerShape(DvRadius.Card))
                        .background(if (canSubmit) p.accent else footerBg)
                        .pressScale(interaction, pressed = 0.985f)
                        .clickableNoRipple(interaction) { submit() },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Text(
                        if (editing) "保存" else "添加并连接",
                        fontSize = DvType.CardTitle.fontSize,
                        fontWeight = FontWeight.SemiBold,
                        color = if (canSubmit) p.onAccent else p.faint,
                    )
                }
            }
        }
    }
}

/**
 * 服务器地址三栏：协议切换 + 主机 + 端口。
 *
 * 手机上敲 `http://` 太费劲，所以协议做成一个小切换；主机栏也接受整段粘贴
 * （`https://media.example.com:8096/web`），由调用方拆进三栏。
 */
@Composable
private fun AddressFields(
    scheme: String,
    host: String,
    port: String,
    kind: String,
    error: String?,
    onScheme: (String) -> Unit,
    onHost: (String) -> Unit,
    onPort: (String) -> Unit,
    /** 备用线路行：省掉重复说明，主地址下面已经写过一次。 */
    compact: Boolean = false,
    /** 新加一行时把焦点放进主机栏。 */
    hostFocus: FocusRequester? = null,
) {
    val p = DvTheme.palette
    // 端口栏只收数字，所以「超出范围」一定是端口的问题；其余错误归到地址栏。
    val portValue = port.trim().toIntOrNull()
    val portBad = error != null && portValue != null && portValue !in 1..65535
    val hostBad = error != null && !portBad
    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        // 协议、地址、端口竖着排：小屏上并排会把地址栏挤得只剩几十 dp，
        // 长一点的主机名根本看不全。三样各占一行，地址栏用满宽度。
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            listOf("http", "https").forEach { value ->
                DvPill(
                    value,
                    selected = scheme == value,
                    onClick = { onScheme(value) },
                )
            }
        }
        OutlinedTextField(
            value = host,
            onValueChange = onHost,
            singleLine = true,
            isError = hostBad,
            label = { Text("服务器地址", style = DvType.Micro, color = p.faint) },
            placeholder = {
                Text(
                    "192.168.1.10",
                    style = DvType.Caption,
                    color = p.faint,
                )
            },
            textStyle = DvType.Caption.copy(color = p.text),
            shape = RoundedCornerShape(DvRadius.Control),
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (hostFocus != null) {
                        Modifier.focusRequester(hostFocus)
                    } else {
                        Modifier
                    },
                )
                .imeBringIntoView(),
        )
        OutlinedTextField(
            value = port,
            onValueChange = onPort,
            singleLine = true,
            isError = portBad,
            label = { Text("端口", style = DvType.Micro, color = p.faint) },
            placeholder = {
                Text(
                    SourceAddress.portHint(kind),
                    style = DvType.Caption,
                    color = p.faint,
                )
            },
            textStyle = DvType.Caption.copy(color = p.text),
            shape = RoundedCornerShape(DvRadius.Control),
            modifier = Modifier.width(140.dp).imeBringIntoView(),
        )
        if (!compact) {
            Text(
                buildString {
                    append("只填域名或 IP 就行，协议和端口在上面选；从浏览器复制的完整地址直接粘贴也会自动拆开。")
                    SourceAddress.defaultPort(kind)?.let { append("端口留空就用 $it。") }
                },
                style = DvType.Micro,
                color = p.faint,
            )
        }
    }
}

/**
 * 备用线路的草稿：和主线路一样拆成「协议 / 主机 / 端口」。
 *
 * [id] 只用来在列表里认人（重排、聚焦），不写进配置；[lastTyped] 记上一次
 * 主机栏的文本，用来区分逐字符输入和整段粘贴。
 */
private data class LineDraft(
    val id: String = UUID.randomUUID().toString().take(8),
    /** 显示名（别名）；空 = 用核心默认名。 */
    val name: String = "",
    val scheme: String = "http",
    val host: String = "",
    val port: String = "",
    val lastTyped: String = "",
) {
    fun toUrl(fallbackPort: Int?): String =
        SourceAddress.compose(scheme, host, port, fallbackPort)
}

private fun lineDraftOf(url: String, name: String = ""): LineDraft {
    val parts = SourceAddress.parse(url)
    return LineDraft(
        name = name,
        scheme = parts?.scheme ?: "http",
        host = parts?.host ?: url,
        port = parts?.port?.toString().orEmpty(),
        lastTyped = parts?.host ?: url,
    )
}

/**
 * 备用线路区：收起时是一张摘要卡，展开后逐条编辑。
 *
 * 每条和主线路用同一套三栏（协议 / 主机 / 端口），不用在小屏上改一整条 URL；
 * 错误就地标红，新加的一行自动聚焦。多条地址可以直接从剪贴板一次粘进来。
 */
@Composable
private fun BackupLines(
    lines: List<LineDraft>,
    errors: List<String?>,
    expanded: Boolean,
    focusId: String?,
    kind: String,
    onExpand: () -> Unit,
    onCollapse: () -> Unit,
    onFocusConsumed: () -> Unit,
    onChange: (Int, LineDraft) -> Unit,
    onRemove: (Int) -> Unit,
    onMove: (Int, Int) -> Unit,
    onAdd: () -> Unit,
    onPaste: (List<String>) -> Unit,
) {
    val p = DvTheme.palette
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()

    val filled = lines.filter { it.host.isNotBlank() }
    val errorCount = errors.count { it != null }
    val preview = filled.take(2).joinToString(" · ") {
        it.name.ifBlank { it.host + if (it.port.isNotBlank()) ":$it.port" else "" }
    }

    if (!expanded) {
        // 收起：一张摘要卡。没有备用线路时点一下直接加一行并展开。
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(DvRadius.Poster))
                .background(p.surfaceAlt.copy(alpha = if (p.isDark) 0.8f else 0.75f))
                .border(
                    1.dp,
                    if (errorCount > 0) p.danger.copy(alpha = 0.55f) else p.divider,
                    RoundedCornerShape(DvRadius.Poster),
                )
                .clickableNoRipple { if (lines.isEmpty()) onAdd() else onExpand() }
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("备用线路", style = DvType.Caption, color = p.text)
                    when {
                        filled.isNotEmpty() -> Text(
                            " ${filled.size} 条",
                            style = DvType.Micro,
                            color = p.accentInk,
                        )
                        lines.isNotEmpty() -> Text(
                            " 未填写",
                            style = DvType.Micro,
                            color = p.faint,
                        )
                    }
                }
                Text(
                    when {
                        errorCount > 0 -> "有 $errorCount 条地址需要修改"
                        lines.isEmpty() -> "可选：连不上主线路时按顺序尝试"
                        filled.isEmpty() -> "点开填写第一条备用地址"
                        else -> preview + if (filled.size > 2) " …" else ""
                    },
                    style = DvType.Micro,
                    color = if (errorCount > 0) p.danger else p.faint,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            Text(
                if (lines.isEmpty()) "＋ 添加" else "展开",
                style = DvType.Micro,
                color = p.accentInk,
                modifier = Modifier.padding(start = 8.dp),
            )
        }
        return
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("备用线路", style = DvType.Caption, color = p.text)
        Spacer(Modifier.weight(1f))
        Text(
            "收起",
            style = DvType.Micro,
            color = p.muted,
            modifier = Modifier
                .clip(RoundedCornerShape(DvRadius.Control))
                .clickableNoRipple(onCollapse)
                .padding(horizontal = 8.dp, vertical = 6.dp),
        )
    }

    lines.forEachIndexed { index, line ->
        val error = errors.getOrNull(index)
        val focusRequester = remember(line.id) { FocusRequester() }
        LaunchedEffect(focusId) {
            if (focusId == line.id) {
                // 新行刚挂上，聚焦后键盘会自己把它滚进可见区。
                runCatching { focusRequester.requestFocus() }
                onFocusConsumed()
            }
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(DvRadius.Poster))
                .background(p.surfaceAlt.copy(alpha = if (p.isDark) 0.65f else 0.6f))
                .border(
                    1.dp,
                    if (error != null) p.danger.copy(alpha = 0.55f) else p.divider,
                    RoundedCornerShape(DvRadius.Poster),
                )
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "备用线路 ${index + 1}",
                    style = DvType.Micro,
                    color = p.muted,
                    modifier = Modifier.weight(1f),
                )
                LineAction("上移", index > 0) { onMove(index, index - 1) }
                LineAction("下移", index < lines.lastIndex) { onMove(index, index + 1) }
                LineAction("删除", true) { onRemove(index) }
            }
            OutlinedTextField(
                value = line.name,
                onValueChange = { onChange(index, line.copy(name = it)) },
                singleLine = true,
                label = { Text("别名（可选）", style = DvType.Micro, color = p.faint) },
                placeholder = {
                    Text("线路 ${index + 2}", style = DvType.Caption, color = p.faint)
                },
                textStyle = DvType.Caption.copy(color = p.text),
                shape = RoundedCornerShape(DvRadius.Control),
                modifier = Modifier.fillMaxWidth().imeBringIntoView(),
            )
            if (error != null) {
                // 放在地址栏上面：键盘弹起时下面容易被挡住，这里始终看得见。
                Text(error, style = DvType.Micro, color = p.danger)
            }
            AddressFields(
                scheme = line.scheme,
                host = line.host,
                port = line.port,
                kind = kind,
                error = error,
                compact = true,
                hostFocus = focusRequester,
                onScheme = { onChange(index, line.copy(scheme = it)) },
                onHost = { value ->
                    // 和主地址一样：整段粘贴才拆协议 / 端口，逐字符输入不拆。
                    val pasted = value.length > line.lastTyped.length + 1 ||
                        !value.startsWith(line.lastTyped)
                    val parsed = SourceAddress.parse(value)
                    if (parsed != null && pasted && SourceAddress.shouldSplit(value)) {
                        onChange(
                            index,
                            line.copy(
                                scheme = parsed.scheme,
                                host = parsed.host,
                                port = parsed.port?.toString().orEmpty(),
                                lastTyped = parsed.host,
                            ),
                        )
                    } else {
                        onChange(index, line.copy(host = value, lastTyped = value))
                    }
                },
                onPort = { value ->
                    onChange(index, line.copy(port = value.filter(Char::isDigit)))
                },
            )
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            "＋ 添加线路",
            style = DvType.Micro,
            color = p.accentInk,
            modifier = Modifier
                .clip(RoundedCornerShape(DvRadius.Control))
                .clickableNoRipple(onAdd)
                .padding(vertical = 6.dp, horizontal = 2.dp),
        )
        Text(
            "粘贴多行",
            style = DvType.Micro,
            color = p.muted,
            modifier = Modifier
                .clip(RoundedCornerShape(DvRadius.Control))
                .border(1.dp, p.divider, RoundedCornerShape(DvRadius.Control))
                .clickableNoRipple {
                    scope.launch {
                        val text = runCatching {
                            clipboard.getClipEntry()
                                ?.clipData
                                ?.getItemAt(0)
                                ?.text
                                ?.toString()
                        }.getOrNull().orEmpty()
                        val urls = text.lines()
                            .map { it.trim() }
                            .filter { it.isNotEmpty() && SourceAddress.parse(it) != null }
                        onPaste(urls)
                    }
                }
                .padding(vertical = 6.dp, horizontal = 8.dp),
        )
    }
    Text(
        "连不上主线路时按顺序自动尝试；也可以点源卡片上的线路按钮手动切换。",
        style = DvType.Micro,
        color = p.faint,
    )
}

@Composable
private fun LineAction(label: String, enabled: Boolean, onClick: () -> Unit) {
    val p = DvTheme.palette
    Text(
        label,
        style = DvType.Micro,
        color = if (enabled) p.muted else p.faint.copy(alpha = 0.4f),
        modifier = Modifier
            .clip(RoundedCornerShape(DvRadius.Control))
            .then(if (enabled) Modifier.clickableNoRipple(onClick) else Modifier)
            .padding(horizontal = 8.dp, vertical = 10.dp),
    )
}

/**
 * Plex 登录行：账号状态 + 登录按钮，登录成功后展开服务器下拉。
 *
 * Plex 没有账号密码，授权只能在官方页面完成，所以这里不放输入框。
 */
@Composable
private fun PlexLoginRow(
    session: String?,
    servers: List<PlexServer>,
    selected: String,
    status: String?,
    statusIsError: Boolean,
    onSignIn: () -> Unit,
    onCancel: () -> Unit,
    onSelect: (String) -> Unit,
) {
    val p = DvTheme.palette
    var expanded by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Plex 账号", style = DvType.Caption, color = p.text)
                Text(
                    when {
                        session != null -> "已在浏览器打开授权页，确认后回到这里"
                        servers.isNotEmpty() -> "已登录，找到 ${servers.size} 台服务器" +
                            (servers.sumOf { it.lines.size }.takeIf { it > servers.size }
                                ?.let { "，共 $it 条线路" } ?: "")
                        else -> "登录后自动列出这个账号能访问的服务器"
                    },
                    style = DvType.Micro,
                    color = p.faint,
                )
            }
            Spacer(Modifier.width(8.dp))
            OutlinedButton(onClick = if (session != null) onCancel else onSignIn) {
                Text(if (session != null) "取消登录" else "登录 Plex", style = DvType.Caption)
            }
        }

        if (servers.isNotEmpty()) {
            Box {
                OutlinedButton(
                    onClick = { expanded = true },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                ) {
                    Text(
                        servers.firstOrNull { it.machineId == selected }?.let(::plexServerLabel)
                            ?: "选择服务器",
                        style = DvType.Caption,
                    )
                }
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    servers.forEach { server ->
                        DropdownMenuItem(
                            text = { Text(plexServerLabel(server), style = DvType.Caption) },
                            onClick = {
                                expanded = false
                                onSelect(server.machineId)
                            },
                        )
                    }
                }
            }
        }

        if (status != null) {
            Text(
                status,
                style = DvType.Micro,
                color = if (statusIsError) p.danger else p.faint,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

private fun plexServerLabel(server: PlexServer): String = buildString {
    append(server.name)
    if (!server.online) append("（离线）")
    if (!server.owned) append("（共享）")
    // 登录后核心会把本地 / 远程 / relay 线路一起带出来：显示条数，
    // 用户知道「地址不用自己填」到底带回了什么。
    if (server.lines.size > 1) append(" · ${server.lines.size} 条线路")
}

/**
 * 「添加媒体源」表单的输入框。[isSecret] 为 true 时按密文回显并带眼睛切换：
 * 默认脱敏，点眼睛在脱敏 / 明文间切换显示，值本身不变。
 */
@Composable
private fun Field(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    placeholder: String,
    isSecret: Boolean = false,
    trailing: (@Composable () -> Unit)? = null,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val p = DvTheme.palette
    val (revealed, toggleReveal) = rememberSecretReveal()
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        enabled = enabled,
        singleLine = true,
        label = { Text(label, style = DvType.Micro, color = p.faint) },
        placeholder = { Text(placeholder, style = DvType.Caption, color = p.faint) },
        textStyle = DvType.Caption.copy(color = p.text),
        visualTransformation = if (isSecret && !revealed) {
            PasswordVisualTransformation()
        } else {
            VisualTransformation.None
        },
        trailingIcon = if (isSecret) {
            {
                SecretRevealToggle(
                    revealed = revealed,
                    onToggle = toggleReveal,
                    tint = p.faint,
                )
            }
        } else {
            trailing
        },
        shape = RoundedCornerShape(DvRadius.Control),
        modifier = modifier.fillMaxWidth().imeBringIntoView(),
    )
}
