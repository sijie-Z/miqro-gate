package com.miqroera.miqrokey.domain.usage;

import java.util.Arrays;
import java.util.HexFormat;

/**
 * Four irreversible 8-byte truncated SHA-256 structural fingerprints derived in
 * gateway memory for zero-content prompt-cache bust diagnosis (ADR-0031 D3,
 * {@code docs/security.md} §7.1).
 *
 * <p>
 * Total persisted size is 32 bytes per profiled request; zero prompt, code,
 * tool body, or response plaintext is ever retained or derivable.
 * </p>
 */
public record CacheBustFingerprints(byte[] toolsHash, byte[] systemHash, byte[] prefixHash, byte[] paramsHash) {

    public static final int HASH_BYTES = 8;

    public CacheBustFingerprints {
        toolsHash = cloneAndCheck("toolsHash", toolsHash);
        systemHash = cloneAndCheck("systemHash", systemHash);
        prefixHash = cloneAndCheck("prefixHash", prefixHash);
        paramsHash = cloneAndCheck("paramsHash", paramsHash);
    }

    @Override
    public byte[] toolsHash() {
        return toolsHash != null ? toolsHash.clone() : null;
    }

    @Override
    public byte[] systemHash() {
        return systemHash != null ? systemHash.clone() : null;
    }

    @Override
    public byte[] prefixHash() {
        return prefixHash != null ? prefixHash.clone() : null;
    }

    @Override
    public byte[] paramsHash() {
        return paramsHash != null ? paramsHash.clone() : null;
    }

    public static String toHex(byte[] hash) {
        return hash == null ? null : HexFormat.of().formatHex(hash);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o)
            return true;
        if (!(o instanceof CacheBustFingerprints that))
            return false;
        return Arrays.equals(toolsHash, that.toolsHash) && Arrays.equals(systemHash, that.systemHash)
                && Arrays.equals(prefixHash, that.prefixHash) && Arrays.equals(paramsHash, that.paramsHash);
    }

    @Override
    public int hashCode() {
        int result = Arrays.hashCode(toolsHash);
        result = 31 * result + Arrays.hashCode(systemHash);
        result = 31 * result + Arrays.hashCode(prefixHash);
        result = 31 * result + Arrays.hashCode(paramsHash);
        return result;
    }

    @Override
    public String toString() {
        return "CacheBustFingerprints[tools=" + toHex(toolsHash) + ", system=" + toHex(systemHash) + ", prefix="
                + toHex(prefixHash) + ", params=" + toHex(paramsHash) + "]";
    }

    private static byte[] cloneAndCheck(String name, byte[] value) {
        if (value == null) {
            return null;
        }
        if (value.length != HASH_BYTES) {
            throw new IllegalArgumentException(name + " must be exactly " + HASH_BYTES + " bytes, got " + value.length);
        }
        return value.clone();
    }
}
