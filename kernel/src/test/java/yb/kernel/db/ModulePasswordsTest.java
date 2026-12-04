package yb.kernel.db;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModulePasswordsTest {

    private static final String SECRET = "ein-secret-mit-mindestens-32-zeichen";

    @Test
    void sameInputGivesSamePassword() {
        assertEquals(ModulePasswords.of(SECRET, "demo"), ModulePasswords.of(SECRET, "demo"));
    }

    @Test
    void differentModulesGiveDifferentPasswords() {
        assertNotEquals(ModulePasswords.of(SECRET, "testa"), ModulePasswords.of(SECRET, "testb"));
    }

    @Test
    void formatIs64LowercaseHex() {
        String password = ModulePasswords.of(SECRET, "demo");
        assertTrue(password.matches("^[0-9a-f]{64}$"), password);
    }
}
