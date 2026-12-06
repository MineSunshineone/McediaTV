package top.tobyprime.mcedia_mtv_plugin.gui;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class NavigationStateTest {

    @Test
    void backHistoryIsBoundedToPreventMemoryLeaks() {
        var nav = NavigationState.fromEntry(new PageEntry(MtvGui.GuiType.MAIN_MENU));
        for (int i = 0; i < 200; i++) {
            nav.navigate(new PageEntry(MtvGui.GuiType.PUBLIC_CHANNEL_LIST));
        }
        int steps = 0;
        while (nav.goBack() != null) {
            steps++;
        }
        assertEquals(64, steps);
    }

    @Test
    void pageEntryStateHandlesNullValuesSafely() {
        Map<String, String> initial = new HashMap<>();
        initial.put("k1", "v1");
        initial.put("k2", null);
        var entry = new PageEntry(MtvGui.GuiType.MAIN_MENU, null, null, initial);

        assertEquals("v1", entry.getState("k1", ""));
        assertEquals("def", entry.getState("k2", "def"));

        entry.putState("k1", null);
        assertEquals("def", entry.getState("k1", "def"));
        entry.putState(null, "ignored");
    }
}
