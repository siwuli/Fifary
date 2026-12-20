package io.github.fifary.ui.components

import io.github.fifary.ui.S
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import io.github.fifary.data.LockMode
import io.github.fifary.data.PrivateVault
import io.github.fifary.ui.theme.Elev
import io.github.fifary.ui.theme.Radius
import io.github.fifary.ui.theme.Space

// 输入框：新建/重命名分组、设密码都用这一个。圆角用中等圆角，不是圆的。
@Composable
fun InputDialog(
    title: String,
    placeholder: String,
    confirmText: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
    initial: String = "",
    masked: Boolean = false,
    note: String? = null,
) {
    var value by remember { mutableStateOf(initial) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(Radius.sheet),
        containerColor = MaterialTheme.colorScheme.surface,
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        title = { Text(title, style = MaterialTheme.typography.titleMedium) },
        text = {
            Column {
                if (note != null) {
                    Text(
                        text = note,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = Space.s),
                    )
                }
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Box(Modifier.padding(horizontal = Space.m, vertical = Space.s)) {
                        if (value.isEmpty()) {
                            Text(
                                text = placeholder,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.outline,
                            )
                        }
                        BasicTextField(
                            value = value,
                            onValueChange = { value = it },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().focusRequester(focus),
                            visualTransformation = if (masked) {
                                PasswordVisualTransformation()
                            } else {
                                VisualTransformation.None
                            },
                            textStyle = MaterialTheme.typography.bodyMedium.copy(
                                color = MaterialTheme.colorScheme.onSurface,
                            ),
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(value) }, enabled = value.isNotBlank()) {
                Text(confirmText)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(S("取消")) }
        },
    )
}

@Composable
fun ConfirmDialog(
    title: String,
    text: String,
    confirmText: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(Radius.sheet),
        containerColor = MaterialTheme.colorScheme.surface,
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        title = { Text(title, style = MaterialTheme.typography.titleMedium) },
        text = { Text(text, style = MaterialTheme.typography.bodyMedium) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(confirmText, color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(S("取消")) }
        },
    )
}

data class BarAction(
    val label: String,
    val onClick: () -> Unit,
    val icon: ImageVector? = null,
    val enabled: Boolean = true,
)

internal enum class PasswordAsk { SET, VERIFY }

// 需要密码的动作统一走这里：没设过先设，设了没解锁先解，解锁了直接执行
class SecretGate internal constructor(private val unavailable: () -> Unit) {
    internal var ask by mutableStateOf<PasswordAsk?>(null)
    internal var error by mutableStateOf<String?>(null)
    // 由 rememberSecretGate 装上的系统指纹：有它就先验指纹，薄片等失败了再出来
    internal var biometric: (() -> Unit)? = null
    private var pending by mutableStateOf<((ByteArray) -> Unit)?>(null)

    fun run(action: (ByteArray) -> Unit) {
        if (PrivateVault.verified != true) return unavailable()
        when {
            !PrivateVault.enabled -> {
                pending = action
                error = null
                ask = PasswordAsk.SET
            }
            !PrivateVault.unlocked -> {
                pending = action
                error = null
                val fingerprint = biometric
                if (fingerprint == null) {
                    ask = PasswordAsk.VERIFY
                } else {
                    ask = null
                    fingerprint()
                }
            }
            else -> PrivateVault.key?.let(action)
        }
    }

    // 指纹没过 / 被取消 / 钥匙解不开：这时候才把键盘薄片放出来
    internal fun biometricFailed(message: String?) {
        error = message
        ask = PasswordAsk.VERIFY
    }

    internal fun set(password: String, mode: LockMode) {
        if (PrivateVault.setPassword(password, mode)) granted() else error = S("至少 4 位")
    }

    internal fun submit(password: String) {
        if (PrivateVault.unlock(password)) {
            error = null
            granted()
        } else {
            error = S("密码不对，再试一次")
        }
    }

    // 指纹已经在系统那边验过了
    internal fun granted() {
        ask = null
        error = null
        pending?.let { action -> PrivateVault.key?.let(action) }
        pending = null
    }

    internal fun dismiss() {
        ask = null
        error = null
        pending = null
    }
}

@Composable
fun rememberSecretGate(): SecretGate {
    val context = LocalContext.current
    val gate = remember(context) {
        SecretGate {
            val message = if (PrivateVault.verified == null) "私密自检中，请稍后重试" else "自检失败"
            Toast.makeText(context, S(message), Toast.LENGTH_SHORT).show()
        }
    }
    val fingerprint = PrivateVault.bioEnabled
    SideEffect {
        gate.biometric = if (fingerprint) {
            {
                bioUnlock(
                    context,
                    onOk = gate::granted,
                    onFail = { message -> gate.biometricFailed(message) },
                )
            }
        } else {
            null
        }
    }
    when (gate.ask) {
        PasswordAsk.SET -> LockSetupSheet(onDismiss = gate::dismiss, onDone = gate::set)
        PasswordAsk.VERIFY -> LockSheet(
            mode = PrivateVault.mode,
            pinLen = PrivateVault.pinLen,
            error = gate.error,
            onDismiss = gate::dismiss,
            onSubmit = gate::submit,
            onBiometric = gate.biometric,
        )
        null -> Unit
    }
    return gate
}


// 底部悬浮操作条：图标 + 文字，均匀分布，整条像一颗浮在内容上的胶囊
@Composable
fun FloatingActionBar(actions: List<BarAction>, modifier: Modifier = Modifier) {
    Bubble(
        shape = CircleShape,
        elevation = Elev.bubble,
        modifier = modifier,
    ) {
        Row(
            Modifier.padding(horizontal = Space.s, vertical = Space.xs),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            actions.forEach { action -> BarItem(action) }
        }
    }
}

@Composable
private fun BarItem(action: BarAction) {
    val tint = if (action.enabled) {
        MaterialTheme.colorScheme.onSurface
    } else {
        MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)
    }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .then(
                if (action.enabled) {
                    Modifier.springPressable(onClick = action.onClick)
                } else {
                    Modifier
                }
            )
            .padding(horizontal = Space.m, vertical = 2.dp),
    ) {
        if (action.icon != null) {
            Icon(
                imageVector = action.icon,
                contentDescription = action.label,
                tint = tint,
                modifier = Modifier.size(22.dp),
            )
        }
        Text(
            text = action.label,
            style = MaterialTheme.typography.labelSmall,
            color = tint,
            modifier = Modifier.padding(top = 3.dp),
        )
    }
}
