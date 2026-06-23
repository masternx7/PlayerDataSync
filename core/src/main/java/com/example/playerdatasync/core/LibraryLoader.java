package com.example.playerdatasync.core;

import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.logging.Level;

public final class LibraryLoader {

    private LibraryLoader() {
    }

    public static void load(JavaPlugin plugin) {
        File libsDir = resolveLibsDirectory(plugin);
        if (!libsDir.isDirectory()) {
            if (!libsDir.mkdirs()) {
                plugin.getLogger().severe("Could not create libs directory: " + libsDir.getAbsolutePath());
                return;
            }
            plugin.getLogger().warning("Created empty libs directory at " + libsDir.getAbsolutePath());
            plugin.getLogger().warning("Copy the library JARs from the build output (target/libs/) into this folder.");
        }

        File[] jars = libsDir.listFiles((dir, name) -> name.endsWith(".jar") && !name.startsWith("PlayerDataSync"));
        if (jars == null || jars.length == 0) {
            plugin.getLogger().severe("No library JARs found in " + libsDir.getAbsolutePath());
            plugin.getLogger().severe("Deploy the libs/ folder from the dist ZIP alongside the plugin JAR.");
            return;
        }

        ClassLoader classLoader = plugin.getClass().getClassLoader();
        int loaded = 0;

        for (File jar : jars) {
            if (!jar.isFile()) {
                continue;
            }
            try {
                addToClasspath(classLoader, jar.toURI().toURL());
                loaded++;
                plugin.getLogger().info("Loaded library: " + jar.getName());
            } catch (Exception e) {
                plugin.getLogger().log(Level.SEVERE,
                        "Failed to load library " + jar.getName() + ": " + e.getMessage(), e);
            }
        }

        plugin.getLogger().info("Loaded " + loaded + " librar" + (loaded == 1 ? "y" : "ies")
                + " from " + libsDir.getAbsolutePath());
    }

    private static void addToClasspath(ClassLoader classLoader, URL url) throws ReflectiveOperationException {
        if (classLoader instanceof URLClassLoader urlClassLoader) {
            Method addUrl = URLClassLoader.class.getDeclaredMethod("addURL", URL.class);
            addUrl.setAccessible(true);
            addUrl.invoke(urlClassLoader, url);
            return;
        }

        Class<?> type = classLoader.getClass();
        while (type != null && type != Object.class) {
            try {
                Method addUrl = type.getDeclaredMethod("addURL", URL.class);
                addUrl.setAccessible(true);
                addUrl.invoke(classLoader, url);
                return;
            } catch (NoSuchMethodException ignored) {
                type = type.getSuperclass();
            }
        }

        throw new IllegalStateException("Unable to add " + url + " to classloader "
                + classLoader.getClass().getName());
    }

    private static File resolveLibsDirectory(JavaPlugin plugin) {
        File dataLibs = new File(plugin.getDataFolder(), "libs");
        if (containsLibraries(dataLibs)) {
            return dataLibs;
        }

        try {
            File jarFile = new File(plugin.getClass().getProtectionDomain().getCodeSource().getLocation().toURI());
            File jarLibs = new File(jarFile.getParentFile(), "libs");
            if (jarLibs.isDirectory()) {
                return jarLibs;
            }
        } catch (Exception ignored) {
            // Fall back to data folder libs
        }

        return dataLibs;
    }

    private static boolean containsLibraries(File directory) {
        if (!directory.isDirectory()) {
            return false;
        }
        File[] jars = directory.listFiles((dir, name) -> name.endsWith(".jar"));
        return jars != null && jars.length > 0;
    }
}
