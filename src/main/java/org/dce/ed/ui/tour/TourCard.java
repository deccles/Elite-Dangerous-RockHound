package org.dce.ed.ui.tour;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Insets;
import java.awt.Point;
import java.awt.Window;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.List;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JTextArea;
import javax.swing.JWindow;
import javax.swing.SwingUtilities;
import javax.swing.border.EmptyBorder;

import org.dce.ed.OverlayPreferences;
import org.dce.ed.ui.EdoUi;
import org.dce.ed.ui.OverlayOutlineButtonStyle;

/**
 * The window with the tour's text and buttons.
 * <p>
 * It is a window of its own and not part of the overlay, so the overlay's click-through never applies to it: every
 * pixel is opaque and takes clicks in every mouse mode. It never takes the keyboard, so the game keeps it. The main
 * window owns it, which keeps it above that window. It is not a {@code Dialog}, because an open owned dialog stops
 * RockHound from updating the main window's always-on-top state.
 */
final class TourCard extends JWindow {

    private static final long serialVersionUID = 1L;

    private final JLabel title = new JLabel();
    private final JLabel progress = new JLabel();
    private final JTextArea body = new JTextArea();
    private final JButton skip = new JButton("Skip tour");
    private final JButton back = new JButton("Back");
    private final JButton next = new JButton("Next");
    private final int textWidth;
    private boolean moved;

    TourCard(Window owner, Runnable onSkip, Runnable onBack, Runnable onNext) {
        super(owner);
        setName("rockhound-tour");
        setFocusableWindowState(false);
        // The tour can be started from a window that blocks the others.
        setModalExclusionType(java.awt.Dialog.ModalExclusionType.APPLICATION_EXCLUDE);

        Color plate = new Color(EdoUi.User.BACKGROUND.getRGB());
        Color ink = EdoUi.User.MAIN_TEXT;
        Font font = OverlayPreferences.getUiFont();
        textWidth = Math.max(320, font.getSize() * 24);

        title.setFont(font.deriveFont(Font.BOLD, font.getSize2D() + 3f));
        title.setForeground(ink);
        progress.setFont(font);
        progress.setForeground(ink);
        body.setFont(font);
        body.setForeground(ink);
        body.setOpaque(false);
        body.setEditable(false);
        body.setFocusable(false);
        body.setLineWrap(true);
        body.setWrapStyleWord(true);
        body.setMargin(new Insets(0, 0, 0, 0));
        body.setBorder(new EmptyBorder(10, 0, 12, 0));

        for (JButton b : List.of(skip, back, next)) {
            OverlayOutlineButtonStyle.applyPrimaryHitSafe(b, font);
        }
        skip.addActionListener(e -> onSkip.run());
        back.addActionListener(e -> onBack.run());
        next.addActionListener(e -> onNext.run());

        JPanel head = new JPanel(new BorderLayout(12, 0));
        head.setOpaque(false);
        head.add(title, BorderLayout.CENTER);
        head.add(progress, BorderLayout.EAST);

        JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        right.setOpaque(false);
        right.add(back);
        right.add(next);
        JPanel foot = new JPanel(new BorderLayout());
        foot.setOpaque(false);
        foot.add(skip, BorderLayout.WEST);
        foot.add(right, BorderLayout.EAST);

        JPanel root = new JPanel(new BorderLayout());
        root.setOpaque(true);
        root.setBackground(plate);
        root.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(TourHighlight.color(), 2), new EmptyBorder(12, 14, 12, 14)));
        root.add(head, BorderLayout.NORTH);
        root.add(body, BorderLayout.CENTER);
        root.add(foot, BorderLayout.SOUTH);
        setContentPane(root);
        setBackground(plate);

        MouseAdapter drag = new MouseAdapter() {
            private Point grip;

            @Override
            public void mousePressed(MouseEvent e) {
                grip = SwingUtilities.isLeftMouseButton(e)
                        ? SwingUtilities.convertPoint(e.getComponent(), e.getPoint(), TourCard.this) : null;
            }

            @Override
            public void mouseDragged(MouseEvent e) {
                if (grip != null) {
                    moved = true;
                    setLocation(e.getXOnScreen() - grip.x, e.getYOnScreen() - grip.y);
                }
            }
        };
        for (java.awt.Component c : List.of(root, body)) {
            c.addMouseListener(drag);
            c.addMouseMotionListener(drag);
        }
    }

    /** True once the user has dragged the card: it then stays where they put it. */
    boolean isMovedByUser() {
        return moved;
    }

    /** Shows {@code steps.get(index)}. The size fits the longest step, so the buttons stay in one place. */
    void showStep(List<TourStep> steps, int index) {
        boolean last = index == steps.size() - 1;
        title.setText(steps.get(index).title());
        progress.setText((index + 1) + " of " + steps.size());
        back.setEnabled(index > 0);
        next.setText("Next");
        skip.setVisible(true);
        int height = 0;
        for (TourStep s : steps) {
            height = Math.max(height, textHeight(s.body()));
        }
        body.setText(steps.get(index).body());
        body.setPreferredSize(new Dimension(textWidth, height));
        Dimension size = getContentPane().getPreferredSize();
        next.setText(last ? "Done" : "Next");
        skip.setVisible(!last);
        if (!size.equals(getSize())) {
            setSize(size);
        }
        validate();
        repaint();
    }

    private int textHeight(String text) {
        body.setPreferredSize(null);
        body.setText(text);
        body.setSize(textWidth, Short.MAX_VALUE);
        return body.getPreferredSize().height;
    }

    JButton skipButton() {
        return skip;
    }

    JButton backButton() {
        return back;
    }

    JButton nextButton() {
        return next;
    }
}
