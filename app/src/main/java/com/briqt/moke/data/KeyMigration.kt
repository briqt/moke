package com.briqt.moke.data

import java.util.UUID

/**
 * Deterministic UUIDv3 derived from `(normalizeKeyPem(privateKeyPem), passphrase)` so interrupted
 * two-store migrations and v1 `.mokesync` backup extractions converge on the exact same [KeyEntry.id].
 */
fun deterministicKeyId(privateKeyPem: String, passphrase: String): String =
    UUID.nameUUIDFromBytes(
        ("moke-key-v1:" + normalizeKeyPem(privateKeyPem) + "\u0000" + passphrase).toByteArray(Charsets.UTF_8)
    ).toString()

fun uniqueKeyName(baseName: String, existing: Iterable<KeyEntry>, ignoreId: String = ""): String {
    val taken = existing.mapNotNull { entry ->
        if (entry.id == ignoreId) null else entry.name.trim()
    }
    return uniqueKeyNameFromNames(baseName, taken)
}

internal fun uniqueKeyNameFromNames(baseName: String, existingNames: Collection<String>): String {
    val base = baseName.trim().ifEmpty { "SSH" }
    if (existingNames.none { it.equals(base, ignoreCase = true) }) return base
    var n = 2
    while (existingNames.any { it.equals("$base ($n)", ignoreCase = true) }) n++
    return "$base ($n)"
}
