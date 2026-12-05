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
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/** Prüft die Modulgrenzen an den POMs: ports ohne Abhängigkeiten, kein mod-* sieht ein anderes. */
class ModuleDependencyRulesTest {

    private static final Path ROOT = Path.of(System.getProperty("basedir", ".")).toAbsolutePath().resolve("..").normalize();

    /** Eine Dependency: artifactId und scope (leer = compile). */
    private record Dep(String artifactId, String scope) {}

    private static List<Dep> deps(Path pom) throws Exception {
        var f = DocumentBuilderFactory.newInstance();
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        var doc = f.newDocumentBuilder().parse(pom.toFile());
        var result = new ArrayList<Dep>();
        // alle <dependency>, auch in Profilen, aber nicht in dependencyManagement oder Plugins
        NodeList ds = doc.getElementsByTagName("dependency");
        for (int i = 0; i < ds.getLength(); i++) {
            var d = (Element) ds.item(i);
            if (!insideOf(d, "dependencyManagement") && !insideOf(d, "plugin")) {
                result.add(new Dep(text(d, "artifactId"), text(d, "scope")));
            }
        }
        return result;
    }

    private static boolean insideOf(Node n, String tag) {
        for (Node p = n.getParentNode(); p != null; p = p.getParentNode()) {
            if (p instanceof Element e && e.getTagName().equals(tag)) {
                return true;
            }
        }
        return false;
    }

    private static String text(Element e, String tag) {
        // nur direkte Kinder, nicht z. B. <exclusions><exclusion><artifactId>
        for (Node c = e.getFirstChild(); c != null; c = c.getNextSibling()) {
            if (c instanceof Element k && k.getTagName().equals(tag)) {
                return k.getTextContent().strip();
            }
        }
        return "";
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
