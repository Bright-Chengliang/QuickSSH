package com.quickssh.app.service

import net.schmizz.sshj.SSHClient
import org.apache.sshd.common.config.keys.AuthorizedKeyEntry
import org.apache.sshd.common.config.keys.PublicKeyEntryResolver
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SshKeyStoreTest {
    private lateinit var keyDir: File

    @Before
    fun setUp() {
        keyDir = Files.createTempDirectory("quickssh-keystore-test-").toFile()
    }

    @After
    fun tearDown() {
        keyDir.deleteRecursively()
    }

    @Test
    fun generateEd25519KeyIsReadableBySshjAndOpenSsh() {
        verifyGeneratedAlgorithm(SshKeyAlgorithm.ED25519, "id_ed25519", "ssh-ed25519", "ED25519")
    }

    @Test
    fun generateRsa3072KeyIsReadableBySshjAndOpenSsh() {
        verifyGeneratedAlgorithm(SshKeyAlgorithm.RSA_3072, "id_rsa_test", "ssh-rsa", "RSA 3072")
    }

    @Test
    fun generateEcdsa256KeyIsReadableBySshjAndOpenSsh() {
        verifyGeneratedAlgorithm(SshKeyAlgorithm.ECDSA_256, "id_ecdsa_test", "ecdsa-sha2-nistp256", "ECDSA")
    }

    private fun verifyGeneratedAlgorithm(
        algorithm: SshKeyAlgorithm,
        name: String,
        expectedPubPrefix: String,
        expectedAlgoPrefix: String
    ) {
        val created = SshKeyStore.generateKey(
            keyDir = keyDir,
            name = name,
            algorithm = algorithm,
            comment = "tester@quickssh"
        )
        assertEquals(name, created.name)
        assertFalse(created.isEncrypted)
        assertNotNull(created.fingerprint)
        assertTrue("Fingerprint should start with SHA256:", created.fingerprint!!.startsWith("SHA256:"))
        assertNotNull(created.publicKeyLine)
        assertTrue(
            "Public key should start with $expectedPubPrefix, got: ${created.publicKeyLine}",
            created.publicKeyLine!!.startsWith("$expectedPubPrefix ")
        )
        assertTrue(created.publicKeyLine!!.endsWith(" tester@quickssh"))

        val pem = SshKeyStore.readPrivateKey(keyDir, name)
        val pubFile = File(keyDir, "$name.pub")
        assertTrue("Companion .pub file must exist", pubFile.isFile)
        assertEquals(created.publicKeyLine, pubFile.readText().trim())

        // Verify SSHJ (actual client auth engine) can load the generated private key cleanly.
        val sshjPublicKey = SSHClient().use { client ->
            client.loadKeys(pem, null, null).public
        }
        assertNotNull(sshjPublicKey)

        // Verify Apache SSHD (authorized_keys parser) accepts the generated public key line.
        val parsedPub = AuthorizedKeyEntry.parseAuthorizedKeyEntry(created.publicKeyLine!!)
            .resolvePublicKey(null, emptyMap(), PublicKeyEntryResolver.FAILING)
        assertNotNull(parsedPub)

        // Verify re-inspection matches fingerprint & algorithm.
        val inspected = SshKeyStore.inspectPrivateKey(pem)
        assertTrue("Inspection should pass: ${inspected.errorMessage}", inspected.isValidPrivateKey)
        assertEquals(created.fingerprint, inspected.fingerprint)
        assertTrue(
            "Algorithm '${inspected.algorithm}' should start with '$expectedAlgoPrefix'",
            inspected.algorithm.startsWith(expectedAlgoPrefix)
        )
    }

    @Test
    fun listKeysSkipsReservedAndNonKeyFiles() {
        SshKeyStore.generateKey(keyDir, "aws_syd", SshKeyAlgorithm.ED25519)
        File(keyDir, "authorized_keys").writeText("ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIMock test\n")
        File(keyDir, "known_hosts").writeText("54.252.149.123 ssh-ed25519 AAAA...\n")
        File(keyDir, "config").writeText("Host aws-syd\n  HostName 54.252.149.123\n")
        File(keyDir, "ssh_host_ec_key").writeText("-----BEGIN OPENSSH PRIVATE KEY-----\nabc\n-----END OPENSSH PRIVATE KEY-----\n")
        File(keyDir, "notes.txt").writeText("not a key at all\n")
        File(keyDir, ".hidden_key").writeText("-----BEGIN OPENSSH PRIVATE KEY-----\nabc\n-----END OPENSSH PRIVATE KEY-----\n")

        val list = SshKeyStore.listKeys(keyDir)
        assertEquals(1, list.size)
        assertEquals("aws_syd", list.first().name)
    }

    @Test
    fun importEditRenameAndDeleteKeyLifecycle() {
        val tempSource = Files.createTempDirectory("quickssh-import-src-").toFile()
        try {
            val src1 = SshKeyStore.generateKey(tempSource, "source_one", SshKeyAlgorithm.ED25519)
            val src1Pem = SshKeyStore.readPrivateKey(tempSource, "source_one")
            val src2 = SshKeyStore.generateKey(tempSource, "source_two", SshKeyAlgorithm.ED25519)
            val src2Pem = SshKeyStore.readPrivateKey(tempSource, "source_two")

            // Import with CRLF endings
            val imported = SshKeyStore.saveKey(
                keyDir = keyDir,
                name = "phone_key",
                privateKeyContent = src1Pem.replace("\n", "\r\n")
            )
            assertEquals("phone_key", imported.name)
            assertEquals(src1.fingerprint, imported.fingerprint)
            assertTrue(File(keyDir, "phone_key").isFile)
            assertTrue(File(keyDir, "phone_key.pub").isFile)

            // Match pasted key back to stored key name
            assertEquals("phone_key", SshKeyStore.findMatchingStoredKeyName(keyDir, src1Pem.replace("\n", "\r\n")))

            // Edit content + rename in one step
            val renamed = SshKeyStore.saveKey(
                keyDir = keyDir,
                name = "aws_syd_key",
                privateKeyContent = src2Pem,
                originalName = "phone_key"
            )
            assertEquals("aws_syd_key", renamed.name)
            assertEquals(src2.fingerprint, renamed.fingerprint)
            assertNotEquals(src1.fingerprint, renamed.fingerprint)
            assertFalse(File(keyDir, "phone_key").exists())
            assertFalse(File(keyDir, "phone_key.pub").exists())
            assertTrue(File(keyDir, "aws_syd_key").isFile)
            assertTrue(File(keyDir, "aws_syd_key.pub").isFile)

            // Delete removes private + companion .pub
            assertTrue(SshKeyStore.deleteKey(keyDir, "aws_syd_key"))
            assertFalse(File(keyDir, "aws_syd_key").exists())
            assertFalse(File(keyDir, "aws_syd_key.pub").exists())
            assertTrue(SshKeyStore.listKeys(keyDir).isEmpty())
        } finally {
            tempSource.deleteRecursively()
        }
    }

    @Test
    fun sanitizeKeyNameRejectsUnsafeAndReservedNames() {
        val invalid = listOf(
            "",
            "   ",
            ".hidden",
            "../escape",
            "sub/dir",
            "sub\\dir",
            "authorized_keys",
            "known_hosts",
            "config",
            "id_ed25519.pub",
            "ssh_host_ed25519",
            "bad space"
        )
        for (bad in invalid) {
            val failed = runCatching { SshKeyStore.sanitizeKeyName(bad) }.isFailure
            assertTrue("Expected '$bad' to be rejected", failed)
        }
        assertEquals("aws-syd_2026.key", SshKeyStore.sanitizeKeyName("  aws-syd_2026.key "))
    }

    @Test
    fun uniqueKeyNameAvoidsCollisions() {
        assertEquals("id_ed25519", SshKeyStore.uniqueKeyName(keyDir, "id_ed25519"))
        SshKeyStore.generateKey(keyDir, "id_ed25519", SshKeyAlgorithm.ED25519)
        assertEquals("id_ed25519_2", SshKeyStore.uniqueKeyName(keyDir, "id_ed25519"))
        SshKeyStore.generateKey(keyDir, "id_ed25519_2", SshKeyAlgorithm.ED25519)
        assertEquals("id_ed25519_3", SshKeyStore.uniqueKeyName(keyDir, "id_ed25519"))
    }

    @Test
    fun inspectPrivateKeyDetectsEncryptedAndInvalidKeys() {
        val invalid = SshKeyStore.inspectPrivateKey("hello world")
        assertFalse(invalid.isValidPrivateKey)
        assertNull(invalid.fingerprint)

        val encryptedPkcs8 = """
            -----BEGIN ENCRYPTED PRIVATE KEY-----
            MIIFDjBABgkqhkiG9w0BBQ0wMzAbBgkqhkiG9w0BBQwwDgQITestSaltMock1234
            -----END ENCRYPTED PRIVATE KEY-----
        """.trimIndent()
        val encryptedResult = SshKeyStore.inspectPrivateKey(encryptedPkcs8)
        assertTrue(encryptedResult.isValidPrivateKey)
        assertTrue(encryptedResult.isEncrypted)

        val legacyEncryptedRsa = """
            -----BEGIN RSA PRIVATE KEY-----
            Proc-Type: 4,ENCRYPTED
            DEK-Info: AES-128-CBC,0123456789ABCDEF0123456789ABCDEF

            ZmFrZWRhdGE=
            -----END RSA PRIVATE KEY-----
        """.trimIndent()
        val legacyResult = SshKeyStore.inspectPrivateKey(legacyEncryptedRsa)
        assertTrue(legacyResult.isValidPrivateKey)
        assertTrue(legacyResult.isEncrypted)
        assertEquals("RSA", legacyResult.algorithm)
    }
}
