package com.example.playerdatasync.core;

import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;

final class PluginInjector {

    private PluginInjector() {
    }

    static void inject(JavaPlugin target, JavaPlugin source) {
        Class<?> type = source.getClass();
        while (type != null && type != Object.class) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                field.setAccessible(true);
                try {
                    field.set(target, field.get(source));
                } catch (IllegalAccessException e) {
                    throw new IllegalStateException("Failed to inject field " + field.getName(), e);
                }
            }
            type = type.getSuperclass();
        }
    }
}
