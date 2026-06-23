package com.example.playerdatasync.utils;

import org.bukkit.Bukkit;

/**
 * Version compatibility utility — targets Minecraft 1.21.x (Java 21).
 * All feature flags that previously varied by version now always return true.
 */
public class VersionCompatibility {
    private static final String serverVersion;
    private static final int minorVersion;
    private static final int patchVersion;

    static {
        String ver = "1.21.0";
        int minor = 21;
        int patch = 0;
        try {
            ver = Bukkit.getServer().getBukkitVersion();
            String[] parts = ver.split("-")[0].split("\\.");
            minor = parts.length > 1 ? Integer.parseInt(parts[1]) : 21;
            patch = parts.length > 2 ? Integer.parseInt(parts[2]) : 0;
        } catch (Exception ignored) {
        }
        serverVersion = ver;
        minorVersion = minor;
        patchVersion = patch;
    }

    public static String getServerVersion() {
        return serverVersion;
    }

    public static String getVersionString() {
        return "1." + minorVersion + "." + patchVersion;
    }

    /** Always true — 1.21 supports offhand. */
    public static boolean isOffhandSupported() {
        return true;
    }

    /** Always true — 1.21 supports attributes. */
    public static boolean isAttributesSupported() {
        return true;
    }

    /** Always true — 1.21 supports advancements. */
    public static boolean isAdvancementsSupported() {
        return true;
    }

    /** Always true — 1.21 supports NamespacedKey. */
    public static boolean isNamespacedKeySupported() {
        return true;
    }

    /** Returns true when running on any 1.21.x build. */
    public static boolean isVersion1_21_Plus() {
        return minorVersion >= 21;
    }

    /**
     * Check if the server version is at least the specified version.
     * Assumes major version is always 1.
     */
    public static boolean isAtLeast(int major, int minor, int patch) {
        if (minor > minorVersion) return false;
        if (minor < minorVersion) return true;
        return patchVersion >= patch;
    }
}
