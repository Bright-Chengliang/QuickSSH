// QuickSSH - PC Agent pairing & background keep-alive settings card
// Copyright (c) 2026 Chengliang Liu
// Author: https://github.com/Bright-Chengliang
// License: MIT License (see LICENSE)

package com.quickssh.app.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.quickssh.app.service.LanDiscoveryState
import com.quickssh.app.service.LanDiscoveryStatus
import com.quickssh.app.service.LanPairingState
import com.quickssh.app.service.LanPairingStatus
import com.quickssh.app.service.PendingPairingRequest
import kotlinx.coroutines.delay

@Composable
fun PcBridgeSettingsCard(
    language: AppLanguage,
    keepAliveEnabled: Boolean,
    keepAliveRunning: Boolean,
    discoveryState: LanDiscoveryState,
    pairingState: LanPairingState,
    lanAddresses: List<String>,
    onKeepAliveChange: (Boolean) -> Unit,
    onStartPairing: () -> Unit,
    onStopPairing: () -> Unit
) {
    val context = LocalContext.current
    var remainingSeconds by remember(pairingState.expiresAtMillis, pairingState.status) {
        mutableStateOf(
            if (pairingState.isActive) {
                ((pairingState.expiresAtMillis - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
            } else {
                0L
            }
        )
    }

    LaunchedEffect(pairingState.isActive, pairingState.expiresAtMillis) {
        while (pairingState.isActive) {
            val left = ((pairingState.expiresAtMillis - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
            remainingSeconds = left
            if (left <= 0L) break
            delay(1_000L)
        }
    }

    fun copy(label: String, text: String, toast: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(context, toast, Toast.LENGTH_SHORT).show()
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = language.text("电脑端 Agent 配对与后台常驻", "PC Agent Pairing & Background"),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = language.text(
                        "支持局域网自动发现（mDNS）、6 位一次性配对码授权（自动写入电脑公钥并下发令牌），以及可选后台轻保活。",
                        "Supports LAN auto-discovery (mDNS), 6-digit one-time pairing approval (auto-installs PC key & token), and optional background keep-alive."
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = language.text("后台常驻（网关 / 内置 SSH / mDNS）", "Keep Alive in Background"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = language.text(
                            if (keepAliveRunning) {
                                "常驻保活运行中：切后台后电脑 Agent 仍可连接。"
                            } else {
                                "开启后显示轻量通知，切后台/锁屏不断开网关与内置 SSH，并支持开机自启。"
                            },
                            if (keepAliveRunning) {
                                "Background keep-alive is active: PC agents can connect while QuickSSH is in background."
                            } else {
                                "Shows a low-priority notification to keep the gateway & SSH server alive in background and after reboot."
                            }
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (keepAliveRunning) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                Switch(checked = keepAliveEnabled, onCheckedChange = onKeepAliveChange)
            }

            val discoveryLabel = when (discoveryState.status) {
                LanDiscoveryStatus.REGISTERED -> language.text(
                    "局域网自动发现: 已广播 ${discoveryState.serviceName ?: "QuickSSH"} (端口 ${discoveryState.advertisedPort})",
                    "LAN discovery (mDNS): Advertising ${discoveryState.serviceName ?: "QuickSSH"} (port ${discoveryState.advertisedPort})"
                )
                LanDiscoveryStatus.REGISTERING -> language.text(
                    "局域网自动发现: 正在注册 mDNS...",
                    "LAN discovery (mDNS): Registering..."
                )
                LanDiscoveryStatus.ERROR -> language.text(
                    "局域网自动发现异常: ${discoveryState.errorMessage ?: "未知错误"}",
                    "LAN discovery error: ${discoveryState.errorMessage ?: "Unknown error"}"
                )
                LanDiscoveryStatus.STOPPED -> language.text(
                    "局域网自动发现: 未广播（开启内置 SSH 或配对时自动启用）",
                    "LAN discovery (mDNS): Idle (starts automatically with built-in SSH or pairing)"
                )
            }
            Text(
                text = discoveryLabel,
                style = MaterialTheme.typography.labelSmall,
                color = when (discoveryState.status) {
                    LanDiscoveryStatus.REGISTERED -> MaterialTheme.colorScheme.primary
                    LanDiscoveryStatus.ERROR -> MaterialTheme.colorScheme.error
                    else -> MaterialTheme.colorScheme.outline
                }
            )

            if (pairingState.isActive) {
                val formattedCode = pairingState.pairingCode.chunked(3).joinToString(" ")
                val pairCmd = "quickssh-pc pair ${pairingState.pairingCode}"
                val primaryIp = lanAddresses.firstOrNull()
                val directCmd = primaryIp?.let { "quickssh-pc pair ${pairingState.pairingCode} --host $it:${pairingState.port}" }

                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = language.text("一次性配对码", "One-time pairing code"),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            Text(
                                text = language.text("剩余 ${remainingSeconds}s", "${remainingSeconds}s left"),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        Text(
                            text = formattedCode,
                            fontSize = 28.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            letterSpacing = 4.sp,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                        Text(
                            text = when (pairingState.status) {
                                LanPairingStatus.PENDING_APPROVAL -> language.text(
                                    "已收到电脑请求，请在弹窗中确认允许接入。",
                                    "PC request received. Confirm in the dialog to allow access."
                                )
                                LanPairingStatus.APPROVED_WAITING_PICKUP -> language.text(
                                    "已允许，等待电脑接收凭据并自动关闭配对端口...",
                                    "Approved. Waiting for the PC to receive credentials..."
                                )
                                else -> language.text(
                                    "在电脑终端运行下方命令，或直接告诉电脑 Agent 这串 6 位配对码：",
                                    "Run the command below on your computer, or give this 6-digit code to your PC agent:"
                                )
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = pairCmd,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.weight(1f)
                            )
                            FeedbackTextButton(onClick = {
                                copy("quickssh_pair_cmd", pairCmd, language.text("已复制配对命令", "Copied pair command"))
                            }) {
                                Text(language.text("复制", "Copy"))
                            }
                        }
                        if (directCmd != null) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = language.text("直连兜底: ", "Direct: ") + "$primaryIp:${pairingState.port}",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.outline,
                                    modifier = Modifier.weight(1f)
                                )
                                FeedbackTextButton(onClick = {
                                    copy("quickssh_pair_direct", directCmd, language.text("已复制直连配对命令", "Copied direct pair command"))
                                }) {
                                    Text(language.text("复制直连", "Copy Direct"))
                                }
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            FeedbackOutlinedButton(onClick = onStopPairing) {
                                Text(language.text("取消配对", "Cancel Pairing"))
                            }
                        }
                    }
                }
            } else {
                pairingState.message?.takeIf { it.isNotBlank() }?.let { msg ->
                    val isError = pairingState.status == LanPairingStatus.FAILED
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = if (isError) {
                            MaterialTheme.colorScheme.errorContainer
                        } else {
                            MaterialTheme.colorScheme.secondaryContainer
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isError) {
                                MaterialTheme.colorScheme.onErrorContainer
                            } else {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            },
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }
                FeedbackButton(
                    onClick = onStartPairing,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(language.text("配对新电脑（生成 6 位配对码）", "Pair New Computer (6-digit Code)"))
                }
            }
        }
    }
}

@Composable
fun LanPairingApprovalDialog(
    language: AppLanguage,
    request: PendingPairingRequest,
    onApprove: () -> Unit,
    onReject: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onReject,
        title = {
            Text(language.text("允许此电脑接入 QuickSSH？", "Allow this computer to access QuickSSH?"))
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = language.text("电脑名称: ", "Computer: ") + request.clientName,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = language.text("来源地址: ", "Source IP: ") + request.remoteAddress,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace
                )
                Text(
                    text = language.text("SSH 公钥指纹: ", "SSH key fingerprint: ") + (
                        request.publicKeyFingerprint ?: language.text("未提供（仅下发网关令牌）", "None (bridge token only)")
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace
                )
                Text(
                    text = language.text(
                        "点击「允许接入」后，将自动开启 Agent 网关与内置 SSH 服务端、把该电脑公钥加入免密列表，并一次性下发网关访问令牌。",
                        "Allowing will enable the Agent Bridge and built-in SSH server, add this computer's public key for passwordless login, and send the bridge token once."
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline
                )
            }
        },
        confirmButton = {
            FeedbackButton(onClick = onApprove) {
                Text(language.text("允许接入", "Allow"))
            }
        },
        dismissButton = {
            FeedbackTextButton(onClick = onReject) {
                Text(language.text("拒绝", "Reject"))
            }
        }
    )
}
