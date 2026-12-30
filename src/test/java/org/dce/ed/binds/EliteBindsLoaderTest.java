package org.dce.ed.binds;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.awt.event.KeyEvent;
import java.util.List;
import java.util.Map;

import org.dce.ed.CombatTabCommands;
import org.junit.jupiter.api.Test;

class EliteBindsLoaderTest {

    @Test
    void parsesFighterOrderKeyboardBindings() throws Exception {
        String xml = """
                <?xml version="1.0" encoding="UTF-8" ?>
                <Root PresetName="Test" MajorVersion="4" MinorVersion="1">
                  <OrderDefensiveBehaviour>
                    <Primary Device="Keyboard" Key="Key_Numpad_1" />
                    <Secondary Device="{NoDevice}" Key="" />
                  </OrderDefensiveBehaviour>
                  <OrderAggressiveBehaviour>
                    <Primary Device="Keyboard" Key="Key_Numpad_2" />
                    <Secondary Device="{NoDevice}" Key="" />
                  </OrderAggressiveBehaviour>
                  <OrderFocusTarget>
                    <Primary Device="Joystick" Key="Joy_1" />
                    <Secondary Device="Keyboard" Key="Key_Numpad_3" />
                  </OrderFocusTarget>
                  <OrderHoldFire>
                    <Primary Device="{NoDevice}" Key="" />
                    <Secondary Device="{NoDevice}" Key="" />
                  </OrderHoldFire>
                  <OrderFollow>
                    <Primary Device="Keyboard" Key="Key_F">
                      <Modifier Device="Keyboard" Key="Key_LeftControl" />
                    </Primary>
                    <Secondary Device="{NoDevice}" Key="" />
                  </OrderFollow>
                  <OpenOrders>
                    <Primary Device="Keyboard" Key="Key_Numpad_7" />
                    <Secondary Device="{NoDevice}" Key="" />
                  </OpenOrders>
                </Root>
                """;
        Map<String, EliteControls.Control> map = EliteControls.parse(xml, List.of(CombatTabCommands.fighterBindNames()), ch -> 0);
        assertEquals("Num1", map.get("OrderDefensiveBehaviour").label());
        assertEquals("Num2", map.get("OrderAggressiveBehaviour").label());
        // Primary joystick, so the Secondary keyboard key
        assertEquals("Num3", map.get("OrderFocusTarget").label());
        assertNull(map.get("OrderHoldFire"));
        assertEquals("Ctrl+F", map.get("OrderFollow").label());
        assertEquals(List.of(new EliteControls.Input(0x1D, false, 0), new EliteControls.Input(0x21, false, 0)),
                map.get("OrderFollow").inputs());
        assertEquals("Num7", map.get("OpenOrders").label());
    }

    @Test
    void mapsCommonKeyTokens() {
        assertEquals(KeyEvent.VK_SPACE, EliteKeyCodeMapper.mapKeyToken("Key_Space").getVirtualKey());
        assertEquals(KeyEvent.VK_A, EliteKeyCodeMapper.mapKeyToken("Key_A").getVirtualKey());
        assertNull(EliteKeyCodeMapper.mapKeyToken("Key_DoesNotExist"));
    }
}
