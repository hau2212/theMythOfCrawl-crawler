package com.mythofcrawl.crawler.ui.dialogs;

import com.mythofcrawl.crawler.excel.ApiInventoryExporter;

import javax.swing.BorderFactory;
import javax.swing.BoxLayout;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import java.awt.Component;
import java.awt.Dimension;
import java.util.ArrayList;
import java.util.List;

/**
 * "Xuất Excel danh sách API": choose accounts, the "first account", filter (all / in every account /
 * only first account / differences), sort order and count-only mode before writing the .xlsx.
 */
public final class ExportOptionsDialog {

    private ExportOptionsDialog() {
    }

    /** Shows the dialog; returns null when cancelled. */
    public static ApiInventoryExporter.Options show(Component parent, List<String> accounts, int crossResultCount) {
        JPanel root = new JPanel();
        root.setLayout(new BoxLayout(root, BoxLayout.Y_AXIS));
        root.setBorder(BorderFactory.createEmptyBorder(4, 4, 4, 4));

        List<JCheckBox> boxes = new ArrayList<>();
        JPanel accPanel = new JPanel();
        accPanel.setLayout(new BoxLayout(accPanel, BoxLayout.Y_AXIS));
        for (String acc : accounts) {
            JCheckBox cb = new JCheckBox(acc, true);
            boxes.add(cb);
            accPanel.add(cb);
        }
        if (accounts.isEmpty()) {
            accPanel.add(new JLabel("Chưa có API nào được ghi nhận."));
        }
        JScrollPane accScroll = new JScrollPane(accPanel);
        accScroll.setPreferredSize(new Dimension(420, Math.min(180, 30 + accounts.size() * 26)));
        accScroll.setAlignmentX(Component.LEFT_ALIGNMENT);

        JComboBox<String> cbFirst = new JComboBox<>(accounts.toArray(new String[0]));
        JComboBox<ApiInventoryExporter.FilterMode> cbFilter = new JComboBox<>(ApiInventoryExporter.FilterMode.values());
        JComboBox<ApiInventoryExporter.SortMode> cbSort = new JComboBox<>(ApiInventoryExporter.SortMode.values());
        JCheckBox cbCountOnly = new JCheckBox("Chỉ xuất bảng đếm số lượng (không liệt kê từng API)");
        JCheckBox cbCross = new JCheckBox("Thêm sheet kết quả 'Thử quyền chéo' (" + crossResultCount + " dòng)", crossResultCount > 0);
        cbCross.setEnabled(crossResultCount > 0);

        root.add(left(new JLabel("1. Chọn tài khoản / role muốn đưa vào file:")));
        root.add(accScroll);
        root.add(left(new JLabel("2. Tài khoản chính (đứng đầu, dùng cho lọc 'riêng' và sắp xếp):")));
        root.add(left(cbFirst));
        root.add(left(new JLabel("3. Lọc API:")));
        root.add(left(cbFilter));
        root.add(left(new JLabel("4. Sắp xếp:")));
        root.add(left(cbSort));
        root.add(left(cbCountOnly));
        root.add(left(cbCross));

        int ok = JOptionPane.showConfirmDialog(parent, root, "Xuất Excel danh sách API",
            JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        if (ok != JOptionPane.OK_OPTION) {
            return null;
        }
        ApiInventoryExporter.Options opt = new ApiInventoryExporter.Options();
        String first = cbFirst.getSelectedItem() != null ? String.valueOf(cbFirst.getSelectedItem()) : "";
        for (JCheckBox cb : boxes) {
            if (cb.isSelected() && cb.getText().equals(first)) {
                opt.accounts.add(cb.getText());
            }
        }
        for (JCheckBox cb : boxes) {
            if (cb.isSelected() && !opt.accounts.contains(cb.getText())) {
                opt.accounts.add(cb.getText());
            }
        }
        if (opt.accounts.isEmpty() && !accounts.isEmpty()) {
            opt.accounts.addAll(accounts);
        }
        opt.filter = (ApiInventoryExporter.FilterMode) cbFilter.getSelectedItem();
        opt.sort = (ApiInventoryExporter.SortMode) cbSort.getSelectedItem();
        opt.countOnly = cbCountOnly.isSelected();
        opt.includeCrossResults = cbCross.isSelected();
        return opt;
    }

    private static JComponentWrapper left(Component c) {
        return new JComponentWrapper(c);
    }

    /** Left-aligned row holder for BoxLayout. */
    private static final class JComponentWrapper extends JPanel {
        JComponentWrapper(Component c) {
            super(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 0, 2));
            setAlignmentX(Component.LEFT_ALIGNMENT);
            setOpaque(false);
            add(c);
        }
    }
}
