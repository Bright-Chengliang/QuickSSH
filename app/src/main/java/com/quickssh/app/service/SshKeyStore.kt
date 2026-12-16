// QuickSSH - Managed SSH private key store (~/.ssh)
// Copyright (c) 2026 Chengliang Liu
// Author: https://github.com/Bright-Chengliang
// License: MIT License (see LICENSE)

package com.quickssh.app.service

import android.content.Context
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.KeyType
import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.bouncycastle.crypto.generators.ECKeyPairGenerator
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.generators.RSAKeyPairGenerator
import org.bouncycastle.crypto.params.ECDomainParameters
import org.bouncycastle.crypto.params.ECKeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.RSAKeyGenerationParameters
import org.bouncycastle.crypto.util.OpenSSHPrivateKeyUtil
import org.bouncycastle.crypto.util.OpenSSHPublicKeyUtil
import org.bouncycastle.jce.ECNamedCurveTable
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.io.File
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Security
import java.security.interfaces.DSAPublicKey
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPublicKey
import java.util.Base64

enum class SshKeyAlgorithm(
    val displayName: String,
    val defaultFileName: String
) {
    ED25519("Ed25519", "id_ed25519"),
    RSA_3072("RSA 3072", "id_rsa"),
    ECDSA_256("ECDSA P-256", "id_ecdsa")
}

data class StoredSshKey(
    val name: String,
    val filePath: String,
    val algorithm: String,
    val fingerprint: String?,
    val publicKeyLine: String?,
    val comment: String?,
    val isEncrypted: Boolean,
    val lastModified: Long,
    val sizeBytes: Long
)

data class KeyInspection(
    val isValidPrivateKey: Boolean,
    val algorithm: String,
    val fingerprint: String? = null,
    val publicKeyLine: String? = null,
    val comment: String? = null,
    val isEncrypted: Boolean = false,
    val errorMessage: String? = null
)

/**
 * Manages SSH private keys in QuickSSH's default key storage directory (`<filesDir>/.ssh`, i.e., `~/.ssh`).
 *
 * Keys created or imported here live as standard OpenSSH files (`~/.ssh/<name>` with owner-only permissions
 * and optional `~/.ssh/<name>.pub`), so both the QuickSSH UI and the built-in shell / SSH server share
 * the same default directory seamlessly.
 */
object SshKeyStore {
    const val DEFAULT_KEYS_SUBDIR = ".ssh"
    const val DEFAULT_COMMENT = "quickssh@android"
    private const val MAX_KEY_FILE_BYTES = 128L * 1024L
    private const val MAX_KEY_NAME_LENGTH = 64

    private val RESERVED_FILENAMES = setOf(
        "authorized_keys",
        "authorized_keys2",
        "known_hosts",
        "known_hosts.old",
        "config",
        "environment",
        "rc"
    )

    private val PRIVATE_KEY_HEADERS = listOf(
        "-----BEGIN OPENSSH PRIVATE KEY-----",
        "-----BEGIN RSA PRIVATE KEY-----",
        "-----BEGIN EC PRIVATE KEY-----",
        "-----BEGIN DSA PRIVATE KEY-----",
        "-----BEGIN PRIVATE KEY-----",
        "-----BEGIN ENCRYPTED PRIVATE KEY-----",
        "PuTTY-User-Key-File-"
    )

    private val KEY_NAME_PATTERN = Regex("^[A-Za-z0-9._-]+$")

    fun defaultKeyDirectory(context: Context): File = File(context.applicationContext.filesDir, DEFAULT_KEYS_SUBDIR)

    fun ensureDefaultKeyDirectory(context: Context): File = ensureDirectory(defaultKeyDirectory(context))

    internal fun ensureDirectory(keyDir: File): File {
        if (!keyDir.exists()) {
            keyDir.mkdirs()
        }
        keyDir.setReadable(false, false)
        keyDir.setReadable(true, true)
        keyDir.setWritable(false, false)
        keyDir.setWritable(true, true)
        keyDir.setExecutable(false, false)
        keyDir.setExecutable(true, true)
        return keyDir
    }

    internal fun ensureSecurityProviders() {
        try {
            if (Security.getProvider("BC") !is BouncyCastleProvider) {
                Security.removeProvider("BC")
                Security.addProvider(BouncyCastleProvider())
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * Validates and normalizes a key filename inside `~/.ssh`.
     * Rejects empty names, path traversal, reserved OpenSSH files, and `.pub` files.
     */
    fun sanitizeKeyName(rawName: String): String {
        val trimmed = rawName.trim()
        require(trimmed.isNotEmpty()) { "Key name cannot be empty" }
        require(trimmed.length <= MAX_KEY_NAME_LENGTH) { "Key name is too long (max $MAX_KEY_NAME_LENGTH chars)" }
        require(!trimmed.startsWith(".")) { "Key name cannot start with '.'" }
        require(!trimmed.contains('/') && !trimmed.contains('\\')) { "Key name cannot contain path separators" }
        require(!trimmed.contains("..")) { "Key name cannot contain '..'" }
        require(KEY_NAME_PATTERN.matches(trimmed)) {
            "Key name may only contain letters, numbers, '.', '_' and '-'"
        }
        val lower = trimmed.lowercase()
        require(lower !in RESERVED_FILENAMES) { "'$trimmed' is a reserved OpenSSH filename" }
        require(!lower.endsWith(".pub")) { "Use the private key name without '.pub'" }
        require(!lower.startsWith("ssh_host_")) { "Names starting with 'ssh_host_' are reserved for host keys" }
        return trimmed
    }

    /** Suggests a valid, non-colliding key filename inside [keyDir] derived from [rawBaseName]. */
    fun uniqueKeyName(keyDir: File, rawBaseName: String): String {
        val cleaned = rawBaseName
            .trim()
            .removeSuffix(".pub")
            .replace(Regex("[^A-Za-z0-9._-]+"), "_")
            .trimStart('.')
            .take(48)
            .ifBlank { "id_key" }
        val safeBase = runCatching { sanitizeKeyName(cleaned) }.getOrElse { "id_key" }
        if (!File(keyDir, safeBase).exists()) return safeBase
        for (index in 2..999) {
            val candidate = "${safeBase}_$index"
            if (!File(keyDir, candidate).exists()) return candidate
        }
        return "${safeBase}_${System.currentTimeMillis()}"
    }

    /** Lists all recognizable private keys stored in [keyDir], newest first. */
    fun listKeys(keyDir: File): List<StoredSshKey> {
        if (!keyDir.isDirectory) return emptyList()
        val files = keyDir.listFiles() ?: return emptyList()
        return files.asSequence()
            .filter { file -> isCandidatePrivateKeyFile(file) }
            .mapNotNull { file ->
                val raw = runCatching { file.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return@mapNotNull null
                if (!looksLikePrivateKeyText(raw)) return@mapNotNull null
                val pubFile = File(keyDir, "${file.name}.pub")
                val fallbackPub = pubFile.takeIf { it.isFile && it.length() <= MAX_KEY_FILE_BYTES }
                    ?.let { runCatching { it.readText(StandardCharsets.UTF_8).trim() }.getOrNull() }
                    ?.takeIf { it.isNotBlank() }
                val inspection = inspectPrivateKey(raw, fallbackPub)
                StoredSshKey(
                    name = file.name,
                    filePath = file.absolutePath,
                    algorithm = inspection.algorithm,
                    fingerprint = inspection.fingerprint,
                    publicKeyLine = inspection.publicKeyLine,
                    comment = inspection.comment,
                    isEncrypted = inspection.isEncrypted,
                    lastModified = file.lastModified(),
                    sizeBytes = file.length()
                )
            }
            .sortedWith(compareByDescending<StoredSshKey> { it.lastModified }.thenBy { it.name.lowercase() })
            .toList()
    }

    fun listKeys(context: Context): List<StoredSshKey> = listKeys(defaultKeyDirectory(context))

    fun readPrivateKey(keyDir: File, name: String): String {
        val safeName = sanitizeKeyName(name)
        val file = File(keyDir, safeName)
        require(file.isFile) { "Private key not found: $safeName" }
        return normalizeLineEndings(file.readText(StandardCharsets.UTF_8))
    }

    fun readPrivateKey(context: Context, name: String): String = readPrivateKey(defaultKeyDirectory(context), name)

    /**
     * Generates a new SSH key pair, writes OpenSSH PEM to `<keyDir>/<name>` (`0600`) and
     * `<keyDir>/<name>.pub`, and returns its metadata.
     */
    fun generateKey(
        keyDir: File,
        name: String,
        algorithm: SshKeyAlgorithm = SshKeyAlgorithm.ED25519,
        comment: String = DEFAULT_COMMENT,
        overwrite: Boolean = false
    ): StoredSshKey {
        ensureSecurityProviders()
        val safeName = sanitizeKeyName(name)
        ensureDirectory(keyDir)
        val targetFile = File(keyDir, safeName)
        if (targetFile.exists() && !overwrite) {
            throw IllegalArgumentException("Key '$safeName' already exists")
        }

        val cleanComment = comment.trim().replace(Regex("[\\r\\n]+"), " ")
        val random = SecureRandom()
        val keyPair: AsymmetricCipherKeyPair = when (algorithm) {
            SshKeyAlgorithm.ED25519 -> {
                Ed25519KeyPairGenerator().apply {
                    init(Ed25519KeyGenerationParameters(random))
                }.generateKeyPair()
            }
            SshKeyAlgorithm.RSA_3072 -> {
                RSAKeyPairGenerator().apply {
                    init(RSAKeyGenerationParameters(BigInteger.valueOf(0x10001), random, 3072, 80))
                }.generateKeyPair()
            }
            SshKeyAlgorithm.ECDSA_256 -> {
                val spec = ECNamedCurveTable.getParameterSpec("secp256r1")
                val domain = ECDomainParameters(spec.curve, spec.g, spec.n, spec.h)
                ECKeyPairGenerator().apply {
                    init(ECKeyGenerationParameters(domain, random))
                }.generateKeyPair()
            }
        }

        val privateBlob = OpenSSHPrivateKeyUtil.encodePrivateKey(keyPair.private)
        val pemLabel = when {
            isOpenSshV1Blob(privateBlob) -> "OPENSSH PRIVATE KEY"
            algorithm == SshKeyAlgorithm.RSA_3072 -> "RSA PRIVATE KEY"
            algorithm == SshKeyAlgorithm.ECDSA_256 -> "EC PRIVATE KEY"
            else -> "OPENSSH PRIVATE KEY"
        }
        val privatePem = wrapPem(pemLabel, privateBlob)
        val publicBlob = OpenSSHPublicKeyUtil.encodePublicKey(keyPair.public)
        val keyTypeName = when (algorithm) {
            SshKeyAlgorithm.ED25519 -> "ssh-ed25519"
            SshKeyAlgorithm.RSA_3072 -> "ssh-rsa"
            SshKeyAlgorithm.ECDSA_256 -> "ecdsa-sha2-nistp256"
        }
        val publicKeyLine = buildPublicKeyLine(keyTypeName, publicBlob, cleanComment)

        writePrivateKeyFile(targetFile, privatePem)
        writePublicKeyFile(File(keyDir, "$safeName.pub"), publicKeyLine)

        return StoredSshKey(
            name = safeName,
            filePath = targetFile.absolutePath,
            algorithm = algorithm.displayName.uppercase(),
            fingerprint = sha256Fingerprint(publicBlob),
            publicKeyLine = publicKeyLine,
            comment = cleanComment.ifBlank { null },
            isEncrypted = false,
            lastModified = targetFile.lastModified(),
            sizeBytes = targetFile.length()
        )
    }

    fun generateKey(
        context: Context,
        name: String,
        algorithm: SshKeyAlgorithm = SshKeyAlgorithm.ED25519,
        comment: String = DEFAULT_COMMENT,
        overwrite: Boolean = false
    ): StoredSshKey = generateKey(defaultKeyDirectory(context), name, algorithm, comment, overwrite)

    /**
     * Imports, saves, edits, or renames a private key inside [keyDir].
     *
     * When [originalName] is non-null and differs from [name], the key (and its `.pub`) is renamed atomically
     * after the new file is written and verified.
     */
    fun saveKey(
        keyDir: File,
        name: String,
        privateKeyContent: String,
        originalName: String? = null,
        comment: String? = null,
        overwrite: Boolean = false
    ): StoredSshKey {
        ensureSecurityProviders()
        val safeName = sanitizeKeyName(name)
        val safeOriginal = originalName?.takeIf { it.isNotBlank() }?.let(::sanitizeKeyName)
        ensureDirectory(keyDir)

        val normalized = normalizeLineEndings(privateKeyContent)
        val existingPub = safeOriginal
            ?.let { File(keyDir, "$it.pub") }
            ?.takeIf { it.isFile }
            ?.let { runCatching { it.readText(StandardCharsets.UTF_8).trim() }.getOrNull() }
            ?.takeIf { it.isNotBlank() }
        val inspection = inspectPrivateKey(normalized, existingPub)
        if (!inspection.isValidPrivateKey) {
            throw IllegalArgumentException(inspection.errorMessage ?: "Invalid SSH private key format")
        }

        val targetFile = File(keyDir, safeName)
        val isSameFile = safeOriginal != null && safeOriginal == safeName
        if (targetFile.exists() && !overwrite && !isSameFile) {
            throw IllegalArgumentException("Key '$safeName' already exists")
        }

        writePrivateKeyFile(targetFile, normalized)

        val pubFile = File(keyDir, "$safeName.pub")
        val resolvedPublicLine = inspection.publicKeyLine?.let { line ->
            val trimmedComment = comment?.trim()?.replace(Regex("[\\r\\n]+"), " ")
            if (!trimmedComment.isNullOrBlank()) {
                val parts = line.trim().split(Regex("\\s+"), limit = 3)
                if (parts.size >= 2) "${parts[0]} ${parts[1]} $trimmedComment" else line
            } else {
                line
            }
        }
        if (!resolvedPublicLine.isNullOrBlank()) {
            writePublicKeyFile(pubFile, resolvedPublicLine)
        } else if (pubFile.exists()) {
            // Avoid stale .pub pointing to a previous key if the edited key is encrypted and cannot derive a pubkey.
            pubFile.delete()
        }

        if (safeOriginal != null && safeOriginal != safeName) {
            File(keyDir, safeOriginal).delete()
            File(keyDir, "$safeOriginal.pub").delete()
        }

        val finalComment = resolvedPublicLine
            ?.trim()
            ?.split(Regex("\\s+"), limit = 3)
            ?.getOrNull(2)
            ?.takeIf { it.isNotBlank() }
            ?: inspection.comment

        return StoredSshKey(
            name = safeName,
            filePath = targetFile.absolutePath,
            algorithm = inspection.algorithm,
            fingerprint = inspection.fingerprint,
            publicKeyLine = resolvedPublicLine,
            comment = finalComment,
            isEncrypted = inspection.isEncrypted,
            lastModified = targetFile.lastModified(),
            sizeBytes = targetFile.length()
        )
    }

    fun saveKey(
        context: Context,
        name: String,
        privateKeyContent: String,
        originalName: String? = null,
        comment: String? = null,
        overwrite: Boolean = false
    ): StoredSshKey = saveKey(defaultKeyDirectory(context), name, privateKeyContent, originalName, comment, overwrite)

    fun deleteKey(keyDir: File, name: String): Boolean {
        val safeName = sanitizeKeyName(name)
        val file = File(keyDir, safeName)
        val pubFile = File(keyDir, "$safeName.pub")
        val deleted = file.delete()
        if (pubFile.exists()) {
            pubFile.delete()
        }
        return deleted
    }

    fun deleteKey(context: Context, name: String): Boolean = deleteKey(defaultKeyDirectory(context), name)

    /**
     * Finds the name of a stored key in [keyDir] matching [privateKeyContent] (by normalized content or fingerprint).
     */
    fun findMatchingStoredKeyName(keyDir: File, privateKeyContent: String): String? {
        if (privateKeyContent.isBlank() || !keyDir.isDirectory) return null
        val normalizedTarget = normalizeLineEndings(privateKeyContent).trim()
        val targetFingerprint = inspectPrivateKey(normalizedTarget).fingerprint
        val files = keyDir.listFiles() ?: return null
        for (file in files) {
            if (!isCandidatePrivateKeyFile(file)) continue
            val raw = runCatching { normalizeLineEndings(file.readText(StandardCharsets.UTF_8)).trim() }.getOrNull()
                ?: continue
            if (raw == normalizedTarget) return file.name
            if (targetFingerprint != null) {
                val fp = inspectPrivateKey(raw).fingerprint
                if (fp != null && fp == targetFingerprint) return file.name
            }
        }
        return null
    }

    fun findMatchingStoredKeyName(context: Context, privateKeyContent: String): String? =
        findMatchingStoredKeyName(defaultKeyDirectory(context), privateKeyContent)

    /**
     * Validates an SSH private key string with SSHJ (the same engine used for SSH connections)
     * and extracts its algorithm, OpenSSH public key line, and SHA-256 fingerprint.
     */
    fun inspectPrivateKey(rawPem: String, fallbackPublicKey: String? = null): KeyInspection {
        ensureSecurityProviders()
        val normalized = normalizeLineEndings(rawPem).trim()
        if (normalized.isEmpty()) {
            return KeyInspection(
                isValidPrivateKey = false,
                algorithm = "UNKNOWN",
                errorMessage = "Private key content is empty"
            )
        }
        if (!looksLikePrivateKeyText(normalized)) {
            return KeyInspection(
                isValidPrivateKey = false,
                algorithm = "UNKNOWN",
                errorMessage = "Unrecognized SSH private key header (expected OpenSSH / PEM / PuTTY format)"
            )
        }

        val encrypted = isPassphraseProtectedPem(normalized)
        val fallbackPubParts = fallbackPublicKey?.trim()?.takeIf { it.isNotBlank() }?.let(::parsePublicKeyLineParts)

        if (encrypted) {
            return KeyInspection(
                isValidPrivateKey = true,
                algorithm = fallbackPubParts?.algorithm ?: guessAlgorithmFromHeader(normalized),
                fingerprint = fallbackPubParts?.fingerprint,
                publicKeyLine = fallbackPubParts?.line,
                comment = fallbackPubParts?.comment,
                isEncrypted = true
            )
        }

        return try {
            val publicKey: PublicKey = SSHClient().use { client ->
                val provider = client.loadKeys(normalized, null, null)
                provider.public
            }
            val keyType = KeyType.fromKey(publicKey).toString()
            val wireBlob = Buffer.PlainBuffer().putPublicKey(publicKey).compactData
            val comment = fallbackPubParts?.comment
            val publicKeyLine = buildPublicKeyLine(keyType, wireBlob, comment.orEmpty())
            KeyInspection(
                isValidPrivateKey = true,
                algorithm = formatAlgorithmLabel(publicKey, keyType),
                fingerprint = sha256Fingerprint(wireBlob),
                publicKeyLine = publicKeyLine,
                comment = comment,
                isEncrypted = false
            )
        } catch (e: Exception) {
            val message = e.message ?: e.javaClass.simpleName
            val looksEncrypted = message.contains("passphrase", ignoreCase = true) ||
                message.contains("password", ignoreCase = true) ||
                message.contains("encrypted", ignoreCase = true)
            if (looksEncrypted) {
                KeyInspection(
                    isValidPrivateKey = true,
                    algorithm = fallbackPubParts?.algorithm ?: guessAlgorithmFromHeader(normalized),
                    fingerprint = fallbackPubParts?.fingerprint,
                    publicKeyLine = fallbackPubParts?.line,
                    comment = fallbackPubParts?.comment,
                    isEncrypted = true
                )
            } else {
                KeyInspection(
                    isValidPrivateKey = false,
                    algorithm = guessAlgorithmFromHeader(normalized),
                    errorMessage = "Invalid private key: $message"
                )
            }
        }
    }

    internal fun looksLikePrivateKeyText(text: String): Boolean {
        return PRIVATE_KEY_HEADERS.any { header -> text.contains(header) }
    }

    internal fun isPassphraseProtectedPem(normalizedPem: String): Boolean {
        if (normalizedPem.contains("-----BEGIN ENCRYPTED PRIVATE KEY-----")) return true
        if (normalizedPem.contains("Proc-Type: 4,ENCRYPTED")) return true
        if (normalizedPem.contains("DEK-Info:")) return true
        if (normalizedPem.contains("-----BEGIN OPENSSH PRIVATE KEY-----")) {
            val cipher = parseOpenSshCipherName(normalizedPem)
            if (cipher != null && cipher != "none") return true
        }
        if (normalizedPem.startsWith("PuTTY-User-Key-File-")) {
            val encLine = normalizedPem.lineSequence().firstOrNull { it.startsWith("Encryption:") }
            if (encLine != null && !encLine.substringAfter(':').trim().equals("none", ignoreCase = true)) {
                return true
            }
        }
        return false
    }

    private fun parseOpenSshCipherName(pem: String): String? {
        return runCatching {
            val body = pem.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("-----") }
                .joinToString("")
            val bytes = Base64.getDecoder().decode(body)
            val magic = "openssh-key-v1\u0000".toByteArray(StandardCharsets.US_ASCII)
            if (bytes.size < magic.size + 4) return null
            for (i in magic.indices) {
                if (bytes[i] != magic[i]) return null
            }
            val offset = magic.size
            val len = ((bytes[offset].toInt() and 0xFF) shl 24) or
                ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
                (bytes[offset + 3].toInt() and 0xFF)
            if (len <= 0 || offset + 4 + len > bytes.size) return null
            String(bytes, offset + 4, len, StandardCharsets.US_ASCII)
        }.getOrNull()
    }

    private data class ParsedPublicKeyLine(
        val line: String,
        val algorithm: String,
        val fingerprint: String?,
        val comment: String?
    )

    private fun parsePublicKeyLineParts(line: String): ParsedPublicKeyLine? {
        val parts = line.trim().split(Regex("\\s+"), limit = 3)
        if (parts.size < 2) return null
        val type = parts[0]
        val blob = runCatching { Base64.getDecoder().decode(parts[1]) }.getOrNull() ?: return null
        val comment = parts.getOrNull(2)?.takeIf { it.isNotBlank() }
        val algo = when {
            type == "ssh-ed25519" -> "ED25519"
            type == "ssh-rsa" -> "RSA"
            type.startsWith("ecdsa-sha2-") -> "ECDSA"
            type == "ssh-dss" -> "DSA"
            else -> type.uppercase()
        }
        return ParsedPublicKeyLine(
            line = line.trim(),
            algorithm = algo,
            fingerprint = sha256Fingerprint(blob),
            comment = comment
        )
    }

    private fun isCandidatePrivateKeyFile(file: File): Boolean {
        if (!file.isFile) return false
        if (file.length() <= 0L || file.length() > MAX_KEY_FILE_BYTES) return false
        val name = file.name
        if (name.startsWith(".")) return false
        val lower = name.lowercase()
        if (lower in RESERVED_FILENAMES) return false
        if (lower.endsWith(".pub") || lower.endsWith(".tmp") || lower.endsWith(".bak")) return false
        if (lower.startsWith("ssh_host_")) return false
        return true
    }

    private fun writePrivateKeyFile(file: File, normalizedContent: String) {
        val finalText = if (normalizedContent.endsWith("\n")) normalizedContent else "$normalizedContent\n"
        file.writeText(finalText, StandardCharsets.UTF_8)
        file.setReadable(false, false)
        file.setReadable(true, true)
        file.setWritable(false, false)
        file.setWritable(true, true)
        file.setExecutable(false, false)
    }

    private fun writePublicKeyFile(file: File, publicKeyLine: String) {
        file.writeText("${publicKeyLine.trim()}\n", StandardCharsets.UTF_8)
        file.setReadable(true, false)
        file.setWritable(false, false)
        file.setWritable(true, true)
        file.setExecutable(false, false)
    }

    private fun normalizeLineEndings(raw: String): String =
        raw.replace("\r\n", "\n").replace("\r", "\n").trim() + "\n"

    private fun wrapPem(label: String, derBytes: ByteArray): String {
        val b64 = Base64.getEncoder().encodeToString(derBytes)
        val wrapped = b64.chunked(70).joinToString("\n")
        return "-----BEGIN $label-----\n$wrapped\n-----END $label-----\n"
    }

    private fun isOpenSshV1Blob(blob: ByteArray): Boolean {
        val magic = "openssh-key-v1\u0000".toByteArray(StandardCharsets.US_ASCII)
        if (blob.size < magic.size) return false
        for (i in magic.indices) {
            if (blob[i] != magic[i]) return false
        }
        return true
    }

    private fun buildPublicKeyLine(keyType: String, wireBlob: ByteArray, comment: String): String {
        val encoded = Base64.getEncoder().encodeToString(wireBlob)
        return if (comment.isBlank()) "$keyType $encoded" else "$keyType $encoded $comment"
    }

    internal fun sha256Fingerprint(wireBlob: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(wireBlob)
        return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
    }

    private fun formatAlgorithmLabel(publicKey: PublicKey, keyType: String): String {
        return when {
            keyType == "ssh-ed25519" -> "ED25519"
            publicKey is RSAPublicKey -> "RSA ${publicKey.modulus.bitLength()}"
            publicKey is ECPublicKey -> "ECDSA ${publicKey.params.order.bitLength()}"
            publicKey is DSAPublicKey -> "DSA ${publicKey.params.p.bitLength()}"
            keyType.startsWith("ecdsa-sha2-nistp") -> "ECDSA ${keyType.removePrefix("ecdsa-sha2-nistp")}"
            else -> keyType.uppercase()
        }
    }

    private fun guessAlgorithmFromHeader(pem: String): String {
        return when {
            pem.contains("BEGIN RSA PRIVATE KEY") -> "RSA"
            pem.contains("BEGIN EC PRIVATE KEY") -> "ECDSA"
            pem.contains("BEGIN DSA PRIVATE KEY") -> "DSA"
            pem.contains("BEGIN OPENSSH PRIVATE KEY") -> "OPENSSH"
            pem.startsWith("PuTTY-User-Key-File-") -> "PUTTY"
            else -> "PEM"
        }
    }
}
