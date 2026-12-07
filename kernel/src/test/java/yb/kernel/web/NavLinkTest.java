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
}
