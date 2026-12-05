package yb.kernel.module;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModuleLoaderTest {

    record M(String name, Set<String> requires, Set<String> uses) implements Module {
        M(String name) {
            this(name, Set.of(), Set.of());
        }

        @Override
        public void start(ModuleContext ctx) {
        }
    }

    private static List<String> order(List<String> active, Module... found) {
        return ModuleLoader.resolve(active, List.of(found)).stream().map(Module::name).toList();
    }

    private static void assertFails(String expectedInMessage, List<String> active, Module... found) {
        ModuleException e = assertThrows(ModuleException.class, () -> ModuleLoader.resolve(active, List.of(found)));
        assertTrue(e.getMessage().contains(expectedInMessage),
                () -> "Meldung '" + e.getMessage() + "' enthält nicht '" + expectedInMessage + "'");
    }

    @Test
    void ordersByRequires() {
        assertEquals(List.of("auth", "shop"), order(List.of("shop", "auth"),
                new M("shop", Set.of("auth"), Set.of()), new M("auth")));
    }

    @Test
    void ordersByUses() {
        assertEquals(List.of("mail", "audit"), order(List.of("audit", "mail"),
                new M("audit", Set.of(), Set.of("mail")), new M("mail")));
    }

    @Test
    void inactiveUsesIsFine() {
        assertEquals(List.of("audit"), order(List.of("audit"),
                new M("audit", Set.of(), Set.of("mail")), new M("mail")));
    }

    @Test
    void inactiveRequiresFails() {
        assertFails("shop braucht auth, auth ist nicht aktiv", List.of("shop"),
                new M("shop", Set.of("auth"), Set.of()), new M("auth"));
    }

    @Test
    void unknownNameInUsesFails() {
        assertFails("audit nennt mial in uses, mial existiert nicht", List.of("audit"),
                new M("audit", Set.of(), Set.of("mial")), new M("mail"));
    }

    @Test
    void unknownNameInRequiresFails() {
        assertFails("shop nennt auht in requires, auht existiert nicht", List.of("shop"),
                new M("shop", Set.of("auht"), Set.of()), new M("auth"));
    }

    @Test
    void activeButNotFoundFails() {
        assertFails("Modul shop steht in tenant.json, ist aber nicht im JAR", List.of("shop"), new M("auth"));
    }

    @Test
    void foundButInactiveIsNotStarted() {
        assertEquals(List.of("auth"), order(List.of("auth"), new M("auth"), new M("shop")));
    }

    @Test
    void cycleFailsAndNamesModules() {
        ModuleException e = assertThrows(ModuleException.class, () -> ModuleLoader.resolve(
                List.of("aa", "bb", "cc"),
                List.of(new M("aa", Set.of("bb"), Set.of()),
                        new M("bb", Set.of(), Set.of("aa")),
                        new M("cc", Set.of("aa"), Set.of()))));
        assertEquals("Zyklus in den Modul-Abhängigkeiten: aa, bb", e.getMessage());
    }

    @Test
    void duplicateNameFails() {
        assertFails("Modulname 'shop' ist doppelt", List.of("shop"), new M("shop"), new M("shop"));
    }

    @Test
    void invalidNameFails() {
        assertFails("Modulname 'Shop-1'", List.of(), new M("Shop-1"));
    }

    @Test
    void kernelNameIsReserved() {
        assertFails("Modulname 'kernel' ist reserviert", List.of(), new M("kernel"));
        assertFails("Modulname 'user' ist reserviert", List.of(), new M("user"));
        assertFails("Modulname 'storage' ist reserviert", List.of(), new M("storage"));
        assertFails("Modulname 'http' ist reserviert", List.of(), new M("http"));
        assertFails("Modulname 'ws' ist reserviert", List.of(), new M("ws"));
    }

    @Test
    void tieIsBrokenAlphabetically() {
        assertEquals(List.of("auth", "mail", "shop", "zeta"), order(List.of("zeta", "shop", "mail", "auth"),
                new M("zeta"), new M("shop", Set.of("auth"), Set.of()), new M("mail"), new M("auth")));
    }
}
