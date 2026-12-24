package ru.magicmc.core;

import java.util.Locale;
import java.util.regex.Pattern;

/** Validates public Telegram and VK handles without storing arbitrary text. */
public final class ContactValidator {
    private static final Pattern HANDLE = Pattern.compile("[A-Za-z0-9_.]{3,32}");
    private static final Pattern TELEGRAM = Pattern.compile("[A-Za-z0-9_]{5,32}");
    private static final Pattern VK_ID = Pattern.compile("id[0-9]{1,20}");

    private ContactValidator() {}

    public static String normalize(String input) {
        if (input == null) return null;
        String value = input.trim();
        if (value.length() > 128 || value.contains(" ") || value.contains("\\") || value.contains("?")) return null;
        String lower = value.toLowerCase(Locale.ROOT);
        if (lower.startsWith("https://")) value = value.substring(8);
        else if (lower.startsWith("http://")) value = value.substring(7);
        lower = value.toLowerCase(Locale.ROOT);
        if (lower.startsWith("t.me/")) value = value.substring(5);
        else if (lower.startsWith("telegram.me/")) value = value.substring(12);
        else if (lower.startsWith("vk.com/")) value = "vk:" + value.substring(7);
        else if (lower.startsWith("vkontakte.ru/")) value = "vk:" + value.substring(13);
        value = value.replaceAll("/$", "");
        if (value.startsWith("@")) value = value.substring(1);
        if (value.startsWith("vk:")) {
            String handle = value.substring(3);
            return HANDLE.matcher(handle).matches() || VK_ID.matcher(handle).matches() ? "vk.com/" + handle : null;
        }
        if (TELEGRAM.matcher(value).matches()) return "@" + value;
        return null;
    }
}
