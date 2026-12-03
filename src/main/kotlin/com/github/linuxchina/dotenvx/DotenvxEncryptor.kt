package com.github.linuxchina.dotenvx

import com.github.linuxchina.dotenvx.commands.GlobalKeyStore
import com.intellij.openapi.project.guessProjectDir
import com.intellij.psi.PsiFile
import io.github.cdimascio.dotenv.Dotenv
import io.github.cdimascio.ecies.Ecies
import org.jetbrains.yaml.YAMLUtil
import org.jetbrains.yaml.psi.YAMLFile
import java.nio.file.Files
import java.nio.file.Paths
import java.util.*

object DotenvxEncryptor {
    private val keysCache = mutableMapOf<String, String>()

    /** Inlay text shown when an encrypted value cannot be decrypted (wrong key or corrupted value). */
    const val UNABLE_TO_DECRYPT = "unable to decrypt"

    fun isSensitiveKey(keyNameLower: String): Boolean {
        if (keyNameLower.startsWith("dotenv.public.key") || keyNameLower.startsWith("dotenv_public_key")) {
            return false
        }
        val keyWords = listOf(
            "password",
            "pwd",
            "passwd",
            "passphrase",
            "jwt",
            "auth",
            "secret",
            "private",
            "jaas",
            "key",
            "token",
            "credential"
        )
        for (keyword in keyWords) {
            if (keyNameLower.contains(keyword)) {
                return true
            }
        }
        return false
    }

    fun cacheKeyPair(publicKey: String, privateKey: String) {
        keysCache[publicKey] = privateKey
    }

    /**
     * Scan a line-based env/properties file content and return the names of keys whose value is
     * sensitive but NOT encrypted.
     *
     * Returns an empty list when the file does not declare a public key (i.e. dotenvx encryption is
     * not enabled for this file), so unrelated files are never flagged. Only `key=value` / `key:value`
     * line formats are handled (.env, .properties); structured formats are out of scope here.
     */
    fun findUnencryptedSensitiveKeys(content: String): List<String> {
        if (!content.contains("DOTENV_PUBLIC_KEY") && !content.contains("dotenv.public.key")) {
            return emptyList()
        }
        val result = mutableListOf<String>()
        for (rawLine in content.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) continue
            val sepIndex = line.indexOfFirst { it == '=' || it == ':' }
            if (sepIndex <= 0) continue
            val key = line.substring(0, sepIndex).removePrefix("export ").trim()
            val value = line.substring(sepIndex + 1).trim().trim('"', '\'')
            if (value.isEmpty() || value.startsWith("encrypted:")) continue
            if (isSensitiveKey(key.lowercase())) {
                result.add(key)
            }
        }
        return result
    }

    fun findPublicKey(file: PsiFile): String? {
        if (file is YAMLFile) {
            val publicKeyElement = YAMLUtil.getQualifiedKeyInFile(file, "dotenv", "public", "key")
            val text = publicKeyElement?.lastChild?.text
            return if (text?.contains(":") == true) {
                text.substringAfter(":").trim()
            } else {
                text
            }
        } else {
            for (rawLine in file.text.lines()) {
                if (rawLine.contains("DOTENV_PUBLIC_KEY") || rawLine.contains("dotenv.public.key")) {
                    // "dotenv.public.key" : "xxxx"
                    val publicKey = rawLine.split('=', ':', '：', limit = 2)
                        .getOrNull(1)
                        ?.trim()
                        ?.trim('"', '\'')
                        ?.takeIf { it.isNotEmpty() }
                        ?: continue
                    val parts = publicKey.split(' ', '-', '<', '>', '#', '/', ',', ';')
                    return parts.first().trim().trim('"', '\'')
                }
            }
        }
        return null
    }

    fun trimPrivateKey(privateKey: String?): String? {
        if (privateKey == null) {
            return null
        }
        return if (privateKey.contains("{")) {
            privateKey.substringBefore('{')
        } else {
            privateKey
        }
    }

    fun getDotenvxPrivateKey(file: PsiFile, publicKeyHex: String?): String? {
        val directory = file.virtualFile?.takeIf { it.isInLocalFileSystem }?.parent?.path
        val project = file.project
        val directories = listOfNotNull(directory, project.basePath, project.guessProjectDir()?.path).distinct()
        return getDotenvxPrivateKey(directories, getProfileName(file.name.lowercase()), publicKeyHex)
    }

    fun getDotenvxPrivateKey(projectDir: String, profileName: String?, publicKeyHex: String?): String? =
        getDotenvxPrivateKey(listOf(projectDir), profileName, publicKeyHex)

    private fun getDotenvxPrivateKey(
        directories: List<String>,
        profileName: String?,
        publicKeyHex: String?
    ): String? {
        // check keys cache
        if (publicKeyHex != null && keysCache.contains(publicKeyHex)) {
            return keysCache[publicKeyHex]
        }
        // load the private key from the global store: .env.keys.json
        if (!publicKeyHex.isNullOrEmpty()) {
            val globalStore: Map<String, Any> = GlobalKeyStore.getGlobalKeyPairs()
            if (globalStore.containsKey(publicKeyHex)) {
                val keyPair = globalStore[publicKeyHex]
                if (keyPair is Map<*, *>) {
                    val privateKey = trimPrivateKey(keyPair["private_key"].toString())!!
                    keysCache[publicKeyHex] = privateKey
                    return privateKey
                }
            }
        }
        // load from environment variables
        var privateKeyEnvName = "DOTENV_PRIVATE_KEY"
        if (!profileName.isNullOrEmpty()) {
            privateKeyEnvName = "DOTENV_PRIVATE_KEY_" + profileName.uppercase(Locale.ROOT)
        }
        var privateKey = System.getenv(privateKeyEnvName)
        // load from .env.keys file
        if (privateKey == null || privateKey.isEmpty()) {
            for (directory in (directories + System.getProperty("user.home")).distinct()) {
                if (!Files.isRegularFile(Paths.get(directory, ".env.keys"))) continue
                val keysEnv = Dotenv.configure().directory(directory).filename(".env.keys").load()
                privateKey = keysEnv.get(privateKeyEnvName)
                if (!privateKey.isNullOrEmpty()) break
            }
        }
        privateKey = trimPrivateKey(privateKey)
        if (!privateKey.isNullOrEmpty() && publicKeyHex != null) {
            keysCache[publicKeyHex] = privateKey
        }
        return privateKey
    }

    fun getProfileName(fileName: String): String? {
        if (fileName.endsWith(".properties") && fileName.contains("-")) {
            return fileName.substringAfterLast("-").substringBefore(".")
        } else if (fileName.startsWith(".env.")) {
            return fileName.substringAfter(".env.")
        } else if (fileName.endsWith(".yaml") && fileName.contains("-")) {
            return fileName.substringAfterLast("-").substringBefore(".yaml")
        } else if (fileName.endsWith(".yml") && fileName.contains("-")) {
            return fileName.substringAfterLast("-").substringBefore(".yml")
        } else if (fileName.endsWith(".toml")) {
            return fileName.substringAfterLast("-").substringBefore(".toml")
        } else if (fileName.endsWith(".xml")) {
            return fileName.substringAfterLast("-").substringBefore(".xml")
        }
        return null
    }

    fun getPublicKeyName(fileName: String): String {
        val profileName: String? = if (fileName.startsWith(".env.")) {
            fileName.substringAfter(".env.")
        } else if (fileName.endsWith(".properties") && fileName.contains("-")) {
            fileName.substringBeforeLast(".properties").substringAfterLast("-")
        } else if (fileName.endsWith(".yaml") && fileName.contains("-")) {
            fileName.substringBeforeLast(".yaml").substringAfterLast("-")
        } else if (fileName.endsWith(".yml") && fileName.contains("-")) {
            fileName.substringBeforeLast(".yml").substringAfterLast("-")
        } else if (fileName.endsWith(".toml") && fileName.contains("-")) {
            fileName.substringBeforeLast(".toml").substringAfterLast("-")
        } else if (fileName.endsWith(".xml") && fileName.contains("-")) {
            fileName.substringBeforeLast(".xml").substringAfterLast("-")
        } else {
            null
        }
        var publicKeyName = if (profileName != null) {
            "DOTENV_PUBLIC_KEY_${profileName.uppercase()}"
        } else {
            "DOTENV_PUBLIC_KEY"
        }
        if (fileName.endsWith(".properties") || fileName.endsWith(".yaml") || fileName.endsWith(".yml")) {
            publicKeyName = publicKeyName.replace('_', '.').lowercase()
        }
        return publicKeyName
    }

    fun encrypt(text: String, publicKey: String): String {
        Ecies.encrypt(publicKey, text).let { encrypted ->
            return "encrypted:${encrypted}"
        }
    }

    fun decrypt(cipherText: String, privateKey: String): String {
        val cleanPrivateKey = if (privateKey.length > 64) {
            privateKey.substring(privateKey.length - 64)
        } else {
            privateKey
        }
        val normalizedCipherText = unquoteEnvValue(cipherText)
        return Ecies.decrypt(cleanPrivateKey, normalizedCipherText.substringAfter("encrypted:"))
    }

    private fun unquoteEnvValue(value: String): String {
        return value.trim()
            .removeSurrounding("\"")
            .removeSurrounding("'")
    }
}
