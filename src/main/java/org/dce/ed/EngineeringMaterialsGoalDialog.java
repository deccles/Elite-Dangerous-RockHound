package org.dce.ed;

import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.Window;
import java.awt.event.KeyEvent;
import java.text.ParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;

import javax.swing.BorderFactory;
import javax.swing.DefaultListCellRenderer;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSpinner;
import javax.swing.JTable;
import javax.swing.JTextField;
import javax.swing.KeyStroke;
import javax.swing.ListSelectionModel;
import javax.swing.SpinnerNumberModel;
import javax.swing.SwingConstants;
import javax.swing.border.EmptyBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.table.TableRowSorter;
import javax.swing.text.DefaultFormatter;

import org.dce.ed.engineering.EngineeringDatabase;
import org.dce.ed.engineering.EngineeringMaterial;
import org.dce.ed.engineering.EngineeringMaterialKeys;
import org.dce.ed.engineering.EngineeringShipCatalog;
import org.dce.ed.engineering.EngineeringShipRef;
import org.dce.ed.engineering.GoalPriority;
import org.dce.ed.engineering.MaterialRequirement;
import org.dce.ed.engineering.MaterialTraderCatalog;
import org.dce.ed.engineering.MaterialsGoal;
import org.dce.ed.ui.EdoUi;
import org.dce.ed.ui.HoverClickPoller;
import org.dce.ed.ui.OverlayCheckBoxStyle;
import org.dce.ed.ui.OverlayComboBoxStyle;
import org.dce.ed.ui.OverlayOutlineButtonStyle;
import org.dce.ed.ui.TableHeaderSortSupport;

/**
 * Add / edit a materials reserve goal (mission requests, stockpile targets).
 *
 * <p>The target-stock table is the main component; the material catalog is only shown while the
 * user is adding a material.
 */
final class EngineeringMaterialsGoalDialog extends JDialog {

    private enum Mode { ADD, EDIT }

    private static final int HOVER_CLICK_DELAY_MS = 500;
    private static final int HEADER_SORT_HOVER_MS = 500;
    private static final String EMPTY_TARGETS_TEXT = "No materials yet — click + Add material…";
    private static final EngineeringShipRef NO_SHIP =
            new EngineeringShipRef(EngineeringShipRef.UNKNOWN_SHIP_ID, "", "(no ship)", "");

    private final EngineeringDatabase database;
    private final BooleanSupplier passThroughEnabledSupplier;
    private final Mode mode;
    private final MaterialsGoal editSource;
    private final EngineeringShipCatalog shipCatalog;
    private final Map<String, Integer> inventory;

    private final JTextField labelField = new JTextField(28);
    private final JComboBox<EngineeringShipRef> shipCombo = new JComboBox<>();

    private final TargetTableModel targetModel = new TargetTableModel();
    private final JTable targetTable = new JTable(targetModel) {
        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            if (getRowCount() == 0) {
                paintEmptyHint(this, g);
            }
        }
    };
    private JScrollPane targetScroll;

    private final JPanel pickerPanel = new JPanel(new BorderLayout(4, 4));
    private final JTextField filterField = new JTextField(20);
    private final JComboBox<String> typeFilter = new JComboBox<>(new String[] {
            "All", "Raw", "Manufactured", "Encoded", "Currency"
    });
    private final JCheckBox showNonTradeableCheck = new JCheckBox("Show Guardian / other");
    private final JSpinner pickerTargetSpinner =
            new JSpinner(new SpinnerNumberModel(1, 1, MaterialsGoal.MAX_MERC_COINS, 1));
    private final CatalogTableModel catalogModel = new CatalogTableModel();
    private final JTable catalogTable = new JTable(catalogModel);
    private final TableRowSorter<CatalogTableModel> catalogSorter = new TableRowSorter<>(catalogModel);
    private JButton addMaterialBtn;

    private final JLabel hintLabel = new JLabel(" ");

    private MaterialsGoal result;

    private EngineeringMaterialsGoalDialog(Window owner,
                                           EngineeringDatabase database,
                                           BooleanSupplier passThroughEnabledSupplier,
                                           Mode mode,
                                           MaterialsGoal editSource,
                                           EngineeringShipCatalog shipCatalog,
                                           EngineeringShipRef defaultShip,
                                           Map<String, Integer> inventory) {
        super(owner, mode == Mode.EDIT ? "Edit materials goal" : "Add materials goal",
                ModalityType.APPLICATION_MODAL);
        this.database = database != null ? database : EngineeringDatabase.getInstance();
        this.passThroughEnabledSupplier = passThroughEnabledSupplier;
        this.mode = mode;
        this.editSource = editSource;
        this.shipCatalog = shipCatalog;
        this.inventory = inventory != null ? inventory : Map.of();
        buildUi(defaultShip);
        if (mode == Mode.EDIT && editSource != null) {
            applyEditSource(editSource);
        }
        reloadCatalog();
        pack();
        setLocationRelativeTo(owner);
        setAlwaysOnTop(true);
    }

    static MaterialsGoal showForAdd(Window owner,
                                    EngineeringDatabase database,
                                    BooleanSupplier passThroughEnabledSupplier,
                                    EngineeringShipCatalog shipCatalog,
                                    EngineeringShipRef defaultShip,
                                    Map<String, Integer> inventory) {
        EngineeringMaterialsGoalDialog dialog = new EngineeringMaterialsGoalDialog(
                owner, database, passThroughEnabledSupplier, Mode.ADD, null,
                shipCatalog, defaultShip, inventory);
        dialog.setVisible(true);
        return dialog.result;
    }

    static MaterialsGoal showForEdit(Window owner,
                                     EngineeringDatabase database,
                                     BooleanSupplier passThroughEnabledSupplier,
                                     EngineeringShipCatalog shipCatalog,
                                     MaterialsGoal existing,
                                     Map<String, Integer> inventory) {
        if (existing == null) {
            return null;
        }
        EngineeringShipRef def = existing.hasShip()
                ? (shipCatalog != null ? shipCatalog.get(existing.getShipId()) : null)
                : NO_SHIP;
        if (def == null && existing.hasShip()) {
            def = new EngineeringShipRef(existing.getShipId(), "", existing.getShipLabel(), "");
        }
        EngineeringMaterialsGoalDialog dialog = new EngineeringMaterialsGoalDialog(
                owner, database, passThroughEnabledSupplier, Mode.EDIT, existing,
                shipCatalog, def != null ? def : NO_SHIP, inventory);
        dialog.setVisible(true);
        return dialog.result;
    }

    private void applyEditSource(MaterialsGoal source) {
        labelField.setText(source.getLabel());
        targetModel.setRows(source.getMaterials());
    }

    private void buildUi(EngineeringShipRef defaultShip) {
        Font base = OverlayPreferences.getUiFont();
        int fontSize = OverlayPreferences.getUiFontSize();

        JPanel root = new JPanel(new BorderLayout(8, 8));
        root.setOpaque(true);
        root.setBackground(EdoUi.User.BACKGROUND);
        root.setBorder(new EmptyBorder(10, 12, 10, 12));

        root.add(buildHeader(defaultShip, base, fontSize), BorderLayout.NORTH);

        JPanel center = new JPanel(new BorderLayout(8, 8));
        center.setOpaque(false);
        center.add(buildTargetsBlock(base, fontSize), BorderLayout.CENTER);
        buildPicker(base, fontSize);
        pickerPanel.setVisible(false);
        center.add(pickerPanel, BorderLayout.SOUTH);
        root.add(center, BorderLayout.CENTER);

        hintLabel.setFont(base.deriveFont(Font.PLAIN, fontSize));
        hintLabel.setForeground(EdoUi.User.ERROR);
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        buttons.setOpaque(false);
        JButton saveBtn = chipButton(mode == Mode.EDIT ? "Save" : "Add goal", base, this::confirmSave);
        JButton cancelBtn = chipButton("Cancel", base, this::dispose);
        buttons.add(saveBtn);
        buttons.add(cancelBtn);

        JPanel south = new JPanel(new BorderLayout());
        south.setOpaque(false);
        south.add(hintLabel, BorderLayout.WEST);
        south.add(buttons, BorderLayout.EAST);
        root.add(south, BorderLayout.SOUTH);

        setContentPane(root);
        setMinimumSize(new Dimension(620, 380));
        getRootPane().setDefaultButton(saveBtn);
    }

    private JPanel buildHeader(EngineeringShipRef defaultShip, Font base, int fontSize) {
        JPanel top = new JPanel(new GridBagLayout());
        top.setOpaque(false);
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(4, 0, 4, 8);
        gbc.anchor = GridBagConstraints.WEST;
        gbc.gridy = 0;

        gbc.gridx = 0;
        top.add(fieldLabel("Label:", base, fontSize), gbc);
        styleTextField(labelField, base);
        labelField.setToolTipText("Required name, e.g. Mission request");
        gbc.gridx = 1;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.weightx = 1;
        top.add(labelField, gbc);

        gbc.gridx = 2;
        gbc.weightx = 0;
        gbc.fill = GridBagConstraints.NONE;
        gbc.insets = new Insets(4, 8, 4, 8);
        top.add(fieldLabel("Ship:", base, fontSize), gbc);
        OverlayComboBoxStyle.apply(shipCombo, base);
        shipCombo.setRenderer(new DefaultListCellRenderer() {
            @Override
            public Component getListCellRendererComponent(JList<?> list, Object value, int index,
                                                          boolean isSelected, boolean cellHasFocus) {
                Component c = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus);
                if (value instanceof EngineeringShipRef ship) {
                    if (!ship.isKnown()) {
                        setText("(no ship)");
                    } else {
                        setText(shipCatalog != null
                                ? shipCatalog.displayLabel(ship)
                                : ship.displayLabel());
                    }
                }
                setForeground(EdoUi.User.MAIN_TEXT);
                setBackground(isSelected ? EdoUi.ED_ORANGE_LESS_TRANS : EdoUi.User.PANEL_BG);
                return c;
            }
        });
        populateShipCombo(defaultShip);
        gbc.gridx = 3;
        gbc.insets = new Insets(4, 0, 4, 0);
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.weightx = 0.6;
        top.add(shipCombo, gbc);
        return top;
    }

    private JPanel buildTargetsBlock(Font base, int fontSize) {
        configureTargetTable(base, fontSize);
        targetScroll = new JScrollPane(targetTable);
        targetScroll.setPreferredSize(new Dimension(600, 220));
        targetScroll.setBorder(BorderFactory.createLineBorder(EdoUi.Internal.MAIN_TEXT_ALPHA_140));
        targetScroll.getViewport().setBackground(targetTable.getBackground());

        addMaterialBtn = chipButton("+ Add material…", base, this::togglePicker);
        JButton removeBtn = chipButton("Remove", base, this::removeSelectedTarget);
        JPanel actions = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        actions.setOpaque(false);
        actions.add(addMaterialBtn);
        actions.add(removeBtn);

        JPanel block = new JPanel(new BorderLayout(4, 4));
        block.setOpaque(false);
        block.add(sectionHeader("Target stock", base, fontSize), BorderLayout.NORTH);
        block.add(targetScroll, BorderLayout.CENTER);
        block.add(actions, BorderLayout.SOUTH);
        return block;
    }

    private void buildPicker(Font base, int fontSize) {
        pickerPanel.setOpaque(false);
        pickerPanel.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(EdoUi.Internal.MAIN_TEXT_ALPHA_140),
                new EmptyBorder(6, 8, 6, 8)));

        styleTextField(filterField, base);
        filterField.setToolTipText("Filter by material name");
        filterField.getDocument().addDocumentListener(new DocumentListener() {
            @Override public void insertUpdate(DocumentEvent e) { reloadCatalog(); }
            @Override public void removeUpdate(DocumentEvent e) { reloadCatalog(); }
            @Override public void changedUpdate(DocumentEvent e) { reloadCatalog(); }
        });
        // Enter in the search box adds the highlighted material instead of saving the dialog.
        filterField.addActionListener(e -> addPickedMaterial());
        OverlayComboBoxStyle.apply(typeFilter, base);
        typeFilter.addActionListener(e -> reloadCatalog());

        OverlayCheckBoxStyle.apply(showNonTradeableCheck);
        showNonTradeableCheck.setFont(base.deriveFont(Font.PLAIN, fontSize));
        showNonTradeableCheck.setToolTipText("Include Guardian, Thargoid, and other non-trader materials");
        showNonTradeableCheck.addItemListener(e -> reloadCatalog());
        HoverClickPoller.register(
                showNonTradeableCheck,
                HOVER_CLICK_DELAY_MS,
                () -> showNonTradeableCheck.setSelected(!showNonTradeableCheck.isSelected()),
                passThroughEnabledSupplier);

        JPanel filterRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        filterRow.setOpaque(false);
        filterRow.add(fieldLabel("Find:", base, fontSize));
        filterRow.add(filterField);
        filterRow.add(typeFilter);
        filterRow.add(showNonTradeableCheck);

        configureCatalogTable(base, fontSize);
        JScrollPane catalogScroll = new JScrollPane(catalogTable);
        catalogScroll.setPreferredSize(new Dimension(600, 160));
        catalogScroll.setBorder(BorderFactory.createLineBorder(EdoUi.Internal.MAIN_TEXT_ALPHA_140));
        catalogScroll.getViewport().setBackground(EdoUi.User.PANEL_BG);

        styleSpinner(pickerTargetSpinner, base);
        pickerTargetSpinner.setToolTipText("Total stock to hold for this material");
        if (pickerTargetSpinner.getEditor() instanceof JSpinner.DefaultEditor editor) {
            editor.getTextField().addActionListener(e -> addPickedMaterial());
        }
        JPanel addRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        addRow.setOpaque(false);
        addRow.add(fieldLabel("Target:", base, fontSize));
        addRow.add(pickerTargetSpinner);
        addRow.add(chipButton("Add", base, this::addPickedMaterial));
        addRow.add(chipButton("Done", base, this::hidePicker));

        pickerPanel.add(filterRow, BorderLayout.NORTH);
        pickerPanel.add(catalogScroll, BorderLayout.CENTER);
        pickerPanel.add(addRow, BorderLayout.SOUTH);
        pickerPanel.registerKeyboardAction(e -> hidePicker(),
                KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0),
                JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT);
    }

    private JButton chipButton(String text, Font base, Runnable action) {
        JButton button = new JButton(text);
        OverlayOutlineButtonStyle.applyChip(button, base, false);
        button.addActionListener(e -> action.run());
        HoverClickPoller.register(button, HOVER_CLICK_DELAY_MS, action, passThroughEnabledSupplier);
        return button;
    }

    private void populateShipCombo(EngineeringShipRef defaultShip) {
        shipCombo.removeAllItems();
        shipCombo.addItem(NO_SHIP);
        if (shipCatalog != null) {
            for (EngineeringShipRef ref : shipCatalog.listSorted()) {
                shipCombo.addItem(ref);
            }
        }
        if (defaultShip != null && defaultShip.isKnown()) {
            boolean found = false;
            for (int i = 0; i < shipCombo.getItemCount(); i++) {
                EngineeringShipRef s = shipCombo.getItemAt(i);
                if (s != null && s.getShipId() == defaultShip.getShipId()) {
                    shipCombo.setSelectedIndex(i);
                    found = true;
                    break;
                }
            }
            if (!found) {
                shipCombo.addItem(defaultShip);
                shipCombo.setSelectedItem(defaultShip);
            }
        } else {
            shipCombo.setSelectedItem(NO_SHIP);
        }
    }

    private void configureTargetTable(Font base, int fontSize) {
        styleTable(targetTable, base, fontSize);
        targetTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        targetTable.setFillsViewportHeight(true);
        targetTable.putClientProperty("terminateEditOnFocusLost", Boolean.TRUE);
        targetTable.setDefaultRenderer(Object.class, new DefaultTableCellRenderer());
        targetTable.setDefaultRenderer(Integer.class, new DefaultTableCellRenderer() {
            {
                setHorizontalAlignment(SwingConstants.RIGHT);
            }
        });
        targetTable.getColumnModel().getColumn(TargetTableModel.COL_NEED)
                .setCellRenderer(new DefaultTableCellRenderer() {
                    {
                        setHorizontalAlignment(SwingConstants.RIGHT);
                    }

                    @Override
                    protected void setValue(Object value) {
                        int need = value instanceof Number n ? n.intValue() : 0;
                        if (need > 0) {
                            setText(Integer.toString(need));
                        } else {
                            setText(getFont() != null && getFont().canDisplay('✓') ? "✓" : "met");
                        }
                    }
                });
        int[] widths = { 220, 110, 70, 80, 70 };
        for (int i = 0; i < widths.length; i++) {
            targetTable.getColumnModel().getColumn(i).setPreferredWidth(widths[i]);
        }
        targetTable.getTableHeader().setToolTipText("Double-click a Target cell to change it");
    }

    private void configureCatalogTable(Font base, int fontSize) {
        styleTable(catalogTable, base, fontSize);
        catalogTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        catalogTable.setAutoCreateRowSorter(false);
        catalogTable.setRowSorter(catalogSorter);
        catalogSorter.setComparator(0, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER));
        catalogSorter.setComparator(1, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER));
        catalogSorter.setComparator(2, Comparator.nullsLast(Comparator.naturalOrder()));
        catalogSorter.setComparator(3, Comparator.nullsLast(Comparator.naturalOrder()));
        TableHeaderSortSupport.install(catalogTable, passThroughEnabledSupplier, HEADER_SORT_HOVER_MS);
        catalogTable.setDefaultRenderer(Object.class, new DefaultTableCellRenderer() {
            @Override
            public Component getTableCellRendererComponent(JTable table, Object value, boolean isSelected,
                                                           boolean hasFocus, int row, int column) {
                Component c = super.getTableCellRendererComponent(
                        table, value, isSelected, hasFocus, row, column);
                CatalogRow r = catalogModel.rowAt(table.convertRowIndexToModel(row));
                boolean inGoal = r != null && targetModel.indexOfKey(r.key()) >= 0;
                if (column == 0 && inGoal) {
                    setText(r.name() + "  (in goal)");
                }
                if (!isSelected) {
                    setForeground(inGoal ? EdoUi.Internal.MAIN_TEXT_ALPHA_140 : EdoUi.User.MAIN_TEXT);
                }
                return c;
            }
        });
        catalogTable.setDefaultRenderer(Integer.class, new DefaultTableCellRenderer() {
            {
                setHorizontalAlignment(SwingConstants.RIGHT);
            }
        });
        int[] widths = { 260, 110, 60, 70 };
        for (int i = 0; i < widths.length; i++) {
            catalogTable.getColumnModel().getColumn(i).setPreferredWidth(widths[i]);
        }
        catalogTable.addMouseListener(new java.awt.event.MouseAdapter() {
            @Override
            public void mouseClicked(java.awt.event.MouseEvent e) {
                if (e.getClickCount() == 2) {
                    addPickedMaterial();
                }
            }
        });
    }

    private void togglePicker() {
        if (pickerPanel.isVisible()) {
            hidePicker();
        } else {
            showPicker();
        }
    }

    private void showPicker() {
        stopTargetEditing();
        filterField.setText("");
        reloadCatalog();
        pickerPanel.setVisible(true);
        addMaterialBtn.setText("Hide materials");
        growToFit();
        filterField.requestFocusInWindow();
    }

    private void hidePicker() {
        if (!pickerPanel.isVisible()) {
            return;
        }
        pickerPanel.setVisible(false);
        addMaterialBtn.setText("+ Add material…");
        int width = getWidth();
        pack();
        setSize(Math.max(width, getWidth()), getHeight());
    }

    /** Grow (never shrink) so the picker opens below the targets without squashing them. */
    private void growToFit() {
        Dimension now = getSize();
        Dimension pref = getPreferredSize();
        setSize(Math.max(now.width, pref.width), Math.max(now.height, pref.height));
        validate();
    }

    private void reloadCatalog() {
        String type = (String) typeFilter.getSelectedItem();
        String q = filterField.getText() != null ? filterField.getText().trim().toLowerCase(Locale.ROOT) : "";
        boolean includeNonTradeable = showNonTradeableCheck.isSelected();
        List<CatalogRow> rows = new ArrayList<>();
        for (EngineeringMaterial mat : database.getAllMaterials()) {
            if (mat == null) {
                continue;
            }
            // Merc Coins are never trader stock but are a common goal, so always list them.
            boolean tradeable = MaterialTraderCatalog.isTradeableAtMaterialTrader(mat)
                    || EngineeringMaterialKeys.isMercCoins(mat.getKey());
            if (!includeNonTradeable && !tradeable) {
                continue;
            }
            if (type != null && !"All".equals(type) && !type.equalsIgnoreCase(mat.getType())) {
                continue;
            }
            String name = mat.getName();
            if (!q.isEmpty()
                    && !name.toLowerCase(Locale.ROOT).contains(q)
                    && !mat.getKey().toLowerCase(Locale.ROOT).contains(q)) {
                continue;
            }
            rows.add(new CatalogRow(mat.getKey(), name, mat.getType(), mat.getGrade(), ownedOf(mat.getKey())));
        }
        rows.sort(Comparator
                .comparing(CatalogRow::type, String.CASE_INSENSITIVE_ORDER)
                .thenComparingInt(CatalogRow::grade)
                .thenComparing(CatalogRow::name, String.CASE_INSENSITIVE_ORDER));
        catalogModel.setRows(rows);
        if (!rows.isEmpty()) {
            catalogTable.setRowSelectionInterval(0, 0);
        }
    }

    private CatalogRow selectedCatalogRow() {
        int viewRow = catalogTable.getSelectedRow();
        return viewRow < 0 ? null : catalogModel.rowAt(catalogTable.convertRowIndexToModel(viewRow));
    }

    private void addPickedMaterial() {
        CatalogRow row = selectedCatalogRow();
        if (row == null) {
            showHint("Select a material from the list.", true);
            return;
        }
        int existing = targetModel.indexOfKey(row.key());
        if (existing >= 0) {
            hidePicker();
            selectTargetRow(existing);
            showHint(row.name() + " is already in this goal — change its Target in the table.", false);
            return;
        }
        int max = MaterialsGoal.maxCountFor(row.key());
        try {
            // JSpinner does not commit typed editor text until Enter/focus loss by default.
            pickerTargetSpinner.commitEdit();
        } catch (ParseException ex) {
            showHint("Enter a whole number from 1 to " + max + ".", true);
            return;
        }
        int requested = ((Number) pickerTargetSpinner.getValue()).intValue();
        int target = Math.min(max, requested);
        int index = targetModel.add(row.key(), row.name(), row.type(), target);
        hidePicker();
        selectTargetRow(index);
        if (requested > max) {
            showHint(row.name() + " target capped at " + max + ".", true);
        } else {
            showHint(" ", false);
        }
    }

    private void selectTargetRow(int index) {
        if (index < 0 || index >= targetTable.getRowCount()) {
            return;
        }
        targetTable.setRowSelectionInterval(index, index);
        targetTable.scrollRectToVisible(targetTable.getCellRect(index, 0, true));
        targetTable.requestFocusInWindow();
    }

    private void removeSelectedTarget() {
        stopTargetEditing();
        int viewRow = targetTable.getSelectedRow();
        if (viewRow < 0) {
            showHint("Select a material in Target stock to remove.", true);
            return;
        }
        targetModel.removeAt(viewRow);
        catalogTable.repaint();
        if (targetTable.getRowCount() > 0) {
            selectTargetRow(Math.min(viewRow, targetTable.getRowCount() - 1));
        }
    }

    private void stopTargetEditing() {
        if (targetTable.isEditing() && !targetTable.getCellEditor().stopCellEditing()) {
            targetTable.getCellEditor().cancelCellEditing();
        }
    }

    private void confirmSave() {
        stopTargetEditing();
        String label = labelField.getText() != null ? labelField.getText().trim() : "";
        if (label.isBlank()) {
            showHint("Enter a label for this materials goal.", true);
            labelField.requestFocusInWindow();
            return;
        }
        List<MaterialRequirement> mats = targetModel.toRequirements();
        if (mats.isEmpty()) {
            showHint("Add at least one material.", true);
            return;
        }
        EngineeringShipRef ship = (EngineeringShipRef) shipCombo.getSelectedItem();
        long shipId = ship != null && ship.isKnown() ? ship.getShipId() : EngineeringShipRef.UNKNOWN_SHIP_ID;
        String shipLabel = "";
        if (ship != null && ship.isKnown()) {
            shipLabel = shipCatalog != null ? shipCatalog.displayLabel(ship) : ship.displayLabel();
        }
        GoalPriority priority = mode == Mode.EDIT && editSource != null
                ? editSource.getPriority()
                : GoalPriority.MEDIUM;
        boolean enabled = mode != Mode.EDIT || editSource == null || editSource.isEnabled();
        result = new MaterialsGoal(label, mats, priority, enabled, shipId, shipLabel);
        dispose();
    }

    private void showHint(String text, boolean error) {
        hintLabel.setForeground(error ? EdoUi.User.ERROR : EdoUi.User.MAIN_TEXT);
        hintLabel.setText(text);
    }

    private int ownedOf(String key) {
        return EngineeringMaterialKeys.countInInventory(inventory, key);
    }

    private static void paintEmptyHint(JTable table, Graphics g) {
        g.setColor(EdoUi.Internal.MAIN_TEXT_ALPHA_140);
        g.setFont(table.getFont());
        FontMetrics fm = g.getFontMetrics();
        int x = Math.max(8, (table.getWidth() - fm.stringWidth(EMPTY_TARGETS_TEXT)) / 2);
        int y = Math.max(fm.getAscent() + 8, table.getParent() != null
                ? table.getParent().getHeight() / 2
                : table.getHeight() / 2);
        g.drawString(EMPTY_TARGETS_TEXT, x, y);
    }

    private static void styleTable(JTable table, Font base, int fontSize) {
        table.setFont(base.deriveFont(Font.PLAIN, fontSize));
        table.setRowHeight(Math.max(22, fontSize + 8));
        table.setBackground(EdoUi.User.PANEL_BG);
        table.setForeground(EdoUi.User.MAIN_TEXT);
        table.setSelectionBackground(EdoUi.ED_ORANGE_LESS_TRANS);
        table.setSelectionForeground(EdoUi.User.MAIN_TEXT);
        table.setGridColor(EdoUi.Internal.MAIN_TEXT_ALPHA_140);
        table.getTableHeader().setFont(base.deriveFont(Font.BOLD, fontSize));
        table.getTableHeader().setBackground(EdoUi.User.BACKGROUND);
        table.getTableHeader().setForeground(EdoUi.User.MAIN_TEXT);
    }

    private static JLabel fieldLabel(String text, Font base, int fontSize) {
        JLabel label = new JLabel(text);
        label.setFont(base.deriveFont(Font.PLAIN, fontSize));
        label.setForeground(EdoUi.User.MAIN_TEXT);
        return label;
    }

    private static JLabel sectionHeader(String text, Font base, int fontSize) {
        JLabel label = new JLabel(text);
        label.setFont(base.deriveFont(Font.BOLD, fontSize + 1));
        label.setForeground(EdoUi.User.MAIN_TEXT);
        label.setBorder(new EmptyBorder(4, 0, 2, 0));
        return label;
    }

    private static void styleTextField(JTextField field, Font base) {
        field.setFont(base);
        field.setForeground(EdoUi.User.MAIN_TEXT);
        field.setBackground(EdoUi.User.PANEL_BG);
        field.setCaretColor(EdoUi.User.MAIN_TEXT);
        field.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(EdoUi.Internal.MAIN_TEXT_ALPHA_140),
                new EmptyBorder(3, 6, 3, 6)));
    }

    private static void styleSpinner(JSpinner spinner, Font base) {
        spinner.setFont(base);
        spinner.setForeground(EdoUi.User.MAIN_TEXT);
        spinner.setBackground(EdoUi.User.PANEL_BG);
        if (spinner.getEditor() instanceof JSpinner.DefaultEditor editor) {
            // One shared spinner limit (Merc Coins) so typed values are never silently reverted;
            // per-material caps apply when the value is added to the goal.
            editor.getTextField().setColumns(6);
            if (editor.getTextField().getFormatter() instanceof DefaultFormatter formatter) {
                formatter.setCommitsOnValidEdit(true);
            }
            editor.getTextField().setForeground(EdoUi.User.MAIN_TEXT);
            editor.getTextField().setBackground(EdoUi.User.PANEL_BG);
            editor.getTextField().setCaretColor(EdoUi.User.MAIN_TEXT);
        }
    }

    private record CatalogRow(String key, String name, String type, int grade, int owned) {
    }

    private static final class CatalogTableModel extends AbstractTableModel {
        private List<CatalogRow> rows = List.of();

        void setRows(List<CatalogRow> rows) {
            this.rows = rows != null ? List.copyOf(rows) : List.of();
            fireTableDataChanged();
        }

        CatalogRow rowAt(int index) {
            if (index < 0 || index >= rows.size()) {
                return null;
            }
            return rows.get(index);
        }

        @Override
        public int getRowCount() {
            return rows.size();
        }

        @Override
        public int getColumnCount() {
            return 4;
        }

        @Override
        public Class<?> getColumnClass(int columnIndex) {
            return columnIndex >= 2 ? Integer.class : String.class;
        }

        @Override
        public String getColumnName(int column) {
            return switch (column) {
                case 0 -> "Material";
                case 1 -> "Type";
                case 2 -> "Grade";
                case 3 -> "Owned";
                default -> "";
            };
        }

        @Override
        public Object getValueAt(int rowIndex, int columnIndex) {
            CatalogRow r = rows.get(rowIndex);
            return switch (columnIndex) {
                case 0 -> r.name();
                case 1 -> r.type();
                case 2 -> Integer.valueOf(r.grade());
                case 3 -> Integer.valueOf(r.owned());
                default -> "";
            };
        }
    }

    /** Material | Type | Owned | Target (editable) | Need. */
    private final class TargetTableModel extends AbstractTableModel {
        static final int COL_TARGET = 3;
        static final int COL_NEED = 4;

        private final List<TargetRow> rows = new ArrayList<>();

        void setRows(List<MaterialRequirement> requirements) {
            rows.clear();
            if (requirements != null) {
                for (MaterialRequirement req : requirements) {
                    if (req == null || req.getKey().isBlank() || req.getCount() <= 0) {
                        continue;
                    }
                    String key = EngineeringMaterialKeys.canonicalKey(req.getKey());
                    String type = database.material(key).map(EngineeringMaterial::getType).orElse("");
                    rows.add(new TargetRow(key, database.materialDisplayName(key), type, req.getCount()));
                }
            }
            fireTableDataChanged();
        }

        int indexOfKey(String key) {
            String canonical = EngineeringMaterialKeys.canonicalKey(key);
            for (int i = 0; i < rows.size(); i++) {
                if (rows.get(i).key().equals(canonical)) {
                    return i;
                }
            }
            return -1;
        }

        /** Adds a new row, or replaces the target of an existing one. Returns the row index. */
        int add(String key, String name, String type, int target) {
            String canonical = EngineeringMaterialKeys.canonicalKey(key);
            int clamped = Math.max(1, Math.min(MaterialsGoal.maxCountFor(canonical), target));
            int existing = indexOfKey(canonical);
            if (existing >= 0) {
                TargetRow prev = rows.get(existing);
                rows.set(existing, new TargetRow(canonical, prev.name(), prev.type(), clamped));
                fireTableRowsUpdated(existing, existing);
                return existing;
            }
            rows.add(new TargetRow(canonical, name, type, clamped));
            fireTableRowsInserted(rows.size() - 1, rows.size() - 1);
            return rows.size() - 1;
        }

        void removeAt(int index) {
            if (index < 0 || index >= rows.size()) {
                return;
            }
            rows.remove(index);
            fireTableRowsDeleted(index, index);
        }

        List<MaterialRequirement> toRequirements() {
            List<MaterialRequirement> out = new ArrayList<>(rows.size());
            for (TargetRow row : rows) {
                out.add(new MaterialRequirement(row.key(), row.target()));
            }
            return out;
        }

        @Override
        public int getRowCount() {
            return rows.size();
        }

        @Override
        public int getColumnCount() {
            return 5;
        }

        @Override
        public boolean isCellEditable(int rowIndex, int columnIndex) {
            return columnIndex == COL_TARGET;
        }

        @Override
        public Class<?> getColumnClass(int columnIndex) {
            return columnIndex >= 2 ? Integer.class : String.class;
        }

        @Override
        public String getColumnName(int column) {
            return switch (column) {
                case 0 -> "Material";
                case 1 -> "Type";
                case 2 -> "Owned";
                case COL_TARGET -> "Target";
                case COL_NEED -> "Need";
                default -> "";
            };
        }

        @Override
        public Object getValueAt(int rowIndex, int columnIndex) {
            TargetRow r = rows.get(rowIndex);
            int owned = ownedOf(r.key());
            return switch (columnIndex) {
                case 0 -> r.name();
                case 1 -> r.type();
                case 2 -> Integer.valueOf(owned);
                case COL_TARGET -> Integer.valueOf(r.target());
                case COL_NEED -> Integer.valueOf(Math.max(0, r.target() - owned));
                default -> "";
            };
        }

        @Override
        public void setValueAt(Object aValue, int rowIndex, int columnIndex) {
            if (columnIndex != COL_TARGET || rowIndex < 0 || rowIndex >= rows.size()) {
                return;
            }
            int qty;
            if (aValue instanceof Number n) {
                qty = n.intValue();
            } else if (aValue != null) {
                try {
                    qty = Integer.parseInt(aValue.toString().trim().replace(",", ""));
                } catch (NumberFormatException ignored) {
                    return;
                }
            } else {
                return;
            }
            TargetRow prev = rows.get(rowIndex);
            int max = MaterialsGoal.maxCountFor(prev.key());
            if (qty > max) {
                showHint(prev.name() + " target capped at " + max + ".", true);
            }
            qty = Math.max(1, Math.min(max, qty));
            rows.set(rowIndex, new TargetRow(prev.key(), prev.name(), prev.type(), qty));
            fireTableRowsUpdated(rowIndex, rowIndex);
        }
    }

    private record TargetRow(String key, String name, String type, int target) {
    }
}
