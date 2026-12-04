package yb.kernel.module;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PortsTest {

    interface Greeter {
        String greet();
    }

    private final Ports ports = new Ports();

    @Test
    void provideThenPortReturnsImpl() {
        Greeter impl = () -> "hallo";
        ports.provide("demo", Greeter.class, impl);

        assertSame(impl, ports.port("shop", Greeter.class));
    }

    @Test
    void secondProvideFailsAndNamesBothModules() {
        ports.provide("demo", Greeter.class, () -> "a");

        ModuleException e = assertThrows(ModuleException.class,
                () -> ports.provide("other", Greeter.class, () -> "b"));
        assertEquals("Port " + Greeter.class.getName()
                + " wird schon von 'demo' angeboten, 'other' bietet ihn ein zweites Mal an", e.getMessage());
    }

    @Test
    void missingPortFails() {
        ModuleException e = assertThrows(ModuleException.class, () -> ports.port("shop", Greeter.class));
        assertEquals("Modul 'shop' braucht Port " + Greeter.class.getName()
                + ", den bietet kein aktives Modul an", e.getMessage());
    }

    @Test
    void optionalPortWithoutProviderIsEmpty() {
        assertEquals(Optional.empty(), ports.optionalPort(Greeter.class));
    }
}
