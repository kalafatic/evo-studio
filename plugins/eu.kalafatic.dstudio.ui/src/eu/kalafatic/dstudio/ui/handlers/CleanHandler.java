package eu.kalafatic.dstudio.ui.handlers;

import eu.kalafatic.dstudio.core.clean.CleanCategorySummary;
import eu.kalafatic.dstudio.core.clean.CleanExecutionResult;
import eu.kalafatic.dstudio.core.clean.CleanItem;
import eu.kalafatic.dstudio.core.clean.CleanItemResult;
import eu.kalafatic.dstudio.core.clean.CleanPreview;
import eu.kalafatic.dstudio.core.clean.CleanScope;
import eu.kalafatic.dstudio.core.clean.CleanupService;
import eu.kalafatic.dstudio.ui.DStudioUiPlugin;
import eu.kalafatic.dstudio.ui.explorer.ProjectExplorerView;
import eu.kalafatic.dstudio.ui.harness.HarnessView;
import eu.kalafatic.dstudio.ui.inference.InferenceView;
import eu.kalafatic.dstudio.ui.workspace.InferenceWorkspaceView;
import org.eclipse.core.commands.AbstractHandler;
import org.eclipse.core.commands.ExecutionEvent;
import org.eclipse.core.commands.ExecutionException;
import org.eclipse.jface.dialogs.Dialog;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.swt.SWT;
import org.eclipse.swt.graphics.Point;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Table;
import org.eclipse.swt.widgets.TableColumn;
import org.eclipse.swt.widgets.TableItem;
import org.eclipse.swt.widgets.Text;
import org.eclipse.ui.IViewPart;
import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.handlers.HandlerUtil;

/**
 * RCP entry point for unified CLEAN. Shows the preview table and exact item details,
 * requires explicit confirmation, executes through the core CleanupService and refreshes
 * affected views best-effort. UI never imports TEIP.
 */
public class CleanHandler extends AbstractHandler {

    @Override
    public Object execute(ExecutionEvent event) throws ExecutionException {
        DStudioUiPlugin plugin = DStudioUiPlugin.getInstance();
        CleanupService cleanupService = plugin == null ? null : plugin.getCleanupService();
        Shell shell = HandlerUtil.getActiveShell(event);
        if (shell == null) {
            shell = HandlerUtil.getActiveWorkbenchWindow(event) == null ? null
                    : HandlerUtil.getActiveWorkbenchWindow(event).getShell();
        }
        if (cleanupService == null || shell == null) {
            if (shell != null) {
                MessageDialog.openError(shell, "CLEAN",
                        "CLEAN service is not available.");
            }
            return null;
        }
        CleanScope scope = resolveScope(event.getParameter("scope"),
                HandlerUtil.getActivePartId(event));
        CleanPreview preview;
        try {
            preview = cleanupService.preview(scope);
        } catch (RuntimeException e) {
            MessageDialog.openError(shell, "CLEAN", "CLEAN preview failed: "
                    + e.getMessage());
            return null;
        }
        CleanPreviewDialog dialog = new CleanPreviewDialog(shell, preview);
        if (dialog.open() != Dialog.OK) {
            return null;
        }
        boolean confirmed = MessageDialog.openConfirm(shell, "Confirm CLEAN",
                "Execute CLEAN for scope " + scope.name() + "?\n\n"
                        + "This permanently deletes the stale entries listed in the preview "
                        + "and writes a manifest. Project working trees and Git data are never "
                        + "deleted.");
        if (!confirmed) {
            return null;
        }
        int blocked = 0;
        for (CleanCategorySummary category : preview.categories()) {
            blocked += category.blocked();
        }
        boolean force = false;
        if (blocked > 0) {
            force = MessageDialog.openQuestion(shell, "CLEAN blocked items",
                    blocked + " blocked item(s) are active/executing and retained by default.\n\n"
                            + "FORCE DELETE blocked application metadata?\n"
                            + "User working trees and Git data are never deleted.");
        }
        final boolean forceDelete = force;
        CleanExecutionResult result;
        try {
            result = cleanupService.execute(preview.operationId(), scope, true, forceDelete);
        } catch (RuntimeException e) {
            MessageDialog.openError(shell, "CLEAN", "CLEAN execution failed: "
                    + e.getMessage());
            return null;
        }
        MessageDialog.openInformation(shell, "CLEAN complete",
                buildReport(result));
        refreshViews(HandlerUtil.getActiveWorkbenchWindow(event) == null ? null
                : HandlerUtil.getActiveWorkbenchWindow(event).getActivePage(), scope, plugin);
        return null;
    }

    static CleanScope resolveScope(String parameter, String activePartId) {
        if (parameter != null && !parameter.isBlank()) {
            try {
                return CleanScope.parse(parameter);
            } catch (IllegalArgumentException ignored) {
                // fall through to active part mapping
            }
        }
        if (ProjectExplorerView.VIEW_ID.equals(activePartId)) {
            return CleanScope.PROJECTS;
        }
        if (InferenceWorkspaceView.VIEW_ID.equals(activePartId)) {
            return CleanScope.SESSIONS_CHATS;
        }
        if (InferenceView.VIEW_ID.equals(activePartId)
                || "eu.kalafatic.dstudio.ui.view.modelmanager".equals(activePartId)) {
            return CleanScope.EVO_MODELS;
        }
        if (HarnessView.VIEW_ID.equals(activePartId)
                || "eu.kalafatic.dstudio.ui.view.agents".equals(activePartId)) {
            return CleanScope.SETTINGS;
        }
        return CleanScope.GLOBAL;
    }

    private static void refreshViews(IWorkbenchPage page, CleanScope scope,
            DStudioUiPlugin plugin) {
        if (page == null) {
            return;
        }
        try {
            if (scope == CleanScope.GLOBAL || scope == CleanScope.PROJECTS) {
                IViewPart explorer = page.findView(ProjectExplorerView.VIEW_ID);
                if (explorer instanceof ProjectExplorerView view) {
                    view.refresh();
                }
            }
            if (scope == CleanScope.GLOBAL || scope == CleanScope.SESSIONS_CHATS) {
                IViewPart workspace = page.findView(InferenceWorkspaceView.VIEW_ID);
                if (workspace instanceof InferenceWorkspaceView view) {
                    view.refreshConfiguration();
                    view.refreshSessions();
                }
            }
            if (scope == CleanScope.GLOBAL || scope == CleanScope.SETTINGS
                    || scope == CleanScope.EVO_MODELS) {
                IViewPart harnessView = page.findView(HarnessView.VIEW_ID);
                if (harnessView instanceof HarnessView view) {
                    view.refresh();
                }
                IViewPart inferenceView = page.findView(InferenceView.VIEW_ID);
                if (inferenceView instanceof InferenceView view) {
                    view.refreshModels();
                    view.refresh();
                }
            }
            if (scope == CleanScope.GLOBAL || scope == CleanScope.SETTINGS) {
                IViewPart agents = page.findView("eu.kalafatic.dstudio.ui.view.agents");
                if (agents instanceof eu.kalafatic.dstudio.ui.agent.AgentView view) {
                    view.refresh();
                }
            }
        } catch (RuntimeException ignored) {
            // view refresh is best-effort after a successful CLEAN execution
        }
    }

    private static String buildReport(CleanExecutionResult result) {
        StringBuilder builder = new StringBuilder();
        builder.append("Status: ").append(result.status()).append('\n');
        builder.append("Operation: ").append(result.operationId()).append('\n');
        builder.append("Executed: ").append(result.executedAt()).append('\n');
        builder.append("Manifest: ").append(result.manifestPath()).append('\n');
        int deleted = 0;
        int retained = 0;
        int blocked = 0;
        int excluded = 0;
        int failed = 0;
        for (CleanItemResult item : result.items()) {
            switch (item.result()) {
                case "DELETED" -> deleted++;
                case "RETAINED" -> retained++;
                case "BLOCKED" -> blocked++;
                case "EXCLUDED" -> excluded++;
                case "FAILED" -> failed++;
                default -> {
                }
            }
        }
        builder.append("Deleted: ").append(deleted).append(" · Retained: ").append(retained)
                .append(" · Blocked: ").append(blocked).append(" · Excluded: ")
                .append(excluded).append(" · Failed: ").append(failed).append('\n');
        for (CleanItemResult item : result.items()) {
            if ("FAILED".equals(item.result())) {
                builder.append("FAILED ").append(item.category()).append('/')
                        .append(item.subCategory()).append(' ').append(item.id()).append(": ")
                        .append(item.failureReason()).append('\n');
            }
        }
        return builder.toString();
    }

    private static String formatBytes(long bytes) {
        if (bytes <= 0) {
            return "0 B";
        }
        String[] units = {"B", "KB", "MB", "GB", "TB"};
        double value = bytes;
        int index = 0;
        while (value >= 1024 && index < units.length - 1) {
            value /= 1024;
            index++;
        }
        return (index == 0 ? String.valueOf((long) value)
                : String.format(java.util.Locale.ROOT, "%.1f", value)) + " " + units[index];
    }

    private static final class CleanPreviewDialog extends Dialog {
        private final CleanPreview preview;

        CleanPreviewDialog(Shell shell, CleanPreview preview) {
            super(shell);
            this.preview = preview;
            setShellStyle(getShellStyle() | SWT.RESIZE | SWT.MAX);
        }

        @Override
        protected void configureShell(Shell shell) {
            super.configureShell(shell);
            shell.setText("CLEAN — " + preview.scope().name());
        }

        @Override
        protected Point getInitialSize() {
            return new Point(980, 640);
        }

        @Override
        protected Control createDialogArea(Composite parent) {
            Composite area = (Composite) super.createDialogArea(parent);
            area.setLayout(new GridLayout(1, false));

            Table table = new Table(area, SWT.BORDER | SWT.FULL_SELECTION | SWT.V_SCROLL);
            table.setHeaderVisible(true);
            table.setLinesVisible(true);
            String[] headers = {"Category", "Found", "Retained", "To delete", "Blocked",
                    "Excluded"};
            for (String header : headers) {
                TableColumn column = new TableColumn(table, SWT.LEFT);
                column.setText(header);
                column.setWidth(header.equals("Category") ? 190 : 90);
            }
            for (CleanCategorySummary summary : preview.categories()) {
                TableItem row = new TableItem(table, SWT.NONE);
                row.setText(new String[]{summary.category().name(),
                        String.valueOf(summary.found()),
                        String.valueOf(summary.retained()),
                        String.valueOf(summary.toDelete()),
                        String.valueOf(summary.blocked()),
                        String.valueOf(summary.excluded())});
            }
            GridData tableData = new GridData(SWT.FILL, SWT.FILL, true, false);
            tableData.heightHint = 170;
            table.setLayoutData(tableData);

            Text details = new Text(area, SWT.BORDER | SWT.MULTI | SWT.READ_ONLY
                    | SWT.V_SCROLL | SWT.H_SCROLL);
            details.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
            details.setText(buildDetails(preview));
            return area;
        }

        @Override
        protected void createButtonsForButtonBar(Composite parent) {
            createButton(parent, OK, "Execute CLEAN…", true);
            createButton(parent, CANCEL, "Cancel", false);
        }

        private static String buildDetails(CleanPreview preview) {
            StringBuilder builder = new StringBuilder();
            builder.append("Scope: ").append(preview.scope().name())
                    .append(" · Operation: ").append(preview.operationId())
                    .append(" · Plan: ").append(preview.planHash()).append("\n\n");
            for (CleanCategorySummary summary : preview.categories()) {
                builder.append("== ").append(summary.category().name())
                        .append(" (found ").append(summary.found())
                        .append(", retained ").append(summary.retained())
                        .append(", delete ").append(summary.toDelete())
                        .append(", blocked ").append(summary.blocked())
                        .append(", excluded ").append(summary.excluded())
                        .append(") ==\n");
                for (CleanItem item : summary.items()) {
                    builder.append("  [").append(item.action()).append("] ")
                            .append(item.category()).append('/').append(item.subCategory())
                            .append(" id=").append(item.id())
                            .append(" size=").append(formatBytes(item.sizeBytes()))
                            .append(" updated=").append(item.updatedAtMillis())
                            .append("\n    location=").append(item.location())
                            .append("\n    reason=").append(item.reason()).append('\n');
                }
            }
            return builder.toString();
        }
    }
}
