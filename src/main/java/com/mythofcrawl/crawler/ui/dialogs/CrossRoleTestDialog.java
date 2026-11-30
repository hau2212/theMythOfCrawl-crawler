package com.mythofcrawl.crawler.ui.dialogs;

import com.mythofcrawl.crawler.core.auth.RoleProfile;
import com.mythofcrawl.crawler.core.auth.RoleStore;
import com.mythofcrawl.crawler.excel.ApiInventoryExporter;
import com.mythofcrawl.crawler.model.ActionGroup;
import com.mythofcrawl.crawler.model.ApiCall;
import com.mythofcrawl.crawler.model.CrawlState;
import com.mythofcrawl.crawler.model.CrossRoleResult;
import com.mythofcrawl.crawler.proxy.ExtenderPushManager;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSpinner;
import javax.swing.JTable;
import javax.swing.SpinnerNumberModel;
import javax.swing.SwingUtilities;
import javax.swing.table.AbstractTableModel;
import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.awt.Window;
import java.util.ArrayList;
import java.util.List;

/**
 * "Thử quyền chéo giữa tài khoản": replays the APIs that account A captured with account B's identity
 * headers and latest session, and shows whether B could see the same thing (suspected access-control bug).
 * GET/HEAD only by default; state-changing APIs need an explicit tick.
 */
public final class CrossRoleTestDialog extends JDialog {

    private final CrawlState state;
    private final RoleStore roleStore;
    private final ExtenderPushManager pushManager;

    private final JComboBox<String> cbSource = new JComboBox<>();
    private final JComboBox<String> cbTarget = new JComboBox<>();
    private final JCheckBox cbAllowActions = new JCheckBox("Cho phép gửi cả API thêm/sửa/xóa (sẽ thực hiện THẬT trên server)");
    private final JSpinner spDelay = new JSpinner(new SpinnerNumberModel(200, 0, 5000, 50));
    private final JButton btnRun = new JButton("Chạy thử");
    private final JButton btnStop = new JButton("Dừng");
    private final JLabel lblSummary = new JLabel("Chọn tài khoản gốc và tài khoản thử rồi bấm Chạy thử.");
    private final ResultModel model = new ResultModel();
    private volatile Thread worker;

    public CrossRoleTestDialog(Window owner, CrawlState state, RoleStore roleStore, ExtenderPushManager pushManager) {
        super(owner, "Thử quyền chéo giữa tài khoản", ModalityType.MODELESS);
        this.state = state;
        this.roleStore = roleStore;
        this.pushManager = pushManager;

        JPanel top = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 4));
        top.add(new JLabel("API của tài khoản:"));
        top.add(cbSource);
        top.add(new JLabel("Gửi lại bằng tài khoản:"));
        top.add(cbTarget);
        top.add(new JLabel("Nghỉ (ms):"));
        top.add(spDelay);
        JPanel top2 = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        top2.add(cbAllowActions);
        top2.add(btnRun);
        top2.add(btnStop);
        JPanel north = new JPanel(new BorderLayout());
        north.add(top, BorderLayout.NORTH);
        north.add(top2, BorderLayout.CENTER);
        JLabel help = new JLabel("Kết luận 'NGHI LỖI PHÂN QUYỀN' = tài khoản thử nhận 2xx với nội dung gần giống tài khoản gốc.");
        north.add(help, BorderLayout.SOUTH);

        JTable table = new JTable(model);
        table.setAutoCreateRowSorter(true);
        JPanel south = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 4));
        south.add(lblSummary);

        JPanel root = new JPanel(new BorderLayout(4, 4));
        root.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));
        root.add(north, BorderLayout.NORTH);
        root.add(new JScrollPane(table), BorderLayout.CENTER);
        root.add(south, BorderLayout.SOUTH);
        setContentPane(root);
        setSize(1000, 520);
        setLocationRelativeTo(owner);

        btnStop.setEnabled(false);
        btnRun.addActionListener(e -> start());
        btnStop.addActionListener(e -> pushManager.requestCancel());
        reloadChoices();
        model.setRows(new ArrayList<>(state.getCrossRoleResults()));
    }

    public void reloadChoices() {
        cbSource.removeAllItems();
        for (String acc : ApiInventoryExporter.accountsIn(state.getActionGroups())) {
            cbSource.addItem(acc);
        }
        cbTarget.removeAllItems();
        for (RoleProfile r : roleStore.snapshotRoles()) {
            if (r.enabled) {
                cbTarget.addItem(r.identityLabel());
            }
        }
    }

    private void start() {
        String source = (String) cbSource.getSelectedItem();
        String targetLabel = (String) cbTarget.getSelectedItem();
        RoleProfile target = roleStore.findByIdentityLabel(targetLabel);
        if (source == null || target == null) {
            JOptionPane.showMessageDialog(this, "Cần có API đã crawl và ít nhất 1 tài khoản trong tab Roles & Auth.",
                "Thiếu dữ liệu", JOptionPane.WARNING_MESSAGE);
            return;
        }
        if (source.equals(target.identityLabel())) {
            JOptionPane.showMessageDialog(this, "Hãy chọn 2 tài khoản khác nhau.", "Trùng tài khoản",
                JOptionPane.WARNING_MESSAGE);
            return;
        }
        if (cbAllowActions.isSelected()) {
            int c = JOptionPane.showConfirmDialog(this,
                "API thêm/sửa/xóa sẽ được gửi THẬT bằng tài khoản " + target.identityLabel() + ".\nTiếp tục?",
                "Xác nhận", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
            if (c != JOptionPane.YES_OPTION) {
                return;
            }
        }
        List<ApiCall> calls = new ArrayList<>();
        for (ActionGroup g : state.getActionGroups().snapshotGroups()) {
            for (ApiCall c : g.getCalls()) {
                String acc = c.capture.getIdentityLabel().isEmpty() ? ApiInventoryExporter.NO_ACCOUNT : c.capture.getIdentityLabel();
                if (!c.capture.isStaticFile() && source.equals(acc) && !"PAGE".equals(c.getCategory().name())) {
                    calls.add(c);
                }
            }
        }
        boolean allow = cbAllowActions.isSelected();
        int delay = ((Number) spDelay.getValue()).intValue();
        btnRun.setEnabled(false);
        btnStop.setEnabled(true);
        lblSummary.setText("Đang chạy " + calls.size() + " API...");
        Thread t = new Thread(() -> {
            List<CrossRoleResult> res = pushManager.runCrossRoleTest(calls, target, allow, delay, r -> {
                state.getCrossRoleResults().add(r);
                SwingUtilities.invokeLater(() -> model.add(r));
            });
            SwingUtilities.invokeLater(() -> {
                btnRun.setEnabled(true);
                btnStop.setEnabled(false);
                long suspect = res.stream().filter(r -> r.verdict == CrossRoleResult.Verdict.SAME_AS_SOURCE).count();
                lblSummary.setText("Xong " + res.size() + " API. Nghi lỗi phân quyền: " + suspect
                    + ". Kết quả cũng có trong Excel (sheet 'Thử quyền chéo').");
            });
        }, "MythCrawler-CrossRole");
        t.setDaemon(true);
        worker = t;
        t.start();
    }

    private static final class ResultModel extends AbstractTableModel {
        private static final String[] COLS = {"Mã API", "Tên API", "Method", "Path", "TK gốc", "HTTP gốc",
            "TK thử", "HTTP thử", "Kết luận"};
        private List<CrossRoleResult> rows = new ArrayList<>();

        void setRows(List<CrossRoleResult> r) {
            rows = r;
            fireTableDataChanged();
        }

        void add(CrossRoleResult r) {
            rows.add(r);
            fireTableRowsInserted(rows.size() - 1, rows.size() - 1);
        }

        @Override public int getRowCount() { return rows.size(); }
        @Override public int getColumnCount() { return COLS.length; }
        @Override public String getColumnName(int c) { return COLS[c]; }

        @Override
        public Object getValueAt(int row, int col) {
            CrossRoleResult r = rows.get(row);
            switch (col) {
                case 0: return r.apiCode;
                case 1: return r.apiName;
                case 2: return r.method;
                case 3: return r.path;
                case 4: return r.sourceIdentity;
                case 5: return r.sourceStatus;
                case 6: return r.targetIdentity;
                case 7: return r.targetStatus;
                case 8: return r.verdict.label;
                default: return "";
            }
        }
    }
}
