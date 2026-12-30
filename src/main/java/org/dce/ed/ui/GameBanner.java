package org.dce.ed.ui;

import java.awt.AlphaComposite;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GraphicsConfiguration;
import java.awt.GraphicsDevice;
import java.awt.GraphicsEnvironment;
import java.awt.Rectangle;
import java.awt.RenderingHints;

import javax.swing.JPanel;
import javax.swing.JWindow;
import javax.swing.SwingUtilities;

import org.dce.ed.util.EliteWindowFocus;
import org.dce.ed.util.WindowsNativeMousePassThrough;

/**
 * A red banner over the top of Elite, for warnings that must be seen at once. It never takes the focus, and clicks
 * go through it to the game. There is one; showing it again changes its text.
 */
public final class GameBanner {

    private static final Color RED = new Color(180, 20, 20, 235);
    private static final double TOP = 0.08;

    private static JWindow window;
    private static Panel panel;

    private GameBanner() {
    }

    public static void show(String title, String subtitle) {
        Rectangle game = EliteWindowFocus.eliteWindowBounds();
        SwingUtilities.invokeLater(() -> showOver(game, title, subtitle));
    }

    public static void hide() {
        SwingUtilities.invokeLater(() -> {
            if (window != null) {
                window.dispose();
                window = null;
            }
        });
    }

    /** {@code game} in real pixels, or null for the main screen. On the EDT. */
    static JWindow showOver(Rectangle game, String title, String subtitle) {
        boolean opening = window == null;
        if (opening) {
            window = new JWindow();
            window.setAlwaysOnTop(true);
            window.setFocusableWindowState(false);
            window.setBackground(new Color(0, 0, 0, 0));
            panel = new Panel();
            window.setContentPane(panel);
        }
        Rectangle over = logical(game);
        panel.set(title, subtitle, Math.max(1f, over.height / 1440f));
        Dimension size = panel.getPreferredSize();
        window.setBounds(over.x + (over.width - size.width) / 2,
                over.y + Math.max(0, (int) (over.height * TOP) - size.height), size.width, size.height);
        if (opening) {
            window.setVisible(true);
            WindowsNativeMousePassThrough.applyToWindowTree(window, true);
        }
        panel.repaint();
        return window;
    }

    /** Java counts in units of the Windows display scale. */
    private static Rectangle logical(Rectangle game) {
        GraphicsEnvironment env = GraphicsEnvironment.getLocalGraphicsEnvironment();
        if (game != null) {
            for (GraphicsDevice device : env.getScreenDevices()) {
                GraphicsConfiguration c = device.getDefaultConfiguration();
                double k = c.getDefaultTransform().getScaleX();
                Rectangle r = new Rectangle((int) Math.round(game.x / k), (int) Math.round(game.y / k),
                        (int) Math.round(game.width / k), (int) Math.round(game.height / k));
                if (c.getBounds().contains(r.getCenterX(), r.getCenterY())) {
                    return r;
                }
            }
        }
        return env.getDefaultScreenDevice().getDefaultConfiguration().getBounds();
    }

    private static final class Panel extends JPanel {

        private static final long serialVersionUID = 1L;

        private String title = "";
        private String subtitle = "";
        private Font big;
        private Font small;

        Panel() {
            setOpaque(false);
        }

        void set(String newTitle, String newSubtitle, float scale) {
            title = newTitle;
            subtitle = newSubtitle;
            big = getFont().deriveFont(Font.BOLD, 24 * scale);
            small = getFont().deriveFont(Font.PLAIN, 17 * scale);
            FontMetrics a = getFontMetrics(big);
            FontMetrics b = getFontMetrics(small);
            setPreferredSize(new Dimension(Math.max(a.stringWidth(title), b.stringWidth(subtitle)) + 36,
                    a.getHeight() + b.getHeight() + 24));
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setComposite(AlphaComposite.Clear);
            g2.fillRect(0, 0, getWidth(), getHeight());
            g2.setComposite(AlphaComposite.SrcOver);
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g2.setColor(RED);
            g2.fillRoundRect(0, 0, getWidth(), getHeight(), 14, 14);
            g2.setColor(Color.WHITE);
            g2.setFont(big);
            FontMetrics a = g2.getFontMetrics();
            g2.drawString(title, (getWidth() - a.stringWidth(title)) / 2, 12 + a.getAscent());
            g2.setFont(small);
            FontMetrics b = g2.getFontMetrics();
            g2.drawString(subtitle, (getWidth() - b.stringWidth(subtitle)) / 2, 12 + a.getHeight() + b.getAscent());
            g2.dispose();
        }
    }
}
