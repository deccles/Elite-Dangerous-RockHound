package org.dce.ed.exec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import javax.swing.JButton;
import javax.swing.JPanel;

import org.dce.ed.exec.SystemStations.Station;
import org.junit.jupiter.api.Test;

class ExecPickerConfirmTest {

    private static final PickItem A4 = new PickItem("A 4", "S A 4", List.of());

    private static JButton named(JPanel p, String text) {
        return ExecPicker.buttonsIn(p).stream().filter(b -> b.getText().equals(text)).findFirst().orElseThrow();
    }

    private static JPanel list(ExecPicker picker) {
        return picker.content(new ExecPicker.Choices(List.of(), List.of(A4), ""));
    }

    @Test
    void aPickIsPassedOn_onlyOnceTheQuestionIsAnsweredYes() {
        List<String> picked = new ArrayList<>();
        ExecPicker picker = new ExecPicker(new JButton("Fetch"), picked::add, () -> false,
                row -> "Jump the carrier to " + row.label() + "?");
        JPanel p = list(picker);
        named(p, "A 4").doClick();
        assertEquals(List.of(), picked);
        assertTrue(ExecPicker.buttonsIn(p).stream().noneMatch(b -> b.getText().equals("A 4")));
        named(p, "Back").doClick();
        assertEquals(List.of(), picked);

        p = list(picker);
        named(p, "A 4").doClick();
        named(p, "Jump").doClick();
        assertEquals(List.of("S A 4"), picked);
    }

    @Test
    void theQuestionStaysWhereTheListWas_soThePointerIsStillOnIt() {
        assertEquals(new java.awt.Rectangle(10, 20, 704, 458),
                ExecPicker.keep(new java.awt.Rectangle(10, 20, 704, 458), new java.awt.Dimension(460, 70)));
        assertEquals(new java.awt.Rectangle(10, 20, 500, 90),
                ExecPicker.keep(new java.awt.Rectangle(10, 20, 300, 40), new java.awt.Dimension(500, 90)));
    }

    @Test
    void withoutAQuestion_thePickIsPassedOnAtOnce() {
        List<String> picked = new ArrayList<>();
        named(list(new ExecPicker(new JButton("Switch"), picked::add, () -> false)), "A 4").doClick();
        assertEquals(List.of("S A 4"), picked);
    }

    @Test
    void theQuestionNamesWhereTheCarrierGoes() {
        Station anthony = new Station("Anthony City", false, "", 118.5, "A 4 or A 4 a", List.of("S A 4"));
        assertEquals("Jump the carrier to Anthony City (A 4 or A 4 a)?", ExecOverlayButtonSupport.jumpQuestion(
                ExecOverlayButtonSupport.destination(new PickItem("A 4 or A 4 a", "x", List.of(), List.of(anthony)),
                        "S")));
        assertEquals("Jump the carrier to A 4?", ExecOverlayButtonSupport.jumpQuestion(
                ExecOverlayButtonSupport.destination(new PickItem("Target: A 4", "S A 4", List.of()), "S")));
        assertEquals("Jump the carrier to Sol?", ExecOverlayButtonSupport.jumpQuestion(
                ExecOverlayButtonSupport.destination(new PickItem("No planet", "Unknown", List.of()), "Sol")));
        assertEquals("Jump the carrier?", ExecOverlayButtonSupport.jumpQuestion(""));
    }
}
