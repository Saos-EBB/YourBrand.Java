package yb.kernel.web;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NavLinkTest {

    @Test
    void iconAndPlacementFollowThePath() {
        assertEquals("compass", new Page.NavLink("x", "/discover").icon());
        assertEquals("dot", new Page.NavLink("x", "/w/user").icon());
        assertTrue(new Page.NavLink("x", "/chat", "3").tab());
        assertFalse(new Page.NavLink("x", "/w/user").tab());
        assertTrue(new Page.NavLink("x", "/logout").bottom());
        assertFalse(new Page.NavLink("x", "/chat").bottom());
    }

    @Test
    void authLayoutOnlyForGuestsOnAuthPaths() {
        var texts = yb.kernel.texts.Texts.load(java.util.Map.of(), new yb.kernel.config.TenantConfig.Texts("de", java.util.List.of("de")), null);
        var guest = java.util.List.of(new Page.NavLink("Anmelden", "/login"));
        var user = java.util.List.of(new Page.NavLink("Chat", "/chat"));
        assertTrue(new Page(texts, "t", "t", null, guest, "/login").authLayout());
        assertTrue(new Page(texts, "t", "t", null, guest, "/reset/confirm").authLayout());
        assertFalse(new Page(texts, "t", "t", null, guest, "/").authLayout());
        assertFalse(new Page(texts, "t", "t", null, user, "/login").authLayout());
    }
}
