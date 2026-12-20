package org.dce.ed.util;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.junit.jupiter.api.Test;

class OverlayAppRestartTest {

    @Test
    void theReplacementKeepsTheOptions_butNotTheDebugger() {
        assertEquals(List.of("-Dsun.java2d.d3d=false", "-Xmx2g"), OverlayAppRestart.withoutDebugger(List.of(
                "-agentlib:jdwp=transport=dt_socket,suspend=y,address=localhost:50802", "-Dsun.java2d.d3d=false",
                "-javaagent:C:/eclipse/javaagent-shaded.jar", "-Xmx2g")));
    }
}
