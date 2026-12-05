package yb.kernel.arch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/** Prüft die Modulgrenzen an den POMs: ports ohne Abhängigkeiten, kein mod-* sieht ein anderes. */
class ModuleDependencyRulesTest {

    private static final Path ROOT = Path.of("..").toAbsolutePath().normalize();

    /** Eine Dependency: artifactId und scope (leer = compile). */
    private record Dep(String artifactId, String scope) {}

    private static List<Dep> deps(Path pom) throws Exception {
        var f = DocumentBuilderFactory.newInstance();
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        var doc = f.newDocumentBuilder().parse(pom.toFile());
        var result = new ArrayList<Dep>();
        // nur <project><dependencies>, nicht dependencyManagement oder Plugins
        NodeList kids = doc.getDocumentElement().getChildNodes();
        for (int i = 0; i < kids.getLength(); i++) {
            if (kids.item(i) instanceof Element e && e.getTagName().equals("dependencies")) {
                NodeList ds = e.getElementsByTagName("dependency");
                for (int j = 0; j < ds.getLength(); j++) {
                    var d = (Element) ds.item(j);
                    result.add(new Dep(text(d, "artifactId"), text(d, "scope")));
                }
            }
        }
        return result;
    }

    private static String text(Element e, String tag) {
        NodeList n = e.getElementsByTagName(tag);
        return n.getLength() == 0 ? "" : n.item(0).getTextContent().strip();
    }

    @Test
    void portsHatKeineAbhaengigkeitenAusserTest() throws Exception {
        Path pom = ROOT.resolve("ports/pom.xml");
        assertTrue(Files.isRegularFile(pom), "ports/pom.xml fehlt: " + pom);
        for (Dep d : deps(pom)) {
            assertEquals("test", d.scope(), "ports darf nur test-Dependencies haben: " + d.artifactId());
        }
    }

    @Test
    void kernelKenntPortsNicht() throws Exception {
        for (Dep d : deps(ROOT.resolve("kernel/pom.xml"))) {
            assertFalse(d.artifactId().equals("ports"), "kernel darf nicht von ports abhängen");
        }
    }

    @Test
    void keinModulSiehtEinAnderesModul() throws Exception {
        List<Path> poms;
        try (Stream<Path> s = Files.list(ROOT)) {
            poms = s.filter(p -> p.getFileName().toString().startsWith("mod-"))
                    .map(p -> p.resolve("pom.xml"))
                    .filter(Files::isRegularFile)
                    .toList();
        }
        assertFalse(poms.isEmpty(), "keine mod-*/pom.xml gefunden");
        for (Path pom : poms) {
            for (Dep d : deps(pom)) {
                assertFalse(d.artifactId().startsWith("mod-"),
                        pom.getParent().getFileName() + " hängt an " + d.artifactId());
            }
        }
    }
}
