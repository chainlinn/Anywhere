package dev.anywhere.app.ui.hosts

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.anywhere.app.data.PendingHostKeyPrompt
import dev.anywhere.app.ui.theme.LocalAnywhereColors
import dev.anywhere.core.ssh.IpHostConfig
import dev.anywhere.core.ssh.SshAuthMode

/**
 * Shared Apple iOS 26 Liquid Glass popover dialog shell with directional specular rim lighting,
 * replacing raw Material 3 AlertDialog across the entire app for cohesive craftsmanship.
 */
@Composable
fun AppleGlassDialog(
    onDismissRequest: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val c = LocalAnywhereColors.current
    val shape = RoundedCornerShape(22.dp)
    val fill = remember(c.isDark) {
        if (c.isDark) {
            Brush.verticalGradient(listOf(Color(0xFA1F232C), Color(0xFC14171E)))
        } else {
            Brush.verticalGradient(listOf(Color(0xFDFFFFFF), Color(0xFBF4F1EB)))
        }
    }
    val rim = remember(c.isDark) {
        if (c.isDark) {
            Brush.verticalGradient(
                0.0f to Color.White.copy(alpha = 0.22f),
                0.35f to Color.White.copy(alpha = 0.07f),
                1.0f to Color.White.copy(alpha = 0.025f),
            )
        } else {
            Brush.verticalGradient(
                0.0f to Color.White,
                1.0f to Color.Black.copy(alpha = 0.09f),
            )
        }
    }

    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .shadow(
                    elevation = 24.dp,
                    shape = shape,
                    ambientColor = Color.Black.copy(alpha = if (c.isDark) 0.72f else 0.18f),
                    spotColor = Color.Black.copy(alpha = if (c.isDark) 0.85f else 0.24f),
                )
                .clip(shape)
                .background(fill)
                .border(0.85.dp, rim, shape)
                .padding(20.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = content,
        )
    }
}

@Composable
private fun AppleInputField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String = "",
    modifier: Modifier = Modifier,
    singleLine: Boolean = true,
    minLines: Int = 1,
    maxLines: Int = if (singleLine) 1 else 5,
    isPassword: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
    mono: Boolean = false,
) {
    val c = LocalAnywhereColors.current
    var focused by remember { mutableStateOf(false) }
    val borderColor by animateColorAsState(
        targetValue = if (focused) c.accent.copy(alpha = 0.75f) else c.border,
        animationSpec = tween(150),
        label = "field-border",
    )

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = label,
            color = if (focused) c.accent else c.dim,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(11.dp))
                .background(c.surface)
                .border(0.9.dp, borderColor, RoundedCornerShape(11.dp))
                .padding(horizontal = 12.dp, vertical = 10.dp),
            contentAlignment = if (singleLine) Alignment.CenterStart else Alignment.TopStart,
        ) {
            if (value.isEmpty() && placeholder.isNotEmpty()) {
                Text(
                    text = placeholder,
                    color = c.dim.copy(alpha = 0.65f),
                    fontSize = 13.5.sp,
                    fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
                    maxLines = 1,
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = singleLine,
                minLines = minLines,
                maxLines = maxLines,
                textStyle = TextStyle(
                    color = c.foreground,
                    fontSize = 13.5.sp,
                    fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
                    lineHeight = 19.sp,
                ),
                cursorBrush = SolidColor(c.accent),
                visualTransformation = if (isPassword) PasswordVisualTransformation() else VisualTransformation.None,
                keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
                modifier = Modifier
                    .fillMaxWidth()
                    .onFocusChanged { focused = it.isFocused },
            )
        }
    }
}

@Composable
fun AddEditHostDialog(
    initial: IpHostConfig?,
    devicePublicKey: String,
    onDismiss: () -> Unit,
    onSave: (IpHostConfig) -> Unit,
) {
    val c = LocalAnywhereColors.current
    val context = LocalContext.current

    var host by remember { mutableStateOf(initial?.host.orEmpty()) }
    var port by remember { mutableStateOf((initial?.port ?: 22).toString()) }
    var username by remember { mutableStateOf(initial?.username ?: "root") }
    var label by remember { mutableStateOf(initial?.label.orEmpty()) }
    var authMode by remember { mutableStateOf(initial?.authMode ?: SshAuthMode.DEVICE_KEY) }
    var password by remember { mutableStateOf(initial?.password.orEmpty()) }
    var privateKeyPem by remember { mutableStateOf(initial?.privateKeyPem.orEmpty()) }
    var passphrase by remember { mutableStateOf(initial?.privateKeyPassphrase.orEmpty()) }
    var hcPath by remember { mutableStateOf(initial?.hcPath.orEmpty()) }
    var sessionName by remember { mutableStateOf(initial?.sessionName.orEmpty()) }
    var showAdvanced by remember { mutableStateOf(hcPath.isNotBlank() || sessionName.isNotBlank()) }
    var copiedNotice by remember { mutableStateOf(false) }

    val canSave = host.trim().isNotEmpty() && username.trim().isNotEmpty() && when (authMode) {
        SshAuthMode.PASSWORD -> password.isNotEmpty()
        SshAuthMode.DEVICE_KEY -> true
        SshAuthMode.IMPORTED_KEY -> privateKeyPem.trim().isNotEmpty()
    }

    val authOptions = remember {
        listOf(
            SshAuthMode.DEVICE_KEY to "设备密钥",
            SshAuthMode.PASSWORD to "密码直连",
            SshAuthMode.IMPORTED_KEY to "导入私钥",
        )
    }
    val selectedAuthIdx = authOptions.indexOfFirst { it.first == authMode }.coerceAtLeast(0)

    AppleGlassDialog(onDismissRequest = onDismiss) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = if (initial == null) "添加节点" else "编辑节点",
                color = c.foreground,
                fontSize = 17.5.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = (-0.2).sp,
            )
            Text(
                text = "纯 SSH 直连任意 IP 上的原生 hc，零服务端侵入",
                color = c.dim,
                fontSize = 12.sp,
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            AppleInputField(
                label = "IP 或域名",
                value = host,
                onValueChange = { host = it },
                placeholder = "100.124.65.70",
                mono = true,
                modifier = Modifier.weight(1f),
            )
            AppleInputField(
                label = "端口",
                value = port,
                onValueChange = { port = it.filter(Char::isDigit).take(5) },
                placeholder = "22",
                keyboardType = KeyboardType.Number,
                mono = true,
                modifier = Modifier.width(74.dp),
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            AppleInputField(
                label = "SSH 用户名",
                value = username,
                onValueChange = { username = it },
                mono = true,
                modifier = Modifier.weight(1f),
            )
            AppleInputField(
                label = "备注名（可选）",
                value = label,
                onValueChange = { label = it },
                placeholder = "如 home / dev",
                modifier = Modifier.weight(1f),
            )
        }

        // Apple Spring-Sliding 3-Way Auth Segmented Control
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(38.dp)
                .clip(RoundedCornerShape(11.dp))
                .background(c.surface)
                .border(0.7.dp, c.border, RoundedCornerShape(11.dp))
                .padding(3.dp),
        ) {
            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                val segW = maxWidth / 3f
                val slideX by animateDpAsState(
                    targetValue = segW * selectedAuthIdx,
                    animationSpec = spring(dampingRatio = 0.84f, stiffness = 460f),
                    label = "auth-seg-slide",
                )
                Box(
                    modifier = Modifier
                        .offset(x = slideX)
                        .width(segW)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(8.5.dp))
                        .background(if (c.isDark) c.selected else Color.White)
                        .border(
                            0.6.dp,
                            if (c.isDark) Color.White.copy(alpha = 0.12f) else Color.Black.copy(alpha = 0.06f),
                            RoundedCornerShape(8.5.dp),
                        ),
                )
                Row(modifier = Modifier.fillMaxSize()) {
                    authOptions.forEach { (mode, title) ->
                        val on = authMode == mode
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(8.5.dp))
                                .clickable { authMode = mode },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = title,
                                color = if (on) c.foreground else c.dim,
                                fontSize = 12.sp,
                                fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                            )
                        }
                    }
                }
            }
        }

        when (authMode) {
            SshAuthMode.PASSWORD -> {
                AppleInputField(
                    label = "SSH 密码",
                    value = password,
                    onValueChange = { password = it },
                    isPassword = true,
                )
            }
            SshAuthMode.DEVICE_KEY -> {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(c.surface)
                        .border(0.75.dp, c.border, RoundedCornerShape(12.dp))
                        .padding(11.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Text("由 Android Keystore 保护的本机 Ed25519 公钥：", color = c.muted, fontSize = 11.5.sp)
                    Text(
                        text = devicePublicKey,
                        color = c.foreground,
                        fontSize = 10.5.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 3,
                    )
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(c.accent.copy(alpha = 0.15f))
                            .clickable {
                                val cmd = "mkdir -p ~/.ssh && chmod 700 ~/.ssh && echo '$devicePublicKey' >> ~/.ssh/authorized_keys && chmod 600 ~/.ssh/authorized_keys"
                                copyToClipboard(context, "Anywhere SSH Key", cmd)
                                copiedNotice = true
                            }
                            .padding(horizontal = 11.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(Icons.Rounded.ContentCopy, contentDescription = null, tint = c.accent, modifier = Modifier.size(13.dp))
                        Text(
                            text = if (copiedNotice) "已复制授权命令 ✓" else "复制一键授权命令",
                            color = c.accent,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }
            SshAuthMode.IMPORTED_KEY -> {
                AppleInputField(
                    label = "粘贴私钥 (OpenSSH / PEM)",
                    value = privateKeyPem,
                    onValueChange = { privateKeyPem = it },
                    singleLine = false,
                    minLines = 3,
                    maxLines = 5,
                    mono = true,
                )
                AppleInputField(
                    label = "私钥口令（无则留空）",
                    value = passphrase,
                    onValueChange = { passphrase = it },
                    isPassword = true,
                )
            }
        }

        // Collapsible advanced hc path / session
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .clickable { showAdvanced = !showAdvanced }
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                imageVector = if (showAdvanced) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                contentDescription = null,
                tint = c.dim,
                modifier = Modifier.size(15.dp),
            )
            Text(
                text = if (showAdvanced) "收起高级选项" else "高级选项（hc 路径 / session）",
                color = c.dim,
                fontSize = 11.5.sp,
            )
        }
        AnimatedVisibility(visible = showAdvanced) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                AppleInputField(
                    label = "hc 路径（留空自动探测）",
                    value = hcPath,
                    onValueChange = { hcPath = it },
                    placeholder = "~/.local/bin/hc",
                    mono = true,
                )
                AppleInputField(
                    label = "Session 名（留空 default）",
                    value = sessionName,
                    onValueChange = { sessionName = it },
                    mono = true,
                )
            }
        }

        Spacer(Modifier.height(2.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(42.dp)
                    .clip(CircleShape)
                    .background(c.surface)
                    .border(0.75.dp, c.border, CircleShape)
                    .clickable { onDismiss() },
                contentAlignment = Alignment.Center,
            ) {
                Text("取消", color = c.muted, fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
            }
            Box(
                modifier = Modifier
                    .weight(1.35f)
                    .height(42.dp)
                    .clip(CircleShape)
                    .background(if (canSave) c.accent else c.foreground.copy(alpha = 0.08f))
                    .clickable(enabled = canSave) {
                        val parsedPort = port.toIntOrNull()?.coerceIn(1, 65535) ?: 22
                        val hostChanged = initial != null && (initial.host != host.trim() || initial.port != parsedPort)
                        onSave(
                            IpHostConfig(
                                id = initial?.id.orEmpty(),
                                label = label.trim(),
                                host = host.trim(),
                                port = parsedPort,
                                username = username.trim(),
                                authMode = authMode,
                                password = password,
                                privateKeyPem = privateKeyPem,
                                privateKeyPassphrase = passphrase,
                                hcPath = hcPath.trim(),
                                sessionName = sessionName.trim(),
                                pinnedHostKeySha256 = if (hostChanged) null else initial?.pinnedHostKeySha256,
                                enabled = true,
                            ),
                        )
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "保存并连接",
                    color = if (canSave) c.accentForeground else c.dim,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

@Composable
fun HostKeyVerifyDialog(
    prompt: PendingHostKeyPrompt,
    onTrust: () -> Unit,
    onDismiss: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    val tone = if (prompt.isMismatch) c.blocked else c.accent

    AppleGlassDialog(onDismissRequest = onDismiss) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(tone.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.Security, contentDescription = null, tint = tone, modifier = Modifier.size(19.dp))
            }
            Column {
                Text(
                    text = if (prompt.isMismatch) "安全警告：指纹已变化" else "确认 SSH 节点指纹",
                    color = if (prompt.isMismatch) c.blocked else c.foreground,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "${prompt.host}:${prompt.port} · ${prompt.algorithm}",
                    color = c.dim,
                    fontSize = 11.5.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }

        Text(
            text = if (prompt.isMismatch) {
                "该节点返回了与上次固定不同的密钥指纹。除非刚重装系统，请勿继续连接。"
            } else {
                "首次连接此节点，发送凭据前请核对下方 SHA-256 指纹："
            },
            color = c.muted,
            fontSize = 12.5.sp,
            lineHeight = 18.sp,
        )

        if (prompt.expectedSha256 != null) {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text("原固定指纹", color = c.dim, fontSize = 11.sp)
                Text(prompt.expectedSha256, color = c.muted, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(11.dp))
                .background(c.surface)
                .border(0.75.dp, if (prompt.isMismatch) c.blocked.copy(alpha = 0.35f) else c.border, RoundedCornerShape(11.dp))
                .padding(11.dp),
        ) {
            Text(
                text = prompt.actualSha256,
                color = if (prompt.isMismatch) c.blocked else c.foreground,
                fontSize = 11.5.sp,
                fontFamily = FontFamily.Monospace,
            )
        }

        Spacer(Modifier.height(2.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(40.dp)
                    .clip(CircleShape)
                    .background(c.surface)
                    .border(0.75.dp, c.border, CircleShape)
                    .clickable { onDismiss() },
                contentAlignment = Alignment.Center,
            ) {
                Text("取消", color = c.muted, fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
            }
            Box(
                modifier = Modifier
                    .weight(1.25f)
                    .height(40.dp)
                    .clip(CircleShape)
                    .background(tone)
                    .clickable { onTrust() },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (prompt.isMismatch) "确认替换" else "信任并连接",
                    color = if (prompt.isMismatch) Color.White else c.accentForeground,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

@Composable
fun DeviceKeyDialog(
    publicKey: String,
    fingerprint: String,
    onDismiss: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    val context = LocalContext.current
    var copied by remember { mutableStateOf(false) }

    AppleGlassDialog(onDismissRequest = onDismiss) {
        Text("本机 Ed25519 设备密钥", color = c.foreground, fontSize = 16.5.sp, fontWeight = FontWeight.SemiBold)
        Text(
            text = "私钥由 Android Keystore AES-256-GCM 硬件级加密保护。将公钥加入任意节点的 ~/.ssh/authorized_keys 即可免密直连：",
            color = c.muted,
            fontSize = 12.sp,
            lineHeight = 18.sp,
        )
        Text("指纹：$fingerprint", color = c.dim, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(11.dp))
                .background(c.surface)
                .border(0.75.dp, c.border, RoundedCornerShape(11.dp))
                .padding(11.dp),
        ) {
            Text(publicKey, color = c.foreground, fontSize = 10.5.sp, fontFamily = FontFamily.Monospace)
        }
        Spacer(Modifier.height(2.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(40.dp)
                    .clip(CircleShape)
                    .background(c.surface)
                    .border(0.75.dp, c.border, CircleShape)
                    .clickable { onDismiss() },
                contentAlignment = Alignment.Center,
            ) {
                Text("关闭", color = c.muted, fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
            }
            Box(
                modifier = Modifier
                    .weight(1.25f)
                    .height(40.dp)
                    .clip(CircleShape)
                    .background(c.accent)
                    .clickable {
                        copyToClipboard(context, "Anywhere Public Key", publicKey)
                        copied = true
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (copied) "已复制公钥 ✓" else "复制公钥",
                    color = c.accentForeground,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

private fun copyToClipboard(context: Context, label: String, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
}
