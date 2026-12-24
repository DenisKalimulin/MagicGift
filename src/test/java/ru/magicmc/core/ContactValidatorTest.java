package ru.magicmc.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ContactValidatorTest {
    @Test
    void acceptsTelegramAndVkAndNormalizesLinks() {
        assertEquals("@magic_mc", ContactValidator.normalize("https://t.me/magic_mc/"));
        assertEquals("vk.com/magic.mc", ContactValidator.normalize("vk.com/magic.mc"));
        assertEquals("vk.com/id12345", ContactValidator.normalize("https://vk.com/id12345"));
    }

    @Test
    void rejectsFreeTextAndUnsafeContactStrings() {
        assertNull(ContactValidator.normalize("напишите мне вечером"));
        assertNull(ContactValidator.normalize("@bad handle"));
        assertNull(ContactValidator.normalize("vk.com/name?token=secret"));
        assertNull(ContactValidator.normalize("https://evil.example/name"));
    }
}
