// QuickSSH - Private key directory selector, importer, generator, and editor UI
// Copyright (c) 2026 Chengliang Liu
// Author: https://github.com/Bright-Chengliang
// License: MIT License (see LICENSE)

package com.quickssh.app.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextFieldColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.quickssh.app.R
import com.quickssh.app.service.LocalPathResolver
import com.quickssh.app.service.SshKeyAlgorithm
import com.quickssh.app.service.SshKeyStore
import com.quickssh.app.service.StoredSshKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val MAX_IMPORT_BYTES = 128 * 1024

/**
 * Host-provided file picker launcher routed through MainActivity's centralized picker flow.
 */
val LocalPrivateKeyFilePicker = staticCompositionLocalOf<(((Uri?) -> Unit) -> Unit)?> { null }

private fun copyToClipboard(context: Context, label: String, text: String, toastMessage: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
    Toast.makeText(context, toastMessage, Toast.LENGTH_SHORT).show()
}

private fun readClipboardText(context: Context): String? {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    val item = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0) ?: return null
    return item.coerceToText(context)?.toString()
}

private fun readKeyFileFromUri(context: Context, uri: Uri): Pair<String, String> {
    val rawName = LocalPathResolver.getFileName(context.contentResolver, uri)
    val bytes = context.contentResolver.openInputStream(uri)?.use { stream ->
        val raw = stream.readBytes()
        if (raw.size > MAX_IMPORT_BYTES) {
            throw IllegalArgumentException("Key file is too large (>128 KB)")
        }
        raw
    } ?: throw IllegalArgumentException("Unable to read selected file")
    val content = String(bytes, StandardCharsets.UTF_8)
    return rawName to content
}

private fun formatKeyTimestamp(millis: Long): String {
    if (millis <= 0L) return ""
    return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(millis))
}

/**
 * Reusable private-key selector + action bar embedded into [SshAddScreen] and [EditServerDialog].
 *
 * Lets the user pick an existing key from QuickSSH's default `~/.ssh` directory, import a key file,
 * generate a new key pair, edit/rename/delete managed keys, copy the OpenSSH public key, or save
 * manually pasted private keys into `~/.ssh`.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PrivateKeyPickerSection(
    language: AppLanguage,
    privateKey: String,
    onPrivateKeyChange: (String) -> Unit,
    hasSavedPrivateKey: Boolean,
    isEditingOrCopy: Boolean,
    isError: Boolean,
    enabled: Boolean = true,
    fieldColors: TextFieldColors = OutlinedTextFieldDefaults.colors(),
    minLines: Int = 4
) {
    val context = LocalContext.current
    val keyDir = remember(context) { SshKeyStore.defaultKeyDirectory(context) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var storedKeys by remember { mutableStateOf<List<StoredSshKey>>(emptyList()) }
    var selectedKeyName by remember { mutableStateOf<String?>(null) }

    var showManagerDialog by remember { mutableStateOf(false) }
    var showCreateDialog by remember { mutableStateOf(false) }
    var editTargetKey by remember { mutableStateOf<StoredSshKey?>(null) }
    var importDraft by remember { mutableStateOf<Pair<String, String>?>(null) } // suggestedName to rawContent
    var showSavePastedDialog by remember { mutableStateOf(false) }

    LaunchedEffect(refreshTick, keyDir) {
        storedKeys = SshKeyStore.listKeys(keyDir)
    }

    LaunchedEffect(privateKey, storedKeys) {
        if (privateKey.isBlank()) {
            selectedKeyName = null
        } else if (selectedKeyName == null || storedKeys.none { it.name == selectedKeyName }) {
            selectedKeyName = SshKeyStore.findMatchingStoredKeyName(keyDir, privateKey)
        }
    }

    val selectedStoredKey = remember(selectedKeyName, storedKeys) {
        storedKeys.firstOrNull { it.name == selectedKeyName }
    }
    val pickKeyFile = LocalPrivateKeyFilePicker.current

    fun handleImportedUri(uri: Uri?) {
        if (uri == null) return
        runCatching { readKeyFileFromUri(context, uri) }.fold(
            onSuccess = { (fileName, content) ->
                val suggestedName = SshKeyStore.uniqueKeyName(keyDir, fileName)
                val inspection = SshKeyStore.inspectPrivateKey(content)
                if (inspection.isValidPrivateKey) {
                    runCatching {
                        SshKeyStore.saveKey(keyDir, suggestedName, content)
                    }.fold(
                        onSuccess = { saved ->
                            refreshTick++
                            selectedKeyName = saved.name
                            onPrivateKeyChange(SshKeyStore.readPrivateKey(keyDir, saved.name))
                            Toast.makeText(
                                context,
                                language.text("已导入私钥：${saved.name}", "Imported key: ${saved.name}"),
                                Toast.LENGTH_SHORT
                            ).show()
                        },
                        onFailure = {
                            importDraft = suggestedName to content
                        }
                    )
                } else {
                    importDraft = suggestedName to content
                }
            },
            onFailure = { err ->
                Toast.makeText(
                    context,
                    language.text("读取私钥文件失败：${err.message}", "Failed to read key file: ${err.message}"),
                    Toast.LENGTH_LONG
                ).show()
            }
        )
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = language.text(
                                "私钥库 (~/.ssh · ${storedKeys.size} 把)",
                                "Key Store (~/.ssh · ${storedKeys.size})"
                            ),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = language.text(
                                "从默认目录选择、导入、新建或编辑私钥",
                                "Select, import, generate, or edit keys in default folder"
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.outline
                        )
                    }
                    TextButton(
                        onClick = { showManagerDialog = true },
                        enabled = enabled,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Text(language.text("管理", "Manage"), style = MaterialTheme.typography.labelMedium)
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FeedbackOutlinedButton(
                        onClick = { showManagerDialog = true },
                        enabled = enabled,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            language.text("选择", "Select"),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    FeedbackOutlinedButton(
                        onClick = { pickKeyFile?.invoke(::handleImportedUri) },
                        enabled = enabled && pickKeyFile != null,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            language.text("导入", "Import"),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    FeedbackOutlinedButton(
                        onClick = { showCreateDialog = true },
                        enabled = enabled,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            language.text("新建", "Create"),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                if (selectedStoredKey != null) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Check,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(16.dp)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "${selectedStoredKey.name}  (${selectedStoredKey.algorithm})",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                selectedStoredKey.fingerprint?.let { fp ->
                                    Text(
                                        text = fp,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.outline,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            if (!selectedStoredKey.publicKeyLine.isNullOrBlank()) {
                                TextButton(
                                    onClick = {
                                        copyToClipboard(
                                            context,
                                            "ssh_public_key",
                                            selectedStoredKey.publicKeyLine,
                                            language.text("已复制公钥到剪贴板", "Public key copied to clipboard")
                                        )
                                    },
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                                ) {
                                    Text(language.text("公钥", "PubKey"), style = MaterialTheme.typography.labelSmall)
                                }
                            }
                            TextButton(
                                onClick = { editTargetKey = selectedStoredKey },
                                enabled = enabled,
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                            ) {
                                Text(language.text("编辑", "Edit"), style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                    if (selectedStoredKey.isEncrypted) {
                        Text(
                            text = language.text(
                                "提示：检测到此私钥带有口令加密，当前直连仅支持无口令私钥，请先解密或改用无口令私钥。",
                                "Note: This key is passphrase-encrypted. Direct SSH auth currently requires an unencrypted key."
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        }

        OutlinedTextField(
            value = privateKey,
            onValueChange = { updated ->
                onPrivateKeyChange(updated)
                if (updated.isBlank()) selectedKeyName = null
            },
            label = {
                Text(
                    when {
                        selectedStoredKey != null -> language.text(
                            "私钥内容（已从 ~/.ssh/${selectedStoredKey.name} 加载）",
                            "Private key (loaded from ~/.ssh/${selectedStoredKey.name})"
                        )
                        isEditingOrCopy && hasSavedPrivateKey -> language.text(
                            "私钥（留空保持已保存私钥）",
                            "Private key (blank keeps saved key)"
                        )
                        else -> language.text("私钥内容（或直接粘贴 OpenSSH/PEM 私钥）", "Private key (or paste OpenSSH/PEM key)")
                    }
                )
            },
            placeholder = { Text("-----BEGIN OPENSSH PRIVATE KEY-----") },
            isError = isError,
            supportingText = {
                if (isError) {
                    Text(language.text("请选择、导入或粘贴私钥", "Select, import, or paste a private key"))
                }
            },
            minLines = minLines,
            maxLines = 6,
            enabled = enabled,
            colors = fieldColors,
            modifier = Modifier.fillMaxWidth()
        )

        if (enabled && privateKey.isNotBlank() && selectedStoredKey == null && SshKeyStore.looksLikePrivateKeyText(privateKey)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(
                    onClick = { showSavePastedDialog = true },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                ) {
                    Icon(imageVector = Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        language.text("保存当前私钥到 ~/.ssh 私钥库", "Save pasted key to ~/.ssh key store"),
                        style = MaterialTheme.typography.labelMedium
                    )
                }
            }
        }
    }

    if (showManagerDialog) {
        PrivateKeyManagerDialog(
            language = language,
            selectionMode = true,
            selectedKeyName = selectedKeyName,
            onSelectKey = { key, content ->
                selectedKeyName = key.name
                onPrivateKeyChange(content)
                refreshTick++
                showManagerDialog = false
            },
            onKeysChanged = {
                refreshTick++
                // If the currently selected key was edited/renamed or deleted, resync.
                val current = selectedKeyName
                if (current != null) {
                    val freshList = SshKeyStore.listKeys(keyDir)
                    if (freshList.any { it.name == current }) {
                        runCatching { SshKeyStore.readPrivateKey(keyDir, current) }
                            .onSuccess { onPrivateKeyChange(it) }
                    } else {
                        selectedKeyName = null
                    }
                }
            },
            onDismiss = {
                refreshTick++
                showManagerDialog = false
            }
        )
    }

    if (showCreateDialog) {
        CreatePrivateKeyDialog(
            language = language,
            onCreated = { created, content ->
                refreshTick++
                selectedKeyName = created.name
                onPrivateKeyChange(content)
            },
            onDismiss = { showCreateDialog = false }
        )
    }

    val activeEditKey = editTargetKey
    if (activeEditKey != null) {
        val initialContent = remember(activeEditKey.name, refreshTick) {
            runCatching { SshKeyStore.readPrivateKey(keyDir, activeEditKey.name) }.getOrDefault("")
        }
        EditPrivateKeyDialog(
            language = language,
            title = language.text("编辑私钥", "Edit Private Key"),
            initialName = activeEditKey.name,
            originalName = activeEditKey.name,
            initialContent = initialContent,
            onSaved = { saved, content ->
                refreshTick++
                selectedKeyName = saved.name
                onPrivateKeyChange(content)
                editTargetKey = null
            },
            onDismiss = { editTargetKey = null }
        )
    }

    val draft = importDraft
    if (draft != null) {
        EditPrivateKeyDialog(
            language = language,
            title = language.text("导入并校对私钥", "Import & Verify Private Key"),
            initialName = draft.first,
            originalName = null,
            initialContent = draft.second,
            onSaved = { saved, content ->
                refreshTick++
                selectedKeyName = saved.name
                onPrivateKeyChange(content)
                importDraft = null
            },
            onDismiss = { importDraft = null }
        )
    }

    if (showSavePastedDialog) {
        val suggested = remember(refreshTick) { SshKeyStore.uniqueKeyName(keyDir, "id_imported") }
        EditPrivateKeyDialog(
            language = language,
            title = language.text("保存到 ~/.ssh 私钥库", "Save to ~/.ssh Key Store"),
            initialName = suggested,
            originalName = null,
            initialContent = privateKey,
            onSaved = { saved, content ->
                refreshTick++
                selectedKeyName = saved.name
                onPrivateKeyChange(content)
                showSavePastedDialog = false
            },
            onDismiss = { showSavePastedDialog = false }
        )
    }
}

/**
 * Settings card for managing SSH private keys in QuickSSH's default `~/.ssh` directory.
 */
@Composable
fun PrivateKeySettingsCard(
    language: AppLanguage
) {
    val context = LocalContext.current
    val keyDir = remember(context) { SshKeyStore.defaultKeyDirectory(context) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var storedKeys by remember { mutableStateOf<List<StoredSshKey>>(emptyList()) }
    var showManagerDialog by remember { mutableStateOf(false) }
    var showCreateDialog by remember { mutableStateOf(false) }
    var importDraft by remember { mutableStateOf<Pair<String, String>?>(null) }

    LaunchedEffect(refreshTick, keyDir) {
        storedKeys = SshKeyStore.listKeys(keyDir)
    }
    val pickKeyFile = LocalPrivateKeyFilePicker.current

    fun handleSettingsImportUri(uri: Uri?) {
        if (uri == null) return
        runCatching { readKeyFileFromUri(context, uri) }.fold(
            onSuccess = { (fileName, content) ->
                val suggestedName = SshKeyStore.uniqueKeyName(keyDir, fileName)
                val inspection = SshKeyStore.inspectPrivateKey(content)
                if (inspection.isValidPrivateKey) {
                    runCatching { SshKeyStore.saveKey(keyDir, suggestedName, content) }.fold(
                        onSuccess = { saved ->
                            refreshTick++
                            Toast.makeText(
                                context,
                                language.text("已导入私钥：${saved.name}", "Imported key: ${saved.name}"),
                                Toast.LENGTH_SHORT
                            ).show()
                        },
                        onFailure = { importDraft = suggestedName to content }
                    )
                } else {
                    importDraft = suggestedName to content
                }
            },
            onFailure = { err ->
                Toast.makeText(
                    context,
                    language.text("读取私钥文件失败：${err.message}", "Failed to read key file: ${err.message}"),
                    Toast.LENGTH_LONG
                ).show()
            }
        )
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
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = language.text("SSH 私钥库 (~/.ssh)", "SSH Private Key Store (~/.ssh)"),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = language.text(
                            "统一管理默认目录下的 SSH 私钥（当前 ${storedKeys.size} 把），添加或编辑服务器时可直接选用。",
                            "Manage SSH private keys in the default directory (${storedKeys.size} stored) and reuse them across servers."
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
            }

            Text(
                text = keyDir.absolutePath,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.outline,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )

            if (storedKeys.isNotEmpty()) {
                Text(
                    text = storedKeys.take(4).joinToString(" · ") { "${it.name} (${it.algorithm})" } +
                        if (storedKeys.size > 4) " …" else "",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FeedbackButton(
                    onClick = { showManagerDialog = true },
                    modifier = Modifier.weight(1.2f)
                ) {
                    Text(language.text("管理私钥", "Manage Keys"), maxLines = 1)
                }
                FeedbackOutlinedButton(
                    onClick = { pickKeyFile?.invoke(::handleSettingsImportUri) },
                    enabled = pickKeyFile != null,
                    modifier = Modifier.weight(1f)
                ) {
                    Text(language.text("导入", "Import"), maxLines = 1)
                }
                FeedbackOutlinedButton(
                    onClick = { showCreateDialog = true },
                    modifier = Modifier.weight(1f)
                ) {
                    Text(language.text("新建", "Create"), maxLines = 1)
                }
            }
        }
    }

    if (showManagerDialog) {
        PrivateKeyManagerDialog(
            language = language,
            selectionMode = false,
            selectedKeyName = null,
            onSelectKey = null,
            onKeysChanged = { refreshTick++ },
            onDismiss = {
                refreshTick++
                showManagerDialog = false
            }
        )
    }

    if (showCreateDialog) {
        CreatePrivateKeyDialog(
            language = language,
            onCreated = { _, _ -> refreshTick++ },
            onDismiss = { showCreateDialog = false }
        )
    }

    val draft = importDraft
    if (draft != null) {
        EditPrivateKeyDialog(
            language = language,
            title = language.text("导入并校对私钥", "Import & Verify Private Key"),
            initialName = draft.first,
            originalName = null,
            initialContent = draft.second,
            onSaved = { _, _ ->
                refreshTick++
                importDraft = null
            },
            onDismiss = { importDraft = null }
        )
    }
}

/**
 * Full-featured modal manager for QuickSSH's default `~/.ssh` private key directory.
 * Supports: list, select, file import, paste import, generate new keypair, copy public key,
 * edit/rename, and delete.
 */
@Composable
fun PrivateKeyManagerDialog(
    language: AppLanguage,
    selectionMode: Boolean,
    selectedKeyName: String? = null,
    onSelectKey: ((StoredSshKey, String) -> Unit)? = null,
    onKeysChanged: () -> Unit = {},
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val keyDir = remember(context) { SshKeyStore.defaultKeyDirectory(context) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var keys by remember { mutableStateOf<List<StoredSshKey>>(emptyList()) }
    var statusError by remember { mutableStateOf<String?>(null) }

    var showCreateDialog by remember { mutableStateOf(false) }
    var showPasteImportDialog by remember { mutableStateOf(false) }
    var editTargetKey by remember { mutableStateOf<StoredSshKey?>(null) }
    var importDraft by remember { mutableStateOf<Pair<String, String>?>(null) }
    var deleteTargetKey by remember { mutableStateOf<StoredSshKey?>(null) }
    var previewPublicKeyTarget by remember { mutableStateOf<StoredSshKey?>(null) }

    LaunchedEffect(refreshTick, keyDir) {
        keys = SshKeyStore.listKeys(keyDir)
    }
    val pickKeyFile = LocalPrivateKeyFilePicker.current

    fun handleManagerImportUri(uri: Uri?) {
        if (uri == null) return
        statusError = null
        runCatching { readKeyFileFromUri(context, uri) }.fold(
            onSuccess = { (fileName, content) ->
                val suggestedName = SshKeyStore.uniqueKeyName(keyDir, fileName)
                val inspection = SshKeyStore.inspectPrivateKey(content)
                if (inspection.isValidPrivateKey) {
                    runCatching { SshKeyStore.saveKey(keyDir, suggestedName, content) }.fold(
                        onSuccess = { saved ->
                            refreshTick++
                            onKeysChanged()
                            Toast.makeText(
                                context,
                                language.text("已导入私钥：${saved.name}", "Imported key: ${saved.name}"),
                                Toast.LENGTH_SHORT
                            ).show()
                        },
                        onFailure = { importDraft = suggestedName to content }
                    )
                } else {
                    importDraft = suggestedName to content
                }
            },
            onFailure = { err ->
                statusError = language.text(
                    "读取文件失败：${err.message}",
                    "Failed to read file: ${err.message}"
                )
            }
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = if (selectionMode) {
                        language.text("选择或管理私钥", "Select or Manage Private Keys")
                    } else {
                        language.text("SSH 私钥库管理", "SSH Private Key Store")
                    },
                    style = MaterialTheme.typography.titleMedium
                )
                Text(
                    text = "~/.ssh (${keyDir.absolutePath})",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.outline,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    FeedbackButton(
                        onClick = { showCreateDialog = true },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(language.text("+ 新建", "+ New"), maxLines = 1)
                    }
                    FeedbackOutlinedButton(
                        onClick = { pickKeyFile?.invoke(::handleManagerImportUri) },
                        enabled = pickKeyFile != null,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(language.text("导入文件", "File"), maxLines = 1)
                    }
                    FeedbackOutlinedButton(
                        onClick = { showPasteImportDialog = true },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(language.text("粘贴导入", "Paste"), maxLines = 1)
                    }
                }

                if (!statusError.isNullOrBlank()) {
                    Text(
                        text = statusError.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }

                if (keys.isEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = language.text("默认目录 ~/.ssh 下暂无私钥", "No private keys found in ~/.ssh"),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = language.text(
                                    "可点击上方「+ 新建」生成 Ed25519/RSA 密钥，或「导入文件 / 粘贴导入」已有私钥；通过内置终端放入 ~/.ssh 的私钥也会自动显示在这里。",
                                    "Tap '+ New' to generate an Ed25519/RSA key pair, or import/paste an existing key. Keys placed in ~/.ssh via local shell also appear here automatically."
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.outline
                            )
                        }
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(keys, key = { it.name }) { key ->
                            val isSelected = selectedKeyName == key.name
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (isSelected) {
                                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
                                },
                                border = BorderStroke(
                                    width = if (isSelected) 1.5.dp else 1.dp,
                                    color = if (isSelected) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)
                                    }
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = selectionMode && onSelectKey != null) {
                                        runCatching { SshKeyStore.readPrivateKey(keyDir, key.name) }.fold(
                                            onSuccess = { content -> onSelectKey?.invoke(key, content) },
                                            onFailure = { err -> statusError = err.message }
                                        )
                                    }
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Icon(
                                            imageVector = if (isSelected) Icons.Default.Check else Icons.Default.Lock,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Text(
                                            text = key.name,
                                            style = MaterialTheme.typography.titleSmall,
                                            fontFamily = FontFamily.Monospace,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Surface(
                                            shape = RoundedCornerShape(6.dp),
                                            color = MaterialTheme.colorScheme.secondaryContainer
                                        ) {
                                            Text(
                                                text = key.algorithm,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                            )
                                        }
                                    }

                                    if (key.isEncrypted) {
                                        Text(
                                            text = language.text(
                                                "含口令加密（直连需先解密）",
                                                "Passphrase-protected (decrypt before direct auth)"
                                            ),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.error
                                        )
                                    }

                                    key.fingerprint?.let { fp ->
                                        Text(
                                            text = fp,
                                            style = MaterialTheme.typography.labelSmall,
                                            fontFamily = FontFamily.Monospace,
                                            color = MaterialTheme.colorScheme.outline,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }

                                    val timestamp = formatKeyTimestamp(key.lastModified)
                                    if (timestamp.isNotBlank() || !key.comment.isNullOrBlank()) {
                                        Text(
                                            text = listOfNotNull(key.comment, timestamp.takeIf { it.isNotBlank() }).joinToString(" · "),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.outline,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }

                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.End,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        if (selectionMode && onSelectKey != null) {
                                            TextButton(
                                                onClick = {
                                                    runCatching { SshKeyStore.readPrivateKey(keyDir, key.name) }.fold(
                                                        onSuccess = { content -> onSelectKey(key, content) },
                                                        onFailure = { err -> statusError = err.message }
                                                    )
                                                },
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                            ) {
                                                Text(language.text("选用", "Use"), style = MaterialTheme.typography.labelMedium)
                                            }
                                        }
                                        if (!key.publicKeyLine.isNullOrBlank()) {
                                            TextButton(
                                                onClick = { previewPublicKeyTarget = key },
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                            ) {
                                                Icon(
                                                    painter = painterResource(R.drawable.ic_content_copy),
                                                    contentDescription = null,
                                                    modifier = Modifier.size(14.dp)
                                                )
                                                Spacer(modifier = Modifier.width(3.dp))
                                                Text(language.text("公钥", "PubKey"), style = MaterialTheme.typography.labelMedium)
                                            }
                                        }
                                        TextButton(
                                            onClick = { editTargetKey = key },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.Edit,
                                                contentDescription = null,
                                                modifier = Modifier.size(14.dp)
                                            )
                                            Spacer(modifier = Modifier.width(3.dp))
                                            Text(language.text("编辑", "Edit"), style = MaterialTheme.typography.labelMedium)
                                        }
                                        TextButton(
                                            onClick = { deleteTargetKey = key },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.Delete,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.error,
                                                modifier = Modifier.size(14.dp)
                                            )
                                            Spacer(modifier = Modifier.width(3.dp))
                                            Text(
                                                language.text("删除", "Delete"),
                                                color = MaterialTheme.colorScheme.error,
                                                style = MaterialTheme.typography.labelMedium
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(language.text("关闭", "Close"))
            }
        }
    )

    if (showCreateDialog) {
        CreatePrivateKeyDialog(
            language = language,
            onCreated = { created, content ->
                refreshTick++
                onKeysChanged()
                if (selectionMode && onSelectKey != null) {
                    onSelectKey(created, content)
                }
            },
            onDismiss = { showCreateDialog = false }
        )
    }

    if (showPasteImportDialog) {
        val suggested = remember(refreshTick) { SshKeyStore.uniqueKeyName(keyDir, "id_imported") }
        EditPrivateKeyDialog(
            language = language,
            title = language.text("粘贴导入私钥", "Paste & Import Private Key"),
            initialName = suggested,
            originalName = null,
            initialContent = "",
            onSaved = { saved, content ->
                refreshTick++
                onKeysChanged()
                showPasteImportDialog = false
                if (selectionMode && onSelectKey != null) {
                    onSelectKey(saved, content)
                }
            },
            onDismiss = { showPasteImportDialog = false }
        )
    }

    val activeEdit = editTargetKey
    if (activeEdit != null) {
        val initialContent = remember(activeEdit.name, refreshTick) {
            runCatching { SshKeyStore.readPrivateKey(keyDir, activeEdit.name) }.getOrDefault("")
        }
        EditPrivateKeyDialog(
            language = language,
            title = language.text("编辑私钥", "Edit Private Key"),
            initialName = activeEdit.name,
            originalName = activeEdit.name,
            initialContent = initialContent,
            onSaved = { _, _ ->
                refreshTick++
                onKeysChanged()
                editTargetKey = null
            },
            onDismiss = { editTargetKey = null }
        )
    }

    val draft = importDraft
    if (draft != null) {
        EditPrivateKeyDialog(
            language = language,
            title = language.text("导入并校对私钥", "Import & Verify Private Key"),
            initialName = draft.first,
            originalName = null,
            initialContent = draft.second,
            onSaved = { saved, content ->
                refreshTick++
                onKeysChanged()
                importDraft = null
                if (selectionMode && onSelectKey != null) {
                    onSelectKey(saved, content)
                }
            },
            onDismiss = { importDraft = null }
        )
    }

    val toDelete = deleteTargetKey
    if (toDelete != null) {
        AlertDialog(
            onDismissRequest = { deleteTargetKey = null },
            title = { Text(language.text("删除私钥", "Delete Private Key")) },
            text = {
                Text(
                    language.text(
                        "确认从 ~/.ssh 中删除私钥 \"${toDelete.name}\"（及对应的 .pub 公钥文件）？已保存进服务器配置里的副本不会受影响。",
                        "Delete private key \"${toDelete.name}\" (and its .pub file) from ~/.ssh? Copies already saved in server configs are unaffected."
                    )
                )
            },
            confirmButton = {
                FeedbackButton(
                    onClick = {
                        runCatching { SshKeyStore.deleteKey(keyDir, toDelete.name) }
                        deleteTargetKey = null
                        refreshTick++
                        onKeysChanged()
                        Toast.makeText(
                            context,
                            language.text("已删除：${toDelete.name}", "Deleted: ${toDelete.name}"),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                ) {
                    Text(language.text("确认删除", "Delete"))
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTargetKey = null }) {
                    Text(language.text("取消", "Cancel"))
                }
            }
        )
    }

    val pubPreview = previewPublicKeyTarget
    if (pubPreview != null && !pubPreview.publicKeyLine.isNullOrBlank()) {
        AlertDialog(
            onDismissRequest = { previewPublicKeyTarget = null },
            title = { Text("${pubPreview.name}.pub") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = language.text(
                            "将下面这行 OpenSSH 公钥追加到目标服务器的 ~/.ssh/authorized_keys 即可免密登录：",
                            "Append this OpenSSH public key line to ~/.ssh/authorized_keys on the target server:"
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline
                    )
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = pubPreview.publicKeyLine,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                    pubPreview.fingerprint?.let { fp ->
                        Text(
                            text = fp,
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            },
            confirmButton = {
                FeedbackButton(
                    onClick = {
                        copyToClipboard(
                            context,
                            "ssh_public_key",
                            pubPreview.publicKeyLine,
                            language.text("已复制公钥到剪贴板", "Public key copied to clipboard")
                        )
                        previewPublicKeyTarget = null
                    }
                ) {
                    Text(language.text("复制公钥", "Copy Public Key"))
                }
            },
            dismissButton = {
                TextButton(onClick = { previewPublicKeyTarget = null }) {
                    Text(language.text("关闭", "Close"))
                }
            }
        )
    }
}

/**
 * Generates a new Ed25519 / RSA 3072 / ECDSA P-256 SSH key pair in `~/.ssh`,
 * then immediately shows the OpenSSH public key for one-tap copying.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun CreatePrivateKeyDialog(
    language: AppLanguage,
    onCreated: (StoredSshKey, String) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val keyDir = remember(context) { SshKeyStore.defaultKeyDirectory(context) }

    var algorithm by remember { mutableStateOf(SshKeyAlgorithm.ED25519) }
    var keyName by remember { mutableStateOf(SshKeyStore.uniqueKeyName(keyDir, SshKeyAlgorithm.ED25519.defaultFileName)) }
    var customNameEdited by remember { mutableStateOf(false) }
    var comment by remember { mutableStateOf(SshKeyStore.DEFAULT_COMMENT) }
    var isGenerating by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var createdPair by remember { mutableStateOf<Pair<StoredSshKey, String>?>(null) }

    val result = createdPair
    if (result != null) {
        val (createdKey, privateContent) = result
        AlertDialog(
            onDismissRequest = {
                onCreated(createdKey, privateContent)
                onDismiss()
            },
            title = { Text(language.text("密钥已创建", "SSH Key Created")) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = language.text(
                            "已保存到 ~/.ssh/${createdKey.name}（${createdKey.algorithm}）。请把下方公钥添加到目标服务器的 ~/.ssh/authorized_keys：",
                            "Saved to ~/.ssh/${createdKey.name} (${createdKey.algorithm}). Add this public key to ~/.ssh/authorized_keys on your server:"
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline
                    )
                    createdKey.fingerprint?.let { fp ->
                        Text(
                            text = fp,
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    createdKey.publicKeyLine?.let { pub ->
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = pub,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.padding(10.dp)
                            )
                        }
                    }
                }
            },
            confirmButton = {
                FeedbackButton(
                    onClick = {
                        createdKey.publicKeyLine?.let { pub ->
                            copyToClipboard(
                                context,
                                "ssh_public_key",
                                pub,
                                language.text("已复制公钥到剪贴板", "Public key copied to clipboard")
                            )
                        }
                        onCreated(createdKey, privateContent)
                        onDismiss()
                    }
                ) {
                    Text(language.text("复制公钥并完成", "Copy Public Key & Done"))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        onCreated(createdKey, privateContent)
                        onDismiss()
                    }
                ) {
                    Text(language.text("完成", "Done"))
                }
            }
        )
        return
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(language.text("新建 SSH 密钥对", "Generate SSH Key Pair")) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = language.text("密钥算法", "Key Algorithm"),
                    style = MaterialTheme.typography.titleSmall
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    SshKeyAlgorithm.values().forEach { algo ->
                        FilterChip(
                            selected = algorithm == algo,
                            enabled = !isGenerating,
                            onClick = {
                                algorithm = algo
                                if (!customNameEdited) {
                                    keyName = SshKeyStore.uniqueKeyName(keyDir, algo.defaultFileName)
                                }
                                errorMessage = null
                            },
                            label = {
                                Text(
                                    if (algo == SshKeyAlgorithm.ED25519) {
                                        language.text("Ed25519 (推荐)", "Ed25519")
                                    } else {
                                        algo.displayName
                                    },
                                    maxLines = 1
                                )
                            }
                        )
                    }
                }

                OutlinedTextField(
                    value = keyName,
                    onValueChange = {
                        keyName = it.trim()
                        customNameEdited = true
                        errorMessage = null
                    },
                    label = { Text(language.text("密钥文件名（存入 ~/.ssh/）", "Key filename (saved to ~/.ssh/)")) },
                    placeholder = { Text(algorithm.defaultFileName) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = comment,
                    onValueChange = { comment = it },
                    label = { Text(language.text("公钥注释（可选）", "Public key comment (optional)")) },
                    placeholder = { Text(SshKeyStore.DEFAULT_COMMENT) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                if (!errorMessage.isNullOrBlank()) {
                    Text(
                        text = errorMessage.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            FeedbackButton(
                enabled = !isGenerating,
                onClick = {
                    errorMessage = null
                    isGenerating = true
                    scope.launch {
                        val res = withContext(Dispatchers.Default) {
                            runCatching {
                                val stored = SshKeyStore.generateKey(
                                    keyDir = keyDir,
                                    name = keyName,
                                    algorithm = algorithm,
                                    comment = comment,
                                    overwrite = false
                                )
                                val content = SshKeyStore.readPrivateKey(keyDir, stored.name)
                                stored to content
                            }
                        }
                        isGenerating = false
                        res.fold(
                            onSuccess = { pair -> createdPair = pair },
                            onFailure = { err ->
                                errorMessage = err.message ?: language.text("密钥生成失败", "Key generation failed")
                            }
                        )
                    }
                }
            ) {
                Text(
                    if (isGenerating) {
                        language.text("生成中...", "Generating...")
                    } else {
                        language.text("生成密钥", "Generate")
                    }
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(language.text("取消", "Cancel"))
            }
        }
    )
}

/**
 * Dialog for editing an existing key (rename + edit PEM content) or importing/saving a pasted/file key.
 */
@Composable
fun EditPrivateKeyDialog(
    language: AppLanguage,
    title: String,
    initialName: String,
    originalName: String?,
    initialContent: String,
    onSaved: (StoredSshKey, String) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val keyDir = remember(context) { SshKeyStore.defaultKeyDirectory(context) }

    var keyName by remember(initialName, originalName) { mutableStateOf(initialName) }
    var content by remember(initialContent, originalName) { mutableStateOf(initialContent) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    val inspection = remember(content) {
        if (content.isBlank()) null else SshKeyStore.inspectPrivateKey(content)
    }
    val pickKeyFile = LocalPrivateKeyFilePicker.current

    fun handleEditPickUri(uri: Uri?) {
        if (uri == null) return
        runCatching { readKeyFileFromUri(context, uri) }.fold(
            onSuccess = { (fileName, fileContent) ->
                content = fileContent
                if (originalName == null && (keyName.isBlank() || keyName.startsWith("id_imported"))) {
                    keyName = SshKeyStore.uniqueKeyName(keyDir, fileName)
                }
                errorMessage = null
            },
            onFailure = { err ->
                errorMessage = err.message
            }
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = keyName,
                    onValueChange = {
                        keyName = it.trim()
                        errorMessage = null
                    },
                    label = { Text(language.text("密钥文件名（~/.ssh/）", "Key filename (~/.ssh/)")) },
                    placeholder = { Text("id_ed25519") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FeedbackOutlinedButton(
                        onClick = { pickKeyFile?.invoke(::handleEditPickUri) },
                        enabled = pickKeyFile != null,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(language.text("从文件读取", "Load File"), maxLines = 1)
                    }
                    FeedbackOutlinedButton(
                        onClick = {
                            val clip = readClipboardText(context)
                            if (clip.isNullOrBlank()) {
                                Toast.makeText(
                                    context,
                                    language.text("剪贴板为空", "Clipboard is empty"),
                                    Toast.LENGTH_SHORT
                                ).show()
                            } else {
                                content = clip
                                errorMessage = null
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(language.text("粘贴剪贴板", "Paste"), maxLines = 1)
                    }
                }

                OutlinedTextField(
                    value = content,
                    onValueChange = {
                        content = it
                        errorMessage = null
                    },
                    label = { Text(language.text("私钥 PEM 内容", "Private Key PEM Content")) },
                    placeholder = { Text("-----BEGIN OPENSSH PRIVATE KEY-----") },
                    minLines = 5,
                    maxLines = 10,
                    modifier = Modifier.fillMaxWidth()
                )

                if (inspection != null) {
                    if (inspection.isValidPrivateKey) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(8.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text(
                                    text = language.text(
                                        "校验通过：${inspection.algorithm}" + if (inspection.isEncrypted) "（含口令）" else "",
                                        "Valid key: ${inspection.algorithm}" + if (inspection.isEncrypted) " (encrypted)" else ""
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                inspection.fingerprint?.let { fp ->
                                    Text(
                                        text = fp,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.outline,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    } else {
                        Text(
                            text = inspection.errorMessage ?: language.text("私钥格式无效", "Invalid private key format"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }

                if (!errorMessage.isNullOrBlank()) {
                    Text(
                        text = errorMessage.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            FeedbackButton(
                onClick = {
                    errorMessage = null
                    runCatching {
                        val saved = SshKeyStore.saveKey(
                            keyDir = keyDir,
                            name = keyName,
                            privateKeyContent = content,
                            originalName = originalName,
                            overwrite = originalName != null && originalName == keyName.trim()
                        )
                        val normalized = SshKeyStore.readPrivateKey(keyDir, saved.name)
                        saved to normalized
                    }.fold(
                        onSuccess = { (saved, normalized) ->
                            Toast.makeText(
                                context,
                                language.text("已保存私钥：${saved.name}", "Saved key: ${saved.name}"),
                                Toast.LENGTH_SHORT
                            ).show()
                            onSaved(saved, normalized)
                        },
                        onFailure = { err ->
                            errorMessage = err.message ?: language.text("保存失败", "Failed to save key")
                        }
                    )
                }
            ) {
                Text(language.text("保存", "Save"))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(language.text("取消", "Cancel"))
            }
        }
    )
}
