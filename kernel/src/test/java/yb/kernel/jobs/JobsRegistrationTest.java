package yb.kernel.jobs;

import org.junit.jupiter.api.Test;
import yb.kernel.module.ModuleException;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Registrierungsregeln ohne DB. */
class JobsRegistrationTest {

    record Data(String x) {
    }

    private static OneTimeJob<Data> oneTime(String name) {
        return new OneTimeJob<>(name, Data.class, (d, c) -> { });
    }

    private static RecurringJob recurring(String name) {
        return RecurringJob.every(name, Duration.ofMinutes(1), c -> { });
    }

    private static void assertFails(Runnable r, String expected) {
        ModuleException e = assertThrows(ModuleException.class, r::run);
        assertTrue(e.getMessage().contains(expected), e.getMessage());
    }

    @Test
    void ownPrefixIsAccepted() {
        Jobs jobs = new Jobs();
        assertDoesNotThrow(() -> jobs.register("shop", oneTime("shop.send_mail")));
        assertDoesNotThrow(() -> jobs.register("shop", recurring("shop.cleanup")));
    }

    @Test
    void foreignPrefixIsAStartError() {
        assertFails(() -> new Jobs().register("shop", oneTime("mail.send")), "fremdes Präfix");
        assertFails(() -> new Jobs().register("shop", recurring("shopx.tick")), "fremdes Präfix");
    }

    @Test
    void nameMustMatchPattern() {
        for (String bad : new String[]{"shop", "shop.", "shop.x", "Shop.tick", "shop.Tick", "shop.a-b", "shop.tick.more",
                "shop." + "a".repeat(42)}) {
            assertFails(() -> new Jobs().register("shop", oneTime(bad)), "muss auf");
        }
    }

    @Test
    void duplicateNameIsRejectedAcrossKinds() {
        Jobs jobs = new Jobs();
        jobs.register("shop", oneTime("shop.tick"));
        assertFails(() -> jobs.register("shop", recurring("shop.tick")), "doppelt");
        assertFails(() -> jobs.register("shop", oneTime("shop.tick")), "doppelt");
    }

    @Test
    void eventNameIsReserved() {
        assertFails(() -> new Jobs().register("shop", oneTime("shop.event")), "für Events reserviert");
        assertFails(() -> new Jobs().register("shop", recurring("shop.event")), "für Events reserviert");
    }

    @Test
    void registrationAfterStopIsRejected() {
        Jobs jobs = new Jobs();
        jobs.stop();
        assertFails(() -> jobs.register("shop", oneTime("shop.late")), "nach dem Start");
    }
}
