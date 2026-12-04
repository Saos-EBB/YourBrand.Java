package yb.kernel.module;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/** Registry der Ports: Interfaces, über die Module miteinander reden. Ein Anbieter pro Port. */
public final class Ports {

    private record Entry(String provider, Object impl) {
    }

    private final Map<Class<?>, Entry> entries = new HashMap<>();

    public <P> void provide(String provider, Class<P> port, P impl) {
        Entry existing = entries.putIfAbsent(port, new Entry(provider, impl));
        if (existing != null) {
            throw new ModuleException("Port " + port.getName() + " wird schon von '" + existing.provider()
                    + "' angeboten, '" + provider + "' bietet ihn ein zweites Mal an");
        }
    }

    public <P> P port(String requester, Class<P> port) {
        return optionalPort(port).orElseThrow(() -> new ModuleException(
                "Modul '" + requester + "' braucht Port " + port.getName() + ", den bietet kein aktives Modul an"));
    }

    public <P> Optional<P> optionalPort(Class<P> port) {
        return Optional.ofNullable(entries.get(port)).map(e -> port.cast(e.impl()));
    }
}
